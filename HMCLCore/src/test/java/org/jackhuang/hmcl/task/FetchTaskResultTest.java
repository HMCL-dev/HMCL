// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import com.sun.net.httpserver.HttpServer;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.download.CacheRepository;
import org.jackhuang.hmcl.download.DownloadCandidate;
import org.jackhuang.hmcl.download.DownloadCandidates;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.io.ChecksumMismatchException;
import org.jackhuang.hmcl.util.io.ResponseCodeException;
import org.jackhuang.hmcl.util.io.UrlResponseInfo;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/// Verifies result publication and cleanup for streamed downloads and cache hits.
@NotNullByDefault
class FetchTaskResultTest {
    /// A full response to a range request replaces the partial result without
    /// overwriting a cache entry published after the original request began.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reuseFullResponseOnResume(boolean concurrentUpdate, @TempDir Path directory) throws Exception {
        var requests = new AtomicInteger();
        var resumed = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var repository = new CacheRepository(directory);
        var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        server.createContext("/", exchange -> {
            try (exchange) {
                if (requests.incrementAndGet() == 1) {
                    if (concurrentUpdate) {
                        var headers = HttpHeaders.of(Map.of("cache-control", List.of("max-age=3600")), (k, v) -> true);
                        repository.cacheText(new UrlResponseInfo(200, url, headers), "concurrent");
                    }
                    exchange.getResponseHeaders().set("ETag", "\"old\"");
                    exchange.getResponseHeaders().set("Connection", "close");
                    exchange.sendResponseHeaders(200, 10);
                    exchange.getResponseBody().write("old".getBytes(StandardCharsets.UTF_8));
                    exchange.getResponseBody().flush();
                    return;
                }
                if ("bytes=3-".equals(exchange.getRequestHeaders().getFirst("Range"))
                        && "\"old\"".equals(exchange.getRequestHeaders().getFirst("If-Range")))
                    resumed.incrementAndGet();
                exchange.getResponseHeaders().set("ETag", "\"new\"");
                exchange.getResponseHeaders().set("Cache-Control", "max-age=3600");
                exchange.sendResponseHeaders(200, 3);
                exchange.getResponseBody().write("new".getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        try {
            assertEquals("new", runWithCache(new GetTask(url), repository));
            var cached = Objects.requireNonNull(repository.getCachedResponse(url));
            assertEquals(concurrentUpdate ? "concurrent" : "new", Files.readString(cached.file()));
            assertEquals(1, resumed.get());
            assertEquals(2, requests.get());
        } finally {
            server.stop(0);
        }
    }

    /// Runs a fresh task against the test's cache repository.
    private static <T extends @Nullable Object> T runWithCache(FetchTask<T> task, CacheRepository repository) throws Exception {
        task.setCacheRepository(repository);
        return task.run();
    }

    /// A file can be downloaded before the launcher selects a common directory.
    /// Cache lookups miss and an optional cache write must not undo installation.
    @Test
    void downloadsWithoutConfiguredCache(@TempDir Path directory) throws Exception {
        var repository = new CacheRepository();
        var requests = new AtomicInteger();
        var server = startFileServer(requests);
        try {
            var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/file");
            Path file = directory.resolve("download");
            runWithCache(new FileDownloadTask(url.href(), file), repository);
            assertEquals("x", Files.readString(file));
            assertTrue(repository.snapshot(url).validators().isEmpty());
            assertEquals(1, requests.get());
        } finally {
            server.stop(0);
        }
    }

    /// Conflicting or malformed Content-Length headers fail with an IOException
    /// without throwing NumberFormatException or replacing the destination file.
    @ParameterizedTest
    @ValueSource(strings = {"conflicting", "malformed"})
    void rejectsInvalidContentLength(String mode, @TempDir Path directory) throws Exception {
        try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(5000);
            var responder = Schedulers.io().submit(() -> {
                try (Socket socket = server.accept()) {
                    var reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                    while (true) {
                        @Nullable String line = reader.readLine();
                        if (line == null || line.isEmpty())
                            break;
                    }
                    String headers = mode.equals("conflicting")
                            ? "Content-Length: 10\r\nContent-Length: 20\r\n"
                            : "Content-Length: abc\r\n";
                    String response = "HTTP/1.1 200 OK\r\n" + headers + "Connection: close\r\n\r\n0123456789";
                    socket.getOutputStream().write(response.getBytes(StandardCharsets.US_ASCII));
                    socket.getOutputStream().flush();
                }
                return null;
            });
            var repository = new CacheRepository(directory);
            var url = WebURL.parse("http://127.0.0.1:" + server.getLocalPort() + "/file");
            var candidate = new DownloadCandidate(url, null, 0, null, null);
            Path destination = Files.writeString(directory.resolve("destination"), "previous");
            var task = new FileDownloadTask(DownloadCandidates.of(candidate), destination);
            var failure = assertThrows(DownloadException.class, () -> runWithCache(task, repository));
            assertInstanceOf(IOException.class, failure.getCause());
            assertFalse(failure.getCause() instanceof NumberFormatException);
            assertEquals("previous", Files.readString(destination));
            responder.get();
        }
    }

    /// Range validation accepts duplicate identical Content-Length fields and rejects conflicts.
    @Test
    void matchesRangeContentLengthHeaders() {
        var url = WebURL.parse("http://127.0.0.1/file");
        var identical = HttpHeaders.of(Map.of(
                "etag", List.of("\"v1\""),
                "content-range", List.of("bytes 2-5/10"),
                "content-length", List.of("4", " 4 ")), (k, v) -> true);
        var conflicting = HttpHeaders.of(Map.of(
                "etag", List.of("\"v1\""),
                "content-range", List.of("bytes 2-5/10"),
                "content-length", List.of("4", "5")), (k, v) -> true);
        var missing = HttpHeaders.of(Map.of(
                "etag", List.of("\"v1\""),
                "content-range", List.of("bytes 2-5/10")), (k, v) -> true);
        assertTrue(FetchTask.matchesRange(new UrlResponseInfo(206, url, identical), 2, 6, 10, "\"v1\""));
        assertFalse(FetchTask.matchesRange(new UrlResponseInfo(206, url, conflicting), 2, 6, 10, "\"v1\""));
        assertFalse(FetchTask.matchesRange(new UrlResponseInfo(206, url, missing), 2, 6, 10, "\"v1\""));
    }

    /// A partial response to a full GET must never be published as an entire file.
    @Test
    void rejectsUnsolicitedPartialContent(@TempDir Path directory) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Content-Range", "bytes 0-2/7");
                exchange.sendResponseHeaders(206, 3);
                exchange.getResponseBody().write("old".getBytes(StandardCharsets.US_ASCII));
            }
        });
        server.start();
        try {
            var repository = new CacheRepository(directory);
            var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            var candidates = DownloadCandidates.of(new DownloadCandidate(url, null, 0, null, null));
            Path destination = Files.writeString(directory.resolve("destination"), "previous");
            var task = new FileDownloadTask(candidates, destination);
            var failure = assertThrows(DownloadException.class, () -> runWithCache(task, repository));
            assertInstanceOf(ResponseCodeException.class, failure.getCause());
            assertEquals("previous", Files.readString(destination));
        } finally {
            server.stop(0);
        }
    }

    /// Equal strong entity tags on different resources do not make their bytes interchangeable.
    /// Only the original final URL may receive a range request for its missing suffix.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void scopesResumeToFinalUrl(boolean changeTarget, @TempDir Path directory) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var attempts = new AtomicInteger();
        var ranges = new CopyOnWriteArrayList<String>();
        server.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                var headers = exchange.getRequestHeaders();
                if (headers.containsKey("Range") || headers.containsKey("If-Range"))
                    ranges.add(path + " " + headers.getFirst("Range") + " " + headers.getFirst("If-Range")
                            + " " + headers.getFirst("Accept-Encoding"));
                if (path.equals("/entry")) {
                    String target = attempts.incrementAndGet() > 1 && changeTarget ? "/new" : "/old";
                    exchange.getResponseHeaders().set("Location", target);
                    exchange.sendResponseHeaders(302, -1);
                    return;
                }
                exchange.getResponseHeaders().set("ETag", "\"1\"");
                if (attempts.get() == 1) {
                    exchange.getResponseHeaders().set("Connection", "close");
                    exchange.sendResponseHeaders(200, 7);
                    exchange.getResponseBody().write("old".getBytes(StandardCharsets.US_ASCII));
                    exchange.getResponseBody().flush();
                } else if (headers.containsKey("Range")) {
                    exchange.getResponseHeaders().set("Content-Range", "bytes 3-6/7");
                    exchange.sendResponseHeaders(206, 4);
                    exchange.getResponseBody().write("tail".getBytes(StandardCharsets.US_ASCII));
                } else {
                    exchange.sendResponseHeaders(200, 7);
                    exchange.getResponseBody().write("newtail".getBytes(StandardCharsets.US_ASCII));
                }
            }
        });
        server.start();
        try {
            var repository = new CacheRepository(directory);
            var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/entry");
            var candidates = DownloadCandidates.of(new DownloadCandidate(url, null, 1, null, null));
            Path destination = directory.resolve("destination");
            runWithCache(new FileDownloadTask(candidates, destination), repository);
            assertEquals(changeTarget ? "newtail" : "oldtail", Files.readString(destination));
            assertEquals(changeTarget ? List.of() : List.of("/old bytes=3- \"1\" identity"), ranges);
            assertEquals(2, attempts.get());
        } finally {
            server.stop(0);
        }
    }

    /// A partial response with an unsupported coding cannot extend an unencoded
    /// prefix. The downloader must discard it and retry with an unconditional GET.
    @Test
    void restartsAfterEncodedResume(@TempDir Path directory) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new AtomicInteger();
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("ETag", "\"version\"");
                if (requests.incrementAndGet() == 1) {
                    exchange.getResponseHeaders().set("Connection", "close");
                    exchange.sendResponseHeaders(200, 7);
                    exchange.getResponseBody().write("old".getBytes(StandardCharsets.US_ASCII));
                    exchange.getResponseBody().flush();
                } else if (exchange.getRequestHeaders().containsKey("Range")) {
                    exchange.getResponseHeaders().set("Content-Range", "bytes 3-6/7");
                    exchange.getResponseHeaders().set("Content-Encoding", "br");
                    exchange.sendResponseHeaders(206, 4);
                    exchange.getResponseBody().write(new byte[4]);
                } else {
                    exchange.sendResponseHeaders(200, 7);
                    exchange.getResponseBody().write("newtail".getBytes(StandardCharsets.US_ASCII));
                }
            }
        });
        server.start();
        try {
            var repository = new CacheRepository(directory);
            var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/file");
            var candidates = DownloadCandidates.of(new DownloadCandidate(url, null, 1, null, null));
            Path destination = directory.resolve("destination");
            runWithCache(new FileDownloadTask(candidates, destination), repository);
            assertEquals(3, requests.get());
            assertEquals("newtail", Files.readString(destination));
        } finally {
            server.stop(0);
        }
    }

    /// The validator for a redirected response belongs to the target URL.
    @Test
    void revalidatesRedirectTarget(@TempDir Path directory) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var validations = new AtomicInteger();
        server.createContext("/entry", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Location", "/file");
                exchange.sendResponseHeaders(302, -1);
            }
        });
        server.createContext("/file", exchange -> {
            try (exchange) {
                if ("\"1\"".equals(exchange.getRequestHeaders().getFirst("If-None-Match"))) {
                    validations.incrementAndGet();
                    exchange.sendResponseHeaders(304, -1);
                } else {
                    exchange.getResponseHeaders().set("ETag", "\"1\"");
                    exchange.sendResponseHeaders(200, 3);
                    exchange.getResponseBody().write("abc".getBytes(StandardCharsets.US_ASCII));
                }
            }
        });
        server.start();
        try {
            var repository = new CacheRepository(directory);
            var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/entry");
            var candidates = DownloadCandidates.of(new DownloadCandidate(url, null, 0, null, null));
            for (int i = 0; i < 2; i++) {
                Path destination = directory.resolve("destination" + i);
                runWithCache(new FileDownloadTask(candidates, destination), repository);
                assertEquals("abc", Files.readString(destination));
            }
            assertEquals(1, validations.get());
        } finally {
            server.stop(0);
        }
    }

    /// Last-Modified allows revalidation without an ETag.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void conditionalRequestWithoutETag(boolean hasLastModified, @TempDir Path directory) throws Exception {
        String timestamp = "Thu, 27 Oct 2022 07:23:58 GMT";
        byte @Unmodifiable [] body = "cached content".getBytes(StandardCharsets.UTF_8);
        var conditionalRequests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                if (timestamp.equals(exchange.getRequestHeaders().getFirst("If-Modified-Since"))) {
                    conditionalRequests.incrementAndGet();
                    exchange.sendResponseHeaders(304, -1);
                } else {
                    exchange.getResponseHeaders().set("Cache-Control", "no-cache, max-age=3600");
                    if (hasLastModified)
                        exchange.getResponseHeaders().set("Last-Modified", timestamp);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            }
        });
        server.start();
        try {
            WebURL url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            var repository = new CacheRepository(directory);
            assertEquals("cached content", runWithCache(new GetTask(url), repository));
            assertEquals("cached content", runWithCache(new GetTask(url), new CacheRepository(directory)));
            assertEquals(hasLastModified ? 1 : 0, conditionalRequests.get());
        } finally {
            server.stop(0);
        }
    }

    /// Checks whether a conditional 304 response refreshes, retains, or evicts cached entries on disk.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "max-age=3600              | 0    | false | true  | true",
            "max-age=3600              | 0    | true  | true  | true",
            "max-age=3600              | 3600 | false | false | true",
            "s-maxage=3600, max-age=0  | 0    | false | false | true",
            "No-Store, max-age=3600    | 0    | false | false | false",
            "no-cache, max-age=3600    | 0    | false | false | true"
    })
    void revalidatedCache(String policy, long age, boolean bmclapi, boolean fresh, boolean retained,
                          @TempDir Path directory) throws Exception {
        var requests = new AtomicInteger();
        byte @Unmodifiable [] body = "old".getBytes(StandardCharsets.UTF_8);
        String hash = DigestUtils.digestToString(CacheRepository.SHA1, body);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                int request = requests.incrementAndGet();
                var headers = exchange.getResponseHeaders();
                if (request == 2 && "\"old\"".equals(exchange.getRequestHeaders().getFirst("If-None-Match"))) {
                    headers.set("ETag", "\"old\"");
                    headers.set("Cache-Control", policy);
                    headers.set("Age", Long.toString(age));
                    if (bmclapi)
                        headers.set("X-BMCLAPI-Hash", hash);
                    exchange.sendResponseHeaders(304, -1);
                    return;
                }
                headers.set("Cache-Control", "no-cache");
                headers.set("ETag", request == 1 ? "\"old\"" : "\"new\"");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(request == 1 ? body : "new".getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        try {
            var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            var repository = new CacheRepository(directory);
            assertEquals("old", runWithCache(new GetTask(url), repository));
            assertEquals("old", runWithCache(new GetTask(url), repository));
            var reloaded = new CacheRepository(directory);
            assertEquals(retained, !reloaded.snapshot(url).validators().isEmpty());
            assertEquals(fresh ? "old" : "new", runWithCache(new GetTask(url), reloaded));
            assertEquals(fresh ? 2 : 3, requests.get());
        } finally {
            server.stop(0);
        }
    }

    /// Retains the stored max-age directive when a 304 omits Cache-Control and Expires.
    @Test
    void revalidatedCacheWithoutFreshnessHeaders(@TempDir Path directory) throws Exception {
        var requests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                int request = requests.incrementAndGet();
                var headers = exchange.getResponseHeaders();
                if (request == 2 && "\"old\"".equals(exchange.getRequestHeaders().getFirst("If-None-Match"))) {
                    headers.set("ETag", "\"old\"");
                    exchange.sendResponseHeaders(304, -1);
                    return;
                }
                // Make the initial response immediately stale while preserving max-age=3600; HttpServer overwrites Date.
                headers.set("Age", "3601");
                headers.set("Cache-Control", "max-age=3600");
                headers.set("ETag", "\"old\"");
                byte @Unmodifiable [] body = "old".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            var repository = new CacheRepository(directory);
            assertEquals("old", runWithCache(new GetTask(url), repository));
            assertEquals("old", runWithCache(new GetTask(url), repository));
            assertEquals("old", runWithCache(new GetTask(url), new CacheRepository(directory)));
            assertEquals(2, requests.get());
        } finally {
            server.stop(0);
        }
    }

    /// A redirect selects the target's validator, refreshes only the target, and later reuses it while fresh.
    @Test
    void redirectRevalidatesTarget(@TempDir Path directory) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var sourceRequests = new AtomicInteger();
        var targetRequests = new AtomicInteger();
        var source = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/source");
        var target = source.resolve("/target");
        var repository = new CacheRepository(directory);
        repository.cacheText(new UrlResponseInfo(200, source,
                HttpHeaders.of(Map.of("ETag", List.of("\"source\"")), (k, v) -> true)), "source");
        repository.cacheText(new UrlResponseInfo(200, target,
                HttpHeaders.of(Map.of("ETag", List.of("\"target\"")), (k, v) -> true)), "target");
        server.createContext("/source", exchange -> {
            try (exchange) {
                sourceRequests.incrementAndGet();
                exchange.getResponseHeaders().set("Location", "/target");
                exchange.sendResponseHeaders(302, -1);
            }
        });
        server.createContext("/target", exchange -> {
            try (exchange) {
                targetRequests.incrementAndGet();
                if (!"\"target\"".equals(exchange.getRequestHeaders().getFirst("If-None-Match"))) {
                    exchange.sendResponseHeaders(503, -1);
                    return;
                }
                exchange.getResponseHeaders().set("Cache-Control", "max-age=3600");
                exchange.sendResponseHeaders(304, -1);
            }
        });
        server.start();
        try {
            var candidates = DownloadCandidates.of(new DownloadCandidate(source, null, 0, null, null));
            assertEquals("target", runWithCache(new GetTask(candidates), repository));
            repository.changeDirectory(directory);
            assertEquals("target", Files.readString(Objects.requireNonNull(repository.getCachedResponse(target)).file()));
            assertNull(repository.getCachedResponse(source));
            assertEquals(Map.of("if-none-match", "\"source\""), repository.snapshot(source).validators());
            assertEquals("target", runWithCache(new GetTask(candidates), repository));
            assertEquals(2, sourceRequests.get());
            assertEquals(1, targetRequests.get());
        } finally {
            server.stop(0);
        }
    }

    /// A redirect's content hash rules out both direct reuse and revalidation of a different target body.
    @ParameterizedTest
    @ValueSource(strings = {"max-age=3600", "no-cache"})
    void redirectHashOverridesTargetCache(String policy, @TempDir Path directory) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var source = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/source");
        var target = source.resolve("/target");
        var repository = new CacheRepository(directory);
        repository.cacheText(new UrlResponseInfo(200, target, HttpHeaders.of(Map.of(
                "ETag", List.of("\"old\""), "Cache-Control", List.of(policy)), (k, v) -> true)), "old");
        byte @Unmodifiable [] body = "new".getBytes(StandardCharsets.UTF_8);
        String hash = DigestUtils.digestToString(CacheRepository.SHA1, body);
        server.createContext("/source", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Location", "/target");
                exchange.getResponseHeaders().set("X-BMCLAPI-Hash", hash);
                exchange.sendResponseHeaders(302, -1);
            }
        });
        server.createContext("/target", exchange -> {
            try (exchange) {
                if (exchange.getRequestHeaders().containsKey("If-None-Match")) {
                    exchange.sendResponseHeaders(304, -1);
                    return;
                }
                exchange.getResponseHeaders().set("Cache-Control", "max-age=3600");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            Path file = directory.resolve("download");
            runWithCache(new FileDownloadTask(DownloadCandidates.of(source), file), repository);
            assertArrayEquals(body, Files.readAllBytes(file));
            assertEquals(hash, new CacheRepository(directory).snapshot(target).hash());
        } finally {
            server.stop(0);
        }
    }

    /// Rejects a 304 whose validator or BMCLAPI hash conflicts with the cached entry.
    @ParameterizedTest
    @ValueSource(strings = {"etag", "last-modified", "bmclapi-cached", "bmclapi-uncached"})
    void conflictingResponseValidator(String mode, @TempDir Path directory) throws Exception {
        var repository = new CacheRepository(directory);
        byte @Unmodifiable [] updated = "new".getBytes(StandardCharsets.UTF_8);
        String updatedHash = DigestUtils.digestToString(CacheRepository.SHA1, updated);
        if ("bmclapi-cached".equals(mode))
            repository.cacheFile(Files.write(directory.resolve("other"), updated), CacheRepository.SHA1, updatedHash);

        var requests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                int request = requests.incrementAndGet();
                var headers = exchange.getResponseHeaders();
                boolean conditional = exchange.getRequestHeaders().containsKey("If-None-Match")
                        || exchange.getRequestHeaders().containsKey("If-Modified-Since");
                if ("last-modified".equals(mode)) {
                    headers.set("Last-Modified", request == 1 ? "Thu, 27 Oct 2022 07:23:58 GMT" : "Fri, 28 Oct 2022 07:23:58 GMT");
                } else if ("etag".equals(mode)) {
                    headers.set("ETag", request == 1 ? "\"old\"" : "\"new\"");
                } else {
                    headers.set("ETag", "W/\"v1\"");
                    if (conditional)
                        headers.set("X-BMCLAPI-Hash", updatedHash);
                }
                if (conditional) {
                    headers.set("Cache-Control", "max-age=3600");
                    exchange.sendResponseHeaders(304, -1);
                    return;
                }
                byte @Unmodifiable [] body = request == 1 ? "old".getBytes(StandardCharsets.UTF_8) : updated;
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            assertEquals("old", runWithCache(new GetTask(url), repository));
            if (mode.startsWith("bmclapi-")) {
                Path file = Objects.requireNonNull(runWithCache(new CacheFileTask(url), repository));
                assertArrayEquals(updated, Files.readAllBytes(file));
            } else {
                assertEquals("new", runWithCache(new GetTask(url), repository));
            }
            assertEquals("bmclapi-cached".equals(mode) ? 2 : 3, requests.get());
            if (mode.startsWith("bmclapi-")) {
                repository.changeDirectory(directory);
                assertTrue(repository.snapshot(url).validators().isEmpty() == "bmclapi-cached".equals(mode));
            }
        } finally {
            server.stop(0);
        }
    }

    /// An unsolicited partial response or an error with a cached hash cannot complete a full download.
    @ParameterizedTest
    @ValueSource(ints = {206, 404, 503})
    void invalidResponseCannotPublishContent(int status, @TempDir Path directory) throws Exception {
        var repository = new CacheRepository(directory);
        Path body = Files.writeString(directory.resolve("cached"), "old");
        String hash = DigestUtils.digestToString(CacheRepository.SHA1, body);
        repository.cacheFile(body, CacheRepository.SHA1, hash);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Cache-Control", "max-age=3600");
                if (status == 206)
                    exchange.getResponseHeaders().set("Content-Range", "bytes 3-5/6");
                else
                    exchange.getResponseHeaders().set("X-BMCLAPI-Hash", hash);
                exchange.sendResponseHeaders(status, 3);
                exchange.getResponseBody().write("end".getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        try {
            var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            var candidates = DownloadCandidates.of(new DownloadCandidate(url, null, 0, null, null));
            Path destination = Files.writeString(directory.resolve("destination"), "previous");
            var task = new FileDownloadTask(candidates, destination);
            assertThrows(DownloadException.class, () -> runWithCache(task, repository));
            assertEquals("previous", Files.readString(destination));
            assertNull(repository.snapshot(url).hash());
        } finally {
            server.stop(0);
        }
    }

    /// Query strings distinguish cache entries, and only a positive max-age permits reuse without validators.
    @Test
    void maxAgeWithoutValidators(@TempDir Path directory) throws Exception {
        var requests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                byte @Unmodifiable [] body = Integer.toString(requests.incrementAndGet()).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Cache-Control", exchange.getRequestURI().getQuery());
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var repository = new CacheRepository(directory);
            var fresh = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/?max-age=3600");
            var stale = fresh.resolve("/?max-age=0");
            assertEquals("1", runWithCache(new GetTask(fresh), repository));
            assertEquals("2", runWithCache(new GetTask(stale), repository));
            assertEquals("1", runWithCache(new GetTask(fresh), repository));
            assertEquals("3", runWithCache(new GetTask(stale), repository));
        } finally {
            server.stop(0);
        }
    }

    /// A redirected 304 updates freshness while preserving the original bytes and charset.
    @Test
    void streamedAndCachedResults(@TempDir Path directory) throws Exception {
        var repository = new CacheRepository(directory);
        String text = "caf\u00e9";
        byte @Unmodifiable [] bytes = text.getBytes(StandardCharsets.ISO_8859_1);
        String sha1 = DigestUtils.digestToString(CacheRepository.SHA1, bytes);
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/start", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Location", "/artifact");
                exchange.sendResponseHeaders(302, -1);
            }
        });
        server.createContext("/artifact", exchange -> {
            try (exchange) {
                int request = requests.incrementAndGet();
                exchange.getResponseHeaders().set("Cache-Control", request <= 2 ? "no-cache" : "max-age=3600");
                if (request > 1) {
                    boolean conditional = "\"revision\"".equals(exchange.getRequestHeaders().getFirst("If-None-Match"));
                    exchange.sendResponseHeaders(conditional ? 304 : 400, -1);
                    return;
                }
                exchange.getResponseHeaders().set("Content-Type", "text/plain; x-charset=ascii; Charset=\"ISO-8859-1\"");
                exchange.getResponseHeaders().set("ETag", "\"revision\"");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            WebURL url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/artifact");
            WebURL start = url.resolve("/start");
            assertEquals(text, runWithCache(new GetTask(start), repository));
            var reloaded = new CacheRepository(directory);
            DownloadCandidates candidates = DownloadCandidates.of(url);
            Path file = Objects.requireNonNull(runWithCache(new CacheFileTask(candidates, sha1), reloaded));
            assertArrayEquals(bytes, Files.readAllBytes(file));

            Path destination = directory.resolve("downloaded");
            var download = new FileDownloadTask(candidates, destination, new FileDownloadTask.IntegrityCheck(CacheRepository.SHA1, sha1));
            download.setCaching(true);
            runWithCache(download, repository);
            assertArrayEquals(bytes, Files.readAllBytes(destination));
            assertEquals(1, requests.get());

            runWithCache(new FileDownloadTask(DownloadCandidates.of(start), destination), reloaded);
            assertArrayEquals(bytes, Files.readAllBytes(destination));
            assertEquals(2, requests.get());
            assertEquals(text, runWithCache(new GetTask(start), new CacheRepository(directory)));
            assertEquals(text, runWithCache(new GetTask(url), reloaded));
            assertEquals(file, runWithCache(new CacheFileTask(url), reloaded));
            runWithCache(new FileDownloadTask(candidates, destination), repository);
            assertArrayEquals(bytes, Files.readAllBytes(destination));
            assertEquals(3, requests.get());
        } finally {
            server.stop(0);
        }
    }

    /// A 304 can validate only the representation named by the original conditional
    /// request. A cached file retains its charset even when a later response omits it.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void revalidatesOriginalRepresentation(boolean replaceEntry, @TempDir Path directory) throws Exception {
        var repository = new CacheRepository();
        repository.changeDirectory(directory);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/artifact");
        var requests = new AtomicInteger();
        String text = "caf\u00e9";
        byte @Unmodifiable [] bytes = text.getBytes(StandardCharsets.ISO_8859_1);
        server.createContext("/", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                if ("\"first\"".equals(exchange.getRequestHeaders().getFirst("If-None-Match"))) {
                    if (replaceEntry) {
                        var headers = HttpHeaders.of(Map.of("etag", List.of("\"other\"")), (name, value) -> true);
                        repository.cacheText(new UrlResponseInfo(200, url, headers), "other");
                    }
                    exchange.sendResponseHeaders(304, -1);
                    return;
                }
                exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=ISO-8859-1");
                exchange.getResponseHeaders().set("ETag", "\"first\"");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var candidates = DownloadCandidates.of(new DownloadCandidate(url, null, 0, null, null));
            Path file = directory.resolve("artifact");
            runWithCache(new FileDownloadTask(candidates, file), repository);
            assertArrayEquals(bytes, Files.readAllBytes(file));
            assertEquals(text, runWithCache(new GetTask(candidates), repository));
            assertEquals(replaceEntry ? 3 : 2, requests.get());
        } finally {
            server.stop(0);
        }
    }

    /// A server-supplied SHA-1 must not override the caller's checksum, even for a cache hit.
    @Test
    void bmclapiCacheRespectsExpectedChecksum(@TempDir Path directory) throws Exception {
        CacheRepository repository = new CacheRepository();
        repository.changeDirectory(directory);
        Path stale = Files.writeString(directory.resolve("stale"), "old");
        String staleSha1 = DigestUtils.digestToString(CacheRepository.SHA1, stale);
        repository.cacheFile(stale, CacheRepository.SHA1, staleSha1);
        byte @Unmodifiable [] body = "new".getBytes(StandardCharsets.UTF_8);
        String sha1 = DigestUtils.digestToString(CacheRepository.SHA1, body);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("X-BMCLAPI-Hash", staleSha1);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            WebURL url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/artifact");
            var candidates = DownloadCandidates.of(new DownloadCandidate(url, null, 0, null, null));
            Path destination = directory.resolve("destination");
            // The response body differs from the cache. Only the cached copy matches this SHA-256.
            var matching = new FileDownloadTask.IntegrityCheck("SHA-256", DigestUtils.digestToString("SHA-256", stale));
            runWithCache(new FileDownloadTask(candidates, destination, matching), repository);
            assertEquals("old", Files.readString(destination));

            var download = new FileDownloadTask(candidates, destination, new FileDownloadTask.IntegrityCheck(CacheRepository.SHA1, sha1));
            download.setCaching(true);
            runWithCache(download, repository);
            assertArrayEquals(body, Files.readAllBytes(destination));

            Files.writeString(destination, "previous");
            var mismatch = new FileDownloadTask(candidates, destination, new FileDownloadTask.IntegrityCheck("SHA-256", "0".repeat(64)));
            DownloadException failure = assertThrows(DownloadException.class, () -> runWithCache(mismatch, repository));
            assertInstanceOf(ChecksumMismatchException.class, failure.getCause());
            assertEquals("previous", Files.readString(destination));

            // Use a separate repository so the preceding download cannot satisfy the initial lookup.
            CacheRepository other = new CacheRepository();
            other.changeDirectory(directory.resolve("other"));
            other.cacheFile(stale, CacheRepository.SHA1, staleSha1);
            Path cached = Objects.requireNonNull(runWithCache(new CacheFileTask(candidates, sha1), other));
            assertArrayEquals(body, Files.readAllBytes(cached));
        } finally {
            server.stop(0);
        }
    }

    /// A replacement applies its storage policy even if its bytes are already cached by hash.
    @ParameterizedTest
    @CsvSource({
            "true,  max-age=3600, false",
            "false, max-age=3600, false",
            "false, no-store,     false",
            "true,  no-store,     true",
            "true,  max-age=3600, true"
    })
    void remoteCacheRespectsExpectedChecksum(boolean fresh, String policy, boolean hashHit,
                                            @TempDir Path directory) throws Exception {
        CacheRepository repository = new CacheRepository();
        repository.changeDirectory(directory);
        AtomicInteger requests = new AtomicInteger();
        byte @Unmodifiable [] body = "new".getBytes(StandardCharsets.UTF_8);
        String hash = DigestUtils.digestToString(CacheRepository.SHA1, body);
        if (hashHit)
            repository.cacheFile(Files.write(directory.resolve("other"), body), CacheRepository.SHA1, hash);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                int request = requests.incrementAndGet();
                if (exchange.getRequestHeaders().containsKey("If-None-Match")) {
                    exchange.getResponseHeaders().set("Cache-Control", "max-age=3600");
                    exchange.sendResponseHeaders(304, -1);
                    return;
                }
                byte @Unmodifiable [] bytes = request == 1 ? "old".getBytes(StandardCharsets.UTF_8) : body;
                exchange.getResponseHeaders().set("ETag", request == 1 ? "\"old\"" : "\"new\"");
                if (hashHit && request == 2)
                    exchange.getResponseHeaders().set("X-BMCLAPI-Hash", hash);
                if (fresh || request > 1)
                    exchange.getResponseHeaders().set("Cache-Control", request == 1 ? "max-age=3600" : policy);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            WebURL url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/artifact");
            assertEquals("old", runWithCache(new GetTask(url), repository));
            var candidates = DownloadCandidates.of(new DownloadCandidate(url, null, 0, null, null));
            var check = new FileDownloadTask.IntegrityCheck("SHA-256", DigestUtils.digestToString("SHA-256", body));
            Path destination = directory.resolve("destination");
            runWithCache(new FileDownloadTask(candidates, destination, check), repository);
            assertArrayEquals(body, Files.readAllBytes(destination));
            int downloadRequests = fresh ? 2 : 3;
            assertEquals(downloadRequests, requests.get());
            var reloaded = new CacheRepository(directory);
            boolean noStore = "no-store".equals(policy);
            if (noStore)
                assertNull(reloaded.snapshot(url).hash());
            assertEquals("new", runWithCache(new GetTask(url), reloaded));
            assertEquals(downloadRequests + (noStore ? 1 : 0), requests.get());
        } finally {
            server.stop(0);
        }
    }

    /// Registered checks can reject a checksum-matched entry before it replaces the destination.
    @Test
    void rejectedLocalCachePreservesDestination(@TempDir Path directory) throws Exception {
        CacheRepository repository = new CacheRepository();
        repository.changeDirectory(directory);
        Path source = Files.writeString(directory.resolve("source"), "invalid");
        String sha1 = DigestUtils.digestToString(CacheRepository.SHA1, source);
        Path cached = repository.cacheFile(source, CacheRepository.SHA1, sha1);
        Path destination = Files.writeString(directory.resolve("destination"), "previous");
        // An unusable candidate prevents a fallback download from replacing the destination.
        var task = new FileDownloadTask(DownloadCandidates.of("invalid URL"), destination,
                new FileDownloadTask.IntegrityCheck(CacheRepository.SHA1, sha1));
        task.setCaching(true);
        List<Path> checked = new ArrayList<>();
        task.addIntegrityCheckHandler((file, target) -> {
            checked.add(file);
            assertEquals(destination, target);
            assertFalse(Files.isSameFile(cached, file));
            assertEquals("invalid", Files.readString(file));
            throw new IOException("Rejected cached contents");
        });

        assertThrows(DownloadException.class, () -> runWithCache(task, repository));
        assertEquals(1, checked.size());
        assertFalse(Files.exists(checked.get(0)));
        assertEquals("previous", Files.readString(destination));
    }

    /// Cancelling the parent during a cache check must prevent installation for
    /// both content-addressed files and fresh responses selected by URL.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cancellationDuringCacheHitPreservesDestination(boolean byChecksum, @TempDir Path directory) throws Exception {
        var repository = new CacheRepository();
        repository.changeDirectory(directory);
        WebURL url = WebURL.parse("http://127.0.0.1:1/asset");
        var headers = HttpHeaders.of(Map.of("cache-control", List.of("max-age=3600")), (k, v) -> true);
        byte @Unmodifiable [] contents = "replacement".getBytes(StandardCharsets.UTF_8);
        Path cached = Objects.requireNonNull(repository.cacheBytes(new UrlResponseInfo(200, url, headers), contents));
        Path destination = Files.writeString(directory.resolve("destination"), "previous");
        var algorithm = byChecksum ? CacheRepository.SHA1 : "SHA-512";
        var check = new FileDownloadTask.IntegrityCheck(algorithm, DigestUtils.digestToString(algorithm, contents));
        var task = new FileDownloadTask(DownloadCandidates.of(url), destination, check);
        task.setCacheRepository(repository);
        task.setCaching(byChecksum);
        var root = Task.allOf(task);
        List<Path> temporaryFiles = new ArrayList<>();
        task.addIntegrityCheckHandler((source, target) -> {
            temporaryFiles.add(source);
            assertFalse(Files.isSameFile(cached, source));
            assertArrayEquals(contents, Files.readAllBytes(source));
            root.cancel();
        });

        assertThrows(CancellationException.class, root::run);
        assertTrue(task.isCancelled());
        assertEquals(1, temporaryFiles.size());
        assertFalse(Files.exists(temporaryFiles.get(0)));
        assertEquals("previous", Files.readString(destination));
        assertArrayEquals(contents, Files.readAllBytes(cached));
    }

    /// A failed cache write must not discard the decoded text or trigger another download.
    @Test
    void remoteCacheFailureKeepsDecodedText(@TempDir Path directory) throws Exception {
        var repository = new CacheRepository(directory);
        // Block creation of the cache directory.
        Files.createFile(directory.resolve("cache"));
        var requests = new AtomicInteger();
        var server = startFileServer(requests);
        try {
            var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            var task = new GetTask(DownloadCandidates.of(new DownloadCandidate(url, null, 1, null, null)));
            assertEquals("x", runWithCache(task, repository));
            assertEquals("x", task.resultNow());
            assertEquals(1, requests.get());
        } finally {
            server.stop(0);
        }
    }

    /// Starts a server returning a cacheable one-byte file and counting each request.
    private static HttpServer startFileServer(AtomicInteger requests) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                exchange.getResponseHeaders().set("ETag", "\"revision\"");
                exchange.sendResponseHeaders(200, 1);
                exchange.getResponseBody().write('x');
            }
        });
        server.start();
        return server;
    }

    /// A matching local candidate can be installed and cached without downloading it.
    @Test
    void installsLocalCandidate(@TempDir Path directory) throws Exception {
        var cache = new CacheRepository(directory);
        Path source = Files.writeString(directory.resolve("source"), "contents");
        Path destination = directory.resolve("destination");
        String hash = DigestUtils.digestToString(CacheRepository.SHA1, source);
        var task = new FileDownloadTask(DownloadCandidates.of("invalid URL"), destination,
                new FileDownloadTask.IntegrityCheck(CacheRepository.SHA1, hash));
        task.setCandidate(source);
        task.setCaching(true);

        runWithCache(task, cache);
        assertEquals("contents", Files.readString(destination));
        assertNotNull(cache.findCachedFile(CacheRepository.SHA1, hash));
    }

    /// A failed cache write must not prevent installation or trigger another download.
    @Test
    void remoteCacheFailureKeepsPublishedFile(@TempDir Path directory) throws Exception {
        CacheRepository repository = new CacheRepository();
        repository.changeDirectory(directory);
        // A file system error is not a corrupt document that can be overwritten.
        Path index = Files.createDirectories(directory.resolve("cache/etag.json"));
        Path marker = Files.writeString(index.resolve("marker"), "preserve");
        Path destination = Files.writeString(directory.resolve("destination"), "previous");
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = startFileServer(requests);
        try {
            WebURL url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            var candidate = new DownloadCandidate(url, null, 1, null, null);
            runWithCache(new FileDownloadTask(DownloadCandidates.of(candidate), destination), repository);
            assertEquals("x", Files.readString(destination));
            assertEquals("preserve", Files.readString(marker));
            assertEquals(1, requests.get());
        } finally {
            server.stop(0);
        }
    }

    /// Cancellation during completion aborts retries and fallback for both HTTP and file URLs.
    @Test
    void cancellationDuringFinishStopsRetries(@TempDir Path directory) throws IOException {
        CacheRepository repository = new CacheRepository();
        repository.changeDirectory(directory);
        Path source = Files.writeString(directory.resolve("source"), "x");
        Path destination = Files.writeString(directory.resolve("destination"), "previous");
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = startFileServer(requests);
        try {
            WebURL http = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            WebURL local = WebURL.parse(source.toUri().toString());
            for (WebURL url : List.of(local, http)) {
                var candidate = new DownloadCandidate(url, null, 1, null, null);
                var task = new FileDownloadTask(DownloadCandidates.of(candidate, DownloadCandidate.of(local)), destination);
                List<Path> temporaryFiles = new ArrayList<>();
                task.addIntegrityCheckHandler((temporary, target) -> {
                    temporaryFiles.add(temporary);
                    throw new CancellationException();
                });

                assertThrows(CancellationException.class, () -> runWithCache(task, repository));
                assertEquals(1, temporaryFiles.size());
                assertFalse(Files.exists(temporaryFiles.get(0)));
                assertEquals("previous", Files.readString(destination));
            }
            assertEquals(1, requests.get());
        } finally {
            server.stop(0);
        }
    }

    /// Checks that a rejected file never replaces the destination and its temporary sink is removed.
    @Test
    void failedIntegrityCheckDiscardsTemporaryFile(@TempDir Path directory) throws Exception {
        Path source = Files.writeString(directory.resolve("source"), "invalid");
        Path destination = Files.writeString(directory.resolve("destination"), "previous");
        DownloadCandidate candidate = new DownloadCandidate(WebURL.parse(source.toUri().toString()), null, 0, null, null);
        var task = new FileDownloadTask(DownloadCandidates.of(candidate), destination);
        List<Path> temporaryFiles = new ArrayList<>();
        task.addIntegrityCheckHandler((temporary, target) -> {
            temporaryFiles.add(temporary);
            assertEquals("invalid", Files.readString(temporary));
            throw new IOException("Invalid contents");
        });

        CacheRepository repository = new CacheRepository();
        repository.changeDirectory(directory);
        task.setCacheRepository(repository);
        assertThrows(DownloadException.class, task::run);
        assertThrows(IllegalStateException.class, task::resultNow);
        assertEquals("previous", Files.readString(destination));
        assertEquals(1, temporaryFiles.size());
        assertFalse(Files.exists(temporaryFiles.get(0)));
    }

    /// Cancelling during a transfer preserves the destination and skips the remaining attempts.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cancellationDuringTransferStopsRetries(boolean runDirectly, @TempDir Path directory) throws IOException {
        Path source = Files.writeString(directory.resolve("source"), "new contents");
        Path destination = Files.writeString(directory.resolve("destination"), "previous");
        var candidate = new DownloadCandidate(WebURL.parse(source.toUri().toString()), null, 2, null, null);
        AtomicInteger attempts = new AtomicInteger();
        var download = new FileDownloadTask(DownloadCandidates.of(candidate), destination) {
            /// Counts each attempt independently of progress delivery.
            @Override
            protected void beforeDownload(WebURL url) {
                attempts.incrementAndGet();
            }
        };
        download.addTaskListener(new TaskListener() {
            /// Cancels the transfer after bytes have reached the sink.
            @Override
            public void onTaskProgress(Task<?> task, double fraction) {
                if (task == download && fraction > 0)
                    download.cancel();
            }
        });

        if (runDirectly)
            assertThrows(CancellationException.class, download::run);
        else
            assertFalse(download.test());
        assertInstanceOf(CancellationException.class, download.exceptionNow());
        assertEquals(1, attempts.get());
        assertEquals("previous", Files.readString(destination));
    }
}
