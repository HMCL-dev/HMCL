// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.glavo.url.WebURL;
import org.jackhuang.hmcl.download.DownloadCandidate;
import org.jackhuang.hmcl.download.DownloadCandidates;
import org.jackhuang.hmcl.download.DownloadSplitPolicy;
import org.jackhuang.hmcl.util.CacheRepository;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/// Holds loopback connections open until the downloader terminates. A raw server
/// lets the test observe when the peer actually closes each connection.
@NotNullByDefault
@Isolated
final class HttpSplitCancellationTest {
    /// Length advertised for the incomplete original response.
    private static final int LENGTH = 128 * 1024;

    /// Determines how the two stalled requests should terminate.
    @NotNullByDefault
    private enum Scenario {
        /// No response headers have arrived.
        CANCEL_HEADERS,
        /// Both response bodies are partially consumed.
        CANCEL_BODY,
        /// Interrupts the primary thread while both bodies are stalled.
        INTERRUPT_READ,
        /// Interrupts the primary thread after it has closed its shortened interval.
        INTERRUPT_WAIT,
        /// The second response ends prematurely while the first one is stalled.
        TRUNCATED,
        /// Only the second response supplies bytes past the split point.
        COMPLETE
    }

    /// Creates a task with an isolated cache and a read timeout longer than the test deadlines.
    private static FileDownloadTask download(ServerSocket server, Path destination, int limit) throws IOException {
        server.setSoTimeout(5000);
        var url = WebURL.parse("http://127.0.0.1:" + server.getLocalPort() + "/file");
        var candidate = new DownloadCandidate(url, null, 0, null, Duration.ofSeconds(30),
                new DownloadSplitPolicy(limit, 4096));
        var task = new FileDownloadTask(DownloadCandidates.of(candidate), destination);
        var repository = new CacheRepository();
        repository.changeDirectory(Objects.requireNonNull(destination.getParent()));
        task.setCacheRepository(repository);
        return task;
    }

    /// Requires shortened or abandoned responses to release their connections well
    /// before the thirty-second read timeout, without draining the original tail.
    @ParameterizedTest
    @EnumSource(Scenario.class)
    void releasesIncompleteResponses(Scenario scenario, @TempDir Path directory) throws Exception {
        try (var server = new ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))) {
            Path destination = Files.writeString(directory.resolve("file"), "previous");
            var task = download(server, destination, 2);
            var owner = new CompletableFuture<Thread>();
            var suffix = new CountDownLatch(1);
            task.addTaskListener(new TaskListener() {
                /// Only the primary can report the first byte. It pauses after 2 KiB
                /// until progress confirms that the second request owns the suffix.
                @Override
                public void onTaskProgress(Task<?> task, double fraction) {
                    if (fraction > 0)
                        owner.complete(Thread.currentThread());
                    if (fraction * LENGTH > 2048)
                        suffix.countDown();
                }
            });
            var result = Schedulers.io().submit(task::run);
            try (Socket primary = server.accept()) {
                assertNull(readRequest(primary));
                respond(primary, "200 OK", "Accept-Ranges: bytes", LENGTH);
                Thread primaryThread = owner.get(5, TimeUnit.SECONDS);
                Thread.sleep(1100);
                primary.getOutputStream().write(new byte[1024]);

                try (Socket range = server.accept()) {
                    String bounds = Objects.requireNonNull(readRequest(range));
                    int start = Integer.parseInt(bounds.substring(0, bounds.indexOf('-')));
                    if (scenario != Scenario.CANCEL_HEADERS) {
                        respond(range, "206 Partial Content", "Content-Range: bytes " + bounds + "/" + LENGTH, LENGTH - start);
                        assertTrue(suffix.await(5, TimeUnit.SECONDS));
                    }

                    if (scenario == Scenario.COMPLETE || scenario == Scenario.INTERRUPT_WAIT) {
                        // The primary still advertises LENGTH bytes. Never send its discarded tail.
                        primary.getOutputStream().write(new byte[start - 2048]);
                        assertDisconnected(primary);
                        if (scenario == Scenario.COMPLETE) {
                            byte[] expected = new byte[LENGTH];
                            expected[LENGTH - 1] = 42;
                            range.getOutputStream().write(expected, start + 1024, LENGTH - start - 1024);
                            result.get(4, TimeUnit.SECONDS);
                            assertArrayEquals(expected, Files.readAllBytes(destination));
                            return;
                        }
                    }

                    // Allow the client to enter the next blocking read or wait.
                    Thread.sleep(100);
                    if (scenario == Scenario.TRUNCATED)
                        range.shutdownOutput();
                    else if (scenario == Scenario.INTERRUPT_READ || scenario == Scenario.INTERRUPT_WAIT)
                        primaryThread.interrupt();
                    else
                        Schedulers.io().submit(task::cancel).get(4, TimeUnit.SECONDS);

                    var failure = assertThrows(ExecutionException.class, () -> result.get(4, TimeUnit.SECONDS));
                    if (scenario == Scenario.TRUNCATED)
                        assertInstanceOf(DownloadException.class, failure.getCause());
                    else
                        assertInstanceOf(CancellationException.class, failure.getCause());
                    assertEquals("previous", Files.readString(destination));
                    if (scenario != Scenario.INTERRUPT_WAIT)
                        assertDisconnected(primary);
                    assertDisconnected(range);
                }
            }
        }
    }

    /// One of two simultaneous proposals succeeds before the other becomes obsolete.
    /// A single subsequent sample must suffice to trigger the next probe.
    @Test
    void continuesAfterLastProposalIsOvertaken(@TempDir Path directory) throws Exception {
        try (var server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Path destination = directory.resolve("file");
            var task = download(server, destination, 4);
            var prefix = new CountDownLatch(1);
            var firstSplit = new CountDownLatch(1);
            var secondSplit = new CountDownLatch(1);
            task.addTaskListener(new TaskListener() {
                /// Each new response sends one KiB after all earlier responses pause.
                @Override
                public void onTaskProgress(Task<?> task, double fraction) {
                    if (fraction > 0)
                        prefix.countDown();
                    if (fraction * LENGTH >= 3072)
                        firstSplit.countDown();
                    if (fraction * LENGTH >= 7168)
                        secondSplit.countDown();
                }
            });
            var result = Schedulers.io().submit(task::run);
            try (Socket primary = server.accept()) {
                assertNull(readRequest(primary));
                respond(primary, "200 OK", "Accept-Ranges: bytes", LENGTH);
                assertTrue(prefix.await(5, TimeUnit.SECONDS));
                Thread.sleep(1100);
                primary.getOutputStream().write(new byte[1024]);
                try (Socket first = server.accept()) {
                    int middle = respondToSuffix(first, Objects.requireNonNull(readRequest(first)));
                    assertTrue(firstSplit.await(5, TimeUnit.SECONDS));
                    Thread.sleep(1100);
                    first.getOutputStream().write(new byte[3072]);

                    try (Socket a = server.accept(); Socket b = server.accept()) {
                        String aBounds = Objects.requireNonNull(readRequest(a));
                        String bBounds = Objects.requireNonNull(readRequest(b));
                        // The proposed suffix of the first range still ends at the end of the file.
                        boolean aIsTail = aBounds.endsWith("-" + (LENGTH - 1));
                        int tail = respondToSuffix(aIsTail ? a : b, aIsTail ? aBounds : bBounds);
                        assertTrue(secondSplit.await(5, TimeUnit.SECONDS));
                        primary.getOutputStream().write(new byte[38 * 1024]);
                        assertDisconnected(aIsTail ? b : a);

                        Thread.sleep(1100);
                        first.getOutputStream().write(new byte[8192]);
                        try (Socket next = server.accept()) {
                            assertNotNull(readRequest(next));
                            // An unfinished error body must also be cancelled promptly.
                            respond(next, "416 Range Not Satisfiable", "Content-Range: bytes */" + LENGTH, LENGTH);
                            assertDisconnected(next);
                        }
                        primary.getOutputStream().write(new byte[middle - 40 * 1024]);
                        first.getOutputStream().write(new byte[tail - middle - 12 * 1024]);
                        (aIsTail ? a : b).getOutputStream().write(new byte[LENGTH - tail - 1024]);
                        result.get(4, TimeUnit.SECONDS);
                        assertEquals(LENGTH, Files.size(destination));
                    }
                }
            }
        }
    }

    /// Starts a response covering the requested suffix and returns its start offset.
    private static int respondToSuffix(Socket socket, String bounds) throws IOException {
        int start = Integer.parseInt(bounds.substring(0, bounds.indexOf('-')));
        respond(socket, "206 Partial Content", "Content-Range: bytes " + bounds + "/" + LENGTH, LENGTH - start);
        return start;
    }

    /// Consumes a request and returns the requested byte bounds, or null for a full GET.
    private static @Nullable String readRequest(Socket socket) throws IOException {
        socket.setSoTimeout(5000);
        var reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
        @Nullable String bounds = null;
        String prefix = "Range: bytes=";
        while (true) {
            String line = Objects.requireNonNull(reader.readLine());
            if (line.isEmpty())
                return bounds;
            if (line.regionMatches(true, 0, prefix, 0, prefix.length()))
                bounds = line.substring(prefix.length());
        }
    }

    /// Sends a validated response header and the first KiB of its body.
    private static void respond(Socket socket, String status, String header, int length) throws IOException {
        var output = socket.getOutputStream();
        String headers = "HTTP/1.1 " + status + "\r\nETag: \"version\"\r\n" + header
                + "\r\nContent-Length: " + length + "\r\n\r\n";
        output.write(headers.getBytes(StandardCharsets.US_ASCII));
        output.write(new byte[1024]);
    }

    /// Accepts either an orderly close or an abortive socket reset, but never a timeout.
    private static void assertDisconnected(Socket socket) throws IOException {
        socket.setSoTimeout(2000);
        try {
            assertEquals(-1, socket.getInputStream().read());
        } catch (SocketException expected) {
        }
    }
}
