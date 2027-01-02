// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import com.sun.net.httpserver.HttpServer;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.download.CacheRepository;
import org.jackhuang.hmcl.download.DownloadCandidate;
import org.jackhuang.hmcl.download.DownloadCandidates;
import org.jackhuang.hmcl.download.DownloadSplitPolicy;
import org.jackhuang.hmcl.util.io.NetworkUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.CookieHandler;
import java.net.CookieManager;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/// Checks the file transport against local HTTP endpoints with process-wide handlers.
@NotNullByDefault
@Isolated
final class SplitHttpClientTest {
    /// Creates an isolated download with no retries and long timeouts.
    private static FileDownloadTask download(String url, Path file) {
        var candidate = new DownloadCandidate(WebURL.parse(url), null, 0, Duration.ofSeconds(30),
                Duration.ofSeconds(30), DownloadSplitPolicy.NORMAL);
        var task = new FileDownloadTask(DownloadCandidates.of(candidate), file);
        var repository = new CacheRepository();
        repository.changeDirectory(Objects.requireNonNull(file.getParent()));
        task.setCacheRepository(repository);
        return task;
    }

    /// A stalled TLS handshake must not retain a cancelled task or its socket.
    @Test
    void cancelsTlsHandshake(@TempDir Path directory) throws Exception {
        try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(5000);
            Path file = directory.resolve("file");
            var task = download("https://127.0.0.1:" + server.getLocalPort() + "/file", file);
            var result = Schedulers.io().submit(task::run);
            try (Socket socket = server.accept()) {
                socket.setSoTimeout(3000);
                assertTrue(socket.getInputStream().read() >= 0);
                task.cancel();
                var failure = assertThrows(ExecutionException.class, () -> result.get(4, TimeUnit.SECONDS));
                assertInstanceOf(CancellationException.class, failure.getCause());
                assertFalse(Files.exists(file));
                try {
                    socket.getInputStream().transferTo(OutputStream.nullOutputStream());
                } catch (SocketException reset) {
                    // A reset also closes the transport.
                }
            }
        }
    }

    /// The proxy receives the origin name. Both the negotiation and the subsequent
    /// wait for HTTP headers must end when the file task is cancelled.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cancelsThroughSocksProxy(boolean finishHandshake, @TempDir Path directory) throws Exception {
        @Nullable ProxySelector previous = ProxySelector.getDefault();
        try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(5000);
            var proxy = new Proxy(Proxy.Type.SOCKS, server.getLocalSocketAddress());
            ProxySelector.setDefault(new ProxySelector() {
                /// Routes the test hostname through the local SOCKS server.
                @Override
                public @Unmodifiable List<Proxy> select(URI uri) {
                    return List.of(proxy);
                }

                /// The test has no alternate route.
                @Override
                public void connectFailed(URI uri, SocketAddress address, IOException failure) {
                }
            });
            Path file = directory.resolve("file");
            var task = download("http://files.invalid/file", file);
            var result = Schedulers.io().submit(task::run);
            try (Socket socket = server.accept()) {
                socket.setSoTimeout(5000);
                var input = new DataInputStream(socket.getInputStream());
                var output = socket.getOutputStream();
                assertEquals(5, input.readUnsignedByte());
                input.skipNBytes(input.readUnsignedByte());
                if (finishHandshake) {
                    // Select SOCKS5 without authentication and accept the requested domain.
                    output.write(new byte[]{5, 0});
                    assertArrayEquals(new byte[]{5, 1, 0, 3}, input.readNBytes(4));
                    assertEquals("files.invalid", new String(input.readNBytes(input.readUnsignedByte()), StandardCharsets.US_ASCII));
                    assertEquals(80, input.readUnsignedShort());
                    output.write(new byte[]{5, 0, 0, 1, 127, 0, 0, 1, 0, 80});
                    var request = new BufferedReader(new InputStreamReader(input, StandardCharsets.US_ASCII));
                    assertEquals("GET /file HTTP/1.1", request.readLine());
                    while (!Objects.requireNonNull(request.readLine()).isEmpty()) {
                        // Wait until the client has sent all request headers.
                    }
                }
                task.cancel();
                var failure = assertThrows(ExecutionException.class, () -> result.get(4, TimeUnit.SECONDS));
                assertInstanceOf(CancellationException.class, failure.getCause());
                assertFalse(Files.exists(file));
                if (!finishHandshake) {
                    // A platform thread may still be negotiating the proxy connection.
                    // Let it finish and verify that it never sends the cancelled GET.
                    try {
                        output.write(new byte[]{5, 0});
                        if (input.read() == 5) {
                            input.skipNBytes(3);
                            input.skipNBytes(input.readUnsignedByte() + 2L);
                            output.write(new byte[]{5, 0, 0, 1, 127, 0, 0, 1, 0, 80});
                            assertEquals(-1, input.read());
                        }
                    } catch (SocketException closed) {
                        // The socket was already closed by cancellation.
                    }
                }
            } finally {
                task.cancel();
            }
        } finally {
            ProxySelector.setDefault(previous);
        }
    }

    /// Direct requests and HTTP proxies must preserve the encoded target, launcher
    /// headers and cookies. A fully consumed response can serve the following request.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void preservesRequestAndReusesConnection(boolean proxy, @TempDir Path directory) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String origin = proxy ? "http://files.invalid" : "http://127.0.0.1:" + server.getAddress().getPort();
        String path = "/file%2Fname?value=a+b%2Fc%3D&value=d";
        var peer = new CompletableFuture<InetSocketAddress>();
        var checked = new CompletableFuture<Void>();
        var encoded = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(encoded)) {
            gzip.write("decoded".getBytes(StandardCharsets.US_ASCII));
        }
        server.createContext("/", exchange -> {
            try (exchange) {
                if (peer.complete(exchange.getRemoteAddress())) {
                    exchange.getResponseHeaders().add("Set-Cookie", "first=one; Path=/");
                    exchange.getResponseHeaders().add("Set-Cookie", "second=two; Path=/");
                    exchange.sendResponseHeaders(200, 1);
                    exchange.getResponseBody().write(42);
                    return;
                }
                try {
                    assertEquals(peer.join(), exchange.getRemoteAddress());
                    assertEquals((proxy ? origin : "") + path, exchange.getRequestURI().toASCIIString());
                    var headers = exchange.getRequestHeaders();
                    assertEquals(NetworkUtils.USER_AGENT, headers.getFirst("User-Agent"));
                    assertEquals(Locale.getDefault().toLanguageTag(), headers.getFirst("Accept-Language"));
                    assertEquals("gzip", headers.getFirst("Accept-Encoding"));
                    String cookies = String.join("; ", headers.get("Cookie"));
                    assertTrue(cookies.contains("first=one"));
                    assertTrue(cookies.contains("second=two"));
                    checked.complete(null);
                } catch (Throwable failure) {
                    checked.completeExceptionally(failure);
                }
                exchange.getResponseHeaders().set("Content-Encoding", "gzip");
                exchange.sendResponseHeaders(200, encoded.size());
                encoded.writeTo(exchange.getResponseBody());
            }
        });
        @Nullable ProxySelector selector = ProxySelector.getDefault();
        @Nullable CookieHandler cookies = CookieHandler.getDefault();
        server.start();
        try {
            ProxySelector.setDefault(proxy ? ProxySelector.of(server.getAddress()) : null);
            CookieHandler.setDefault(new CookieManager());
            Path file = directory.resolve("download");
            download(origin + "/first", file).run();
            assertArrayEquals(new byte[]{42}, Files.readAllBytes(file));
            download(origin + path + "#fragment", file).run();
            checked.get(5, TimeUnit.SECONDS);
            assertEquals("decoded", Files.readString(file));
        } finally {
            CookieHandler.setDefault(cookies);
            ProxySelector.setDefault(selector);
            server.stop(0);
        }
    }

    /// Cancelling requests during header or connect waits must not leak uncaught
    /// exceptions from concurrent disconnect cleanup.
    @Test
    void cancelsPendingRequestsWithoutUncaughtExceptions(@TempDir Path directory) throws Exception {
        Thread.@Nullable UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        var uncaught = new CopyOnWriteArrayList<Throwable>();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> uncaught.add(error));
        try (var server = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(5000);
            var url = "http://127.0.0.1:" + server.getLocalPort() + "/file";
            for (int i = 0; i < 32; i++) {
                var task = download(url, directory.resolve("file-" + i));
                var result = Schedulers.io().submit(task::run);
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(2000);
                    socket.getInputStream().read();
                    task.cancel();
                    var failure = assertThrows(ExecutionException.class, () -> result.get(4, TimeUnit.SECONDS));
                    assertInstanceOf(CancellationException.class, failure.getCause());
                }
            }
            assertTrue(uncaught.isEmpty(), () -> "Unexpected uncaught exceptions: " + uncaught);
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous);
        }
    }
}
