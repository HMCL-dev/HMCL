// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.download.CacheRepository;
import org.jackhuang.hmcl.download.DownloadCandidate;
import org.jackhuang.hmcl.download.DownloadCandidates;
import org.jackhuang.hmcl.download.DownloadSplitPolicy;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.io.ChecksumMismatchException;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Random;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/// Exercises parallel transfers with a local server that can delay the primary response
/// until the range worker has written some data. One test changes the global download limit.
@NotNullByDefault
@Isolated
class FetchTaskSplitTest {
    /// A non-repeating payload with an odd size exposes overlapping and off-by-one writes.
    private static final byte @Unmodifiable [] BODY = createBody();

    /// Digest supplied independently of any HTTP validator.
    private static final String SHA1 = DigestUtils.digestToString(CacheRepository.SHA1, BODY);

    /// Returns reproducible bytes for both the server and the assertions.
    private static byte @Unmodifiable [] createBody() {
        byte[] bytes = new byte[128 * 1024 + 1];
        new Random(1234).nextBytes(bytes);
        return bytes;
    }

    /// The primary response has an incorrect last byte, so the worker must supply the tail.
    @Test
    void verifiesAssembledFile(@TempDir Path directory) throws Exception {
        try (var source = new Source(directory, Reply.VALID)) {
            Path file = directory.resolve("artifact");
            source.run(source.download(file, 0));
            assertArrayEquals(BODY, Files.readAllBytes(file));
            assertEquals(1, source.requests.get());
            assertEquals(1, source.ranges.get());
        }
    }

    /// Both first-round intervals can be divided again when aggregate throughput improves.
    @Test
    void expandsFromTwoToFourConnections(@TempDir Path directory) throws Exception {
        try (var source = new Source(directory, Reply.EXPAND)) {
            Path file = directory.resolve("artifact");
            source.run(source.download(file, 0));
            assertArrayEquals(BODY, Files.readAllBytes(file));
            assertEquals(1, source.requests.get());
            assertEquals(3, source.ranges.get());
        }
    }

    /// The primary passes the first split point before the range headers arrive.
    /// Once it slows again, a second request can take over the remaining tail.
    @Test
    void retriesAnOvertakenSplit(@TempDir Path directory) throws Exception {
        try (var source = new Source(directory, Reply.OVERTAKEN)) {
            Path file = directory.resolve("artifact");
            source.run(source.download(file, 0));
            assertArrayEquals(BODY, Files.readAllBytes(file));
            assertEquals(1, source.requests.get());
            assertEquals(2, source.ranges.get());
        }
    }

    /// A rejected split leaves all sequential bytes available for a validated resume,
    /// including the bytes read after the split request was sent.
    @Test
    void resumesAfterRejectedSplit(@TempDir Path directory) throws Exception {
        try (var source = new Source(directory, Reply.REJECT_AND_RESUME)) {
            Path file = directory.resolve("artifact");
            source.run(source.download(file, 1));
            assertArrayEquals(BODY, Files.readAllBytes(file));
            assertEquals(1, source.requests.get());
            assertEquals(2, source.ranges.get());
        }
    }

    /// An expected SHA-1 allows a verified cache download without an entity tag.
    @Test
    void cachesAssembledFileWithoutETag(@TempDir Path directory) throws Exception {
        try (var source = new Source(directory, Reply.NO_TAG)) {
            Path cached = Objects.requireNonNull(source.run(new CacheFileTask(source.candidates(0), SHA1)));
            assertArrayEquals(BODY, Files.readAllBytes(cached));
            assertEquals(1, source.requests.get());
            assertEquals(1, source.ranges.get());
        }
    }

    /// The original stream must remain usable when the proposed range cannot be trusted.
    @ParameterizedTest
    @EnumSource(value = Reply.class, names = {"IGNORED", "WRONG_RANGE", "CHANGED_TAG",
            "CONFLICTING_TAGS", "CONFLICTING_RANGES", "CONFLICTING_ENCODINGS"})
    void rejectsInvalidRange(Reply reply, @TempDir Path directory) throws Exception {
        try (var source = new Source(directory, reply)) {
            Path file = directory.resolve("artifact");
            source.run(new FileDownloadTask(source.candidates(0), file));
            assertEquals(1, source.requests.get());
            assertArrayEquals(BODY, Files.readAllBytes(file));
            assertEquals(1, source.ranges.get());
        }
    }

    /// Corrupt data in a valid range must fail whole-file verification before publication.
    @Test
    void rejectsCorruptTail(@TempDir Path directory) throws Exception {
        try (var source = new Source(directory, Reply.CORRUPT)) {
            Path file = Files.writeString(directory.resolve("artifact"), "previous");
            DownloadException failure = assertThrows(DownloadException.class, () -> source.run(source.download(file, 0)));
            assertInstanceOf(ChecksumMismatchException.class, failure.getCause());
            assertEquals("previous", Files.readString(file));
            assertEquals(1, source.ranges.get());
        }
    }

    /// A split transfer cannot be resumed at the sum of bytes from disjoint ranges.
    /// A retry after truncation or failed validation must fetch a new complete response.
    @ParameterizedTest
    @EnumSource(value = Reply.class, names = {"TRUNCATED", "CORRUPT"})
    void retriesSequentially(Reply reply, @TempDir Path directory) throws Exception {
        try (var source = new Source(directory, reply)) {
            Path file = directory.resolve("artifact");
            source.run(source.download(file, 1));
            assertArrayEquals(BODY, Files.readAllBytes(file));
            assertEquals(2, source.requests.get());
            assertEquals(1, source.ranges.get());
        }
    }

    /// Cancelling while the worker writes the tail prevents retries and publication.
    @Test
    void cancelsBothTransfers(@TempDir Path directory) throws Exception {
        try (var source = new Source(directory, Reply.VALID)) {
            Path file = Files.writeString(directory.resolve("artifact"), "previous");
            var download = source.download(file, 2);
            download.addTaskListener(new TaskListener() {
                /// At this point the primary response still holds all but the first 2 KiB.
                @Override
                public void onTaskProgress(Task<?> task, double fraction) {
                    if (fraction >= 0.125)
                        download.cancel();
                }
            });
            assertThrows(CancellationException.class, () -> source.run(download));
            assertEquals(1, source.requests.get());
            assertEquals(1, source.ranges.get());
            assertEquals("previous", Files.readString(file));
        }
    }

    /// Cancellation after assembling all ranges must prevent installation and retries.
    @Test
    void cancelsBeforeFinalChecksum(@TempDir Path directory) throws Exception {
        try (var source = new Source(directory, Reply.VALID)) {
            Path file = Files.writeString(directory.resolve("artifact"), "previous");
            var download = source.download(file, 2);
            download.addIntegrityCheckHandler((temp, destination) -> download.cancel());
            assertThrows(CancellationException.class, () -> source.run(download));
            assertEquals(1, source.requests.get());
            assertEquals(1, source.ranges.get());
            assertEquals("previous", Files.readString(file));
        }
    }

    /// A temporary redirect to a non-splittable host that fails must not disable
    /// splitting on the next retry against the original splittable URL.
    @Test
    void resetsRedirectSplitPolicyOnRetry(@TempDir Path directory) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(4);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var repository = new CacheRepository();
        repository.changeDirectory(directory);
        var entryAttempts = new AtomicInteger();
        var ranges = new AtomicInteger();
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        server.setExecutor(executor);
        server.createContext("/fail", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(503, -1);
            }
        });
        server.createContext("/entry", exchange -> {
            try (exchange) {
                @Nullable String range = exchange.getRequestHeaders().getFirst("Range");
                if (range == null) {
                    if (entryAttempts.incrementAndGet() == 1) {
                        exchange.getResponseHeaders().set("Location", "/fail");
                        exchange.sendResponseHeaders(302, -1);
                        return;
                    }
                    exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
                    exchange.getResponseHeaders().set("ETag", "\"original\"");
                    exchange.sendResponseHeaders(200, BODY.length);
                    var output = exchange.getResponseBody();
                    output.write(BODY, 0, 1024);
                    output.flush();
                    if (!started.await(5, TimeUnit.SECONDS))
                        return;
                    Thread.sleep(1100);
                    output.write(BODY, 1024, 1024);
                    output.flush();
                    if (!release.await(5, TimeUnit.SECONDS))
                        return;
                    output.write(BODY, 2048, BODY.length - 2049);
                    output.write(BODY[BODY.length - 1] ^ 1);
                } else {
                    ranges.incrementAndGet();
                    var matcher = Pattern.compile("bytes=([0-9]+)-([0-9]+)").matcher(range);
                    if (!matcher.matches()) {
                        exchange.sendResponseHeaders(400, -1);
                        release.countDown();
                        return;
                    }
                    int start = Integer.parseInt(matcher.group(1));
                    int end = Integer.parseInt(matcher.group(2));
                    exchange.getResponseHeaders().set("ETag", "\"original\"");
                    exchange.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + end + "/" + BODY.length);
                    exchange.sendResponseHeaders(206, end - start + 1);
                    exchange.getResponseBody().write(BODY, start, end - start + 1);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        try {
            WebURL url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/entry");
            var candidate = new DownloadCandidate(url, null, 1, null, null, new DownloadSplitPolicy(2, 4096L));
            Path file = directory.resolve("artifact");
            var task = new FileDownloadTask(DownloadCandidates.of(candidate), file,
                    new FileDownloadTask.IntegrityCheck(CacheRepository.SHA1, SHA1));
            task.setCacheRepository(repository);
            task.addTaskListener(new TaskListener() {
                /// Coordinates primary slow-down and tail release with actual client progress.
                @Override
                public void onTaskProgress(Task<?> task, double fraction) {
                    if (fraction > 0)
                        started.countDown();
                    if (fraction >= 0.125)
                        release.countDown();
                }
            });
            task.run();
            assertArrayEquals(BODY, Files.readAllBytes(file));
            assertEquals(2, entryAttempts.get());
            assertEquals(1, ranges.get());
        } finally {
            server.stop(0);
            executor.shutdownNow();
        }
    }

    /// A BMCLAPI response and a global limit of one independently prevent splitting.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void remainsSequential(boolean bmclapi, @TempDir Path directory) throws Exception {
        int limit = FetchTask.getDownloadExecutorConcurrency();
        try (var source = new Source(directory, bmclapi ? Reply.BMCLAPI : Reply.SEQUENTIAL)) {
            if (!bmclapi)
                FetchTask.setDownloadExecutorConcurrency(1);
            Path file = directory.resolve("artifact");
            source.run(source.download(file, 0));
            assertArrayEquals(BODY, Files.readAllBytes(file));
            assertEquals(1, source.requests.get());
            assertEquals(0, source.ranges.get());
        } finally {
            FetchTask.setDownloadExecutorConcurrency(limit);
        }
    }

    /// Selects the response behavior for one download.
    @NotNullByDefault
    private enum Reply {
        /// Supplies a valid range and a strong entity tag.
        VALID,
        /// Keeps both first-round requests active for a second throughput sample.
        EXPAND,
        /// Delays the first range response until its start has already been written.
        OVERTAKEN,
        /// Rejects the first bounded range, then accepts an open-ended resume.
        REJECT_AND_RESUME,
        /// Omits entity tags on both responses.
        NO_TAG,
        /// Returns an unrelated full response to the range request.
        IGNORED,
        /// Advertises the wrong start offset.
        WRONG_RANGE,
        /// Reports a different representation for the same interval.
        CHANGED_TAG,
        /// Adds an incompatible entity tag after a matching one.
        CONFLICTING_TAGS,
        /// Adds an incompatible content range after a matching one.
        CONFLICTING_RANGES,
        /// Declares another encoding after the identity coding.
        CONFLICTING_ENCODINGS,
        /// Ends a valid range response before the last byte.
        TRUNCATED,
        /// Changes the last byte despite reporting a matching validator.
        CORRUPT,
        /// Includes the BMCLAPI hash on the primary response.
        BMCLAPI,
        /// Allows the primary response to finish without waiting for a range.
        SEQUENTIAL
    }

    /// Serves one file over loopback and observes the client's range requests.
    @NotNullByDefault
    private static final class Source implements AutoCloseable {
        /// Entity tag used to verify the worker's If-Range request header.
        private static final String ETAG = "\"original\"";
        /// Matches one bounded range.
        private static final Pattern RANGE = Pattern.compile("bytes=([0-9]+)-([0-9]+)");
        /// Server behavior for this test.
        private final Reply reply;
        /// Allows the server to delay one response while processing a second one.
        private final ExecutorService executor = Executors.newFixedThreadPool(4);
        /// Local server owned by this fixture.
        private final HttpServer server;
        /// Isolated repository for this download.
        private final CacheRepository repository = new CacheRepository();
        /// Counts full requests, including retries.
        private final AtomicInteger requests = new AtomicInteger();
        /// Counts all requests carrying a range header.
        private final AtomicInteger ranges = new AtomicInteger();
        /// Signals that the client has entered the transfer loop.
        private final CountDownLatch started = new CountDownLatch(1);
        /// Starts the second sampling interval after the first worker has written data.
        private final CountDownLatch workerStarted = new CountDownLatch(1);
        /// Allows the original connection to overtake the first pending range.
        private final CountDownLatch firstRange = new CountDownLatch(1);
        /// Signals that the first range is obsolete before it sends its headers.
        private final CountDownLatch overtaken = new CountDownLatch(1);
        /// Releases the primary response once the worker makes progress or is rejected.
        private final CountDownLatch release = new CountDownLatch(1);

        /// Starts serving a fresh URL backed by an empty cache.
        private Source(Path directory, Reply reply) throws IOException {
            this.reply = reply;
            repository.changeDirectory(directory);
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(executor);
            server.createContext("/", this::serve);
            server.start();
        }

        /// Allows splitting on the otherwise unknown loopback host.
        private DownloadCandidates candidates(int retry) {
            WebURL url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/artifact");
            var policy = new DownloadSplitPolicy(reply == Reply.EXPAND ? 4 : 2, 4096L);
            return DownloadCandidates.of(new DownloadCandidate(url, null, retry, null, null, policy));
        }

        /// Creates a download with an independently supplied checksum.
        private FileDownloadTask download(Path file, int retry) {
            return new FileDownloadTask(candidates(retry), file, new FileDownloadTask.IntegrityCheck(CacheRepository.SHA1, SHA1));
        }

        /// Synchronizes the server with actual client progress, including the first read.
        private <T extends @Nullable Object> T run(FetchTask<T> task) throws Exception {
            task.setCacheRepository(repository);
            task.addTaskListener(new TaskListener() {
                /// Releases the appropriate response only after the client has written its prerequisite bytes.
                @Override
                public void onTaskProgress(Task<?> task, double fraction) {
                    if (fraction > 0)
                        started.countDown();
                    if (fraction * BODY.length >= 4096)
                        workerStarted.countDown();
                    if (reply == Reply.OVERTAKEN) {
                        if (fraction * BODY.length >= 70 * 1024)
                            overtaken.countDown();
                        // Only a successful second split can pass 90 KiB while the primary waits.
                        if (fraction * BODY.length > 90 * 1024)
                            release.countDown();
                    } else if (fraction >= (reply == Reply.EXPAND ? 0.375 : 0.125)) {
                        // In the four-connection test, 3/8 requires bytes from both new workers.
                        release.countDown();
                    }
                }
            });
            return task.run();
        }

        /// Dispatches full or ranged responses, closing each exchange even after cancellation.
        private void serve(HttpExchange exchange) throws IOException {
            try (exchange) {
                exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
                if (reply != Reply.NO_TAG)
                    exchange.getResponseHeaders().set("ETag", ETAG);
                @Nullable String range = exchange.getRequestHeaders().getFirst("Range");
                if (range == null)
                    sendPrimary(exchange);
                else
                    sendRange(exchange, range);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        /// Sends the prefix slowly enough to cross the initial sampling window.
        private void sendPrimary(HttpExchange exchange) throws IOException, InterruptedException {
            if (reply == Reply.BMCLAPI)
                exchange.getResponseHeaders().set("X-BMCLAPI-Hash", SHA1);
            if (reply == Reply.REJECT_AND_RESUME)
                exchange.getResponseHeaders().set("Connection", "close");
            exchange.sendResponseHeaders(200, BODY.length);
            var output = exchange.getResponseBody();
            if (requests.incrementAndGet() > 1) {
                output.write(BODY);
                return;
            }
            output.write(BODY, 0, 1024);
            output.flush();
            if (!started.await(5, TimeUnit.SECONDS))
                return;
            Thread.sleep(1100);
            output.write(BODY, 1024, 1024);
            output.flush();
            if (reply == Reply.OVERTAKEN) {
                if (!firstRange.await(5, TimeUnit.SECONDS))
                    return;
                int pos = 70 * 1024;
                output.write(BODY, 2048, pos - 2048);
                output.flush();
                // Allow a full high-speed window followed by a slow one.
                while (pos < 90 * 1024 && !release.await(200, TimeUnit.MILLISECONDS)) {
                    output.write(BODY, pos, 1024);
                    output.flush();
                    pos += 1024;
                }
                output.write(BODY, pos, BODY.length - pos - 1);
                output.write(BODY[BODY.length - 1] ^ 1);
                return;
            }
            if (reply == Reply.BMCLAPI || reply == Reply.SEQUENTIAL)
                release.await(300, TimeUnit.MILLISECONDS);
            else if (!release.await(5, TimeUnit.SECONDS))
                return;
            if (reply == Reply.REJECT_AND_RESUME) {
                output.write(BODY, 2048, 2048);
                output.flush();
                return;
            }
            output.write(BODY, 2048, BODY.length - 2049);
            int last = BODY[BODY.length - 1];
            output.write(reply == Reply.VALID || reply == Reply.NO_TAG ? last ^ 1 : last);
        }

        /// Requires a bounded range and the correct validator before sending the requested bytes.
        private void sendRange(HttpExchange exchange, String range) throws IOException, InterruptedException {
            int request = ranges.incrementAndGet();
            var matcher = RANGE.matcher(range);
            @Nullable String ifRange = exchange.getRequestHeaders().getFirst("If-Range");
            if (reply == Reply.REJECT_AND_RESUME && request == 2
                    && range.equals("bytes=4096-") && ETAG.equals(ifRange)) {
                exchange.getResponseHeaders().set("Content-Range", "bytes 4096-" + (BODY.length - 1) + "/" + BODY.length);
                exchange.sendResponseHeaders(206, BODY.length - 4096);
                exchange.getResponseBody().write(BODY, 4096, BODY.length - 4096);
                return;
            }
            if (!matcher.matches() || !Objects.equals(reply == Reply.NO_TAG ? null : ETAG, ifRange)
                    || !"identity".equals(exchange.getRequestHeaders().getFirst("Accept-Encoding"))) {
                exchange.sendResponseHeaders(400, -1);
                release.countDown();
                return;
            }
            int start = Integer.parseInt(matcher.group(1));
            int end = Integer.parseInt(matcher.group(2));
            if (reply == Reply.REJECT_AND_RESUME) {
                exchange.sendResponseHeaders(416, -1);
                release.countDown();
                return;
            }
            if (reply == Reply.OVERTAKEN && request == 1) {
                firstRange.countDown();
                if (!overtaken.await(5, TimeUnit.SECONDS))
                    return;
            }
            if (reply == Reply.IGNORED) {
                exchange.sendResponseHeaders(200, BODY.length);
                release.countDown();
                exchange.getResponseBody().write(new byte[BODY.length]);
                return;
            }
            if (reply == Reply.CHANGED_TAG)
                exchange.getResponseHeaders().set("ETag", "\"other\"");
            if (reply == Reply.TRUNCATED)
                exchange.getResponseHeaders().set("Connection", "close");
            int declaredStart = reply == Reply.WRONG_RANGE ? start - 1 : start;
            exchange.getResponseHeaders().set("Content-Range", "bytes " + declaredStart + "-" + end + "/" + BODY.length);
            if (reply == Reply.CONFLICTING_TAGS)
                exchange.getResponseHeaders().add("ETag", "\"other\"");
            if (reply == Reply.CONFLICTING_RANGES)
                exchange.getResponseHeaders().add("Content-Range", "bytes 0-9/" + BODY.length);
            if (reply == Reply.CONFLICTING_ENCODINGS) {
                exchange.getResponseHeaders().add("Content-Encoding", "identity");
                exchange.getResponseHeaders().add("Content-Encoding", "gzip");
            }
            exchange.sendResponseHeaders(206, end - start + 1);
            if (reply == Reply.CONFLICTING_TAGS || reply == Reply.CONFLICTING_RANGES || reply == Reply.CONFLICTING_ENCODINGS) {
                try {
                    exchange.getResponseBody().write(new byte[end - start + 1]);
                    workerStarted.await(300, TimeUnit.MILLISECONDS);
                } finally {
                    release.countDown();
                }
                return;
            }
            if (reply == Reply.WRONG_RANGE || reply == Reply.CHANGED_TAG)
                release.countDown();
            var output = exchange.getResponseBody();
            if (reply == Reply.EXPAND && request == 1) {
                // The second window advances by 8 KiB, up from 2 KiB in the first window.
                output.write(BODY, start, 4096);
                output.flush();
                if (!workerStarted.await(5, TimeUnit.SECONDS))
                    return;
                Thread.sleep(1100);
                output.write(BODY, start + 4096, 4096);
                output.flush();
                start += 8192;
                if (!release.await(5, TimeUnit.SECONDS))
                    return;
            }
            output.write(BODY, start, end - start);
            if (reply == Reply.TRUNCATED)
                return;
            int last = BODY[end];
            boolean corrupt = reply == Reply.CORRUPT || reply == Reply.WRONG_RANGE || reply == Reply.CHANGED_TAG;
            output.write(corrupt ? last ^ 1 : last);
        }

        /// Stops the server and interrupts any pending response delay.
        @Override
        public void close() {
            server.stop(0);
            executor.shutdownNow();
        }
    }
}
