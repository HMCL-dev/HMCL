// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.glavo.url.WebURL;
import org.jackhuang.hmcl.download.CacheRepository;
import org.jackhuang.hmcl.download.DownloadCandidates;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.io.ChecksumMismatchException;
import org.jackhuang.hmcl.util.io.UrlResponseInfo;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/// Exercises the transition from a sequential prefix to out-of-order file writes.
@NotNullByDefault
class FileDownloadContextTest {
    /// Supplies a prefix, then writes the suffix before filling the gap from the same buffer.
    private static void writeRanges(FileDownloadContext<?> context) throws IOException {
        byte @Unmodifiable [] bytes = "_abefcd".getBytes(StandardCharsets.US_ASCII);
        context.write(bytes, 1, 2);
        context.beginSplit();
        context.writeAt(4, bytes, 3, 2);
        context.writeAt(2, bytes, 5, 2);
    }

    /// Only the checksum of the assembled file in byte order permits installation.
    @Test
    void verifyAssembledFile(@TempDir Path directory) throws IOException {
        Path destination = directory.resolve("artifact");
        String hash = DigestUtils.digestToString("SHA-512", "abcdef".getBytes(StandardCharsets.US_ASCII));
        var task = new FileDownloadTask("https://example.org/", destination,
                new FileDownloadTask.IntegrityCheck("SHA-512", hash));
        try (var context = (FileDownloadContext<?>) task.getContext(null)) {
            assertTrue(context.hasExpectedChecksum());
            writeRanges(context);
            assertFalse(Files.exists(destination));
            context.finish();
        }
        assertEquals("abcdef", Files.readString(destination));
    }

    /// A matching prefix digest cannot publish the full file or replace an existing destination.
    @Test
    void rejectPrefixDigest(@TempDir Path directory) throws IOException {
        Path destination = Files.writeString(directory.resolve("artifact"), "previous");
        String hash = DigestUtils.digestToString("SHA-512", "ab".getBytes(StandardCharsets.US_ASCII));
        var task = new FileDownloadTask("https://example.org/", destination,
                new FileDownloadTask.IntegrityCheck("SHA-512", hash));
        Path temp;
        try (var context = (FileDownloadContext<?>) task.getContext(null)) {
            temp = context.temp;
            byte @Unmodifiable [] bytes = "abcd".getBytes(StandardCharsets.US_ASCII);
            context.write(bytes, 0, 2);
            context.writeAt(2, bytes, 2, 2);
            assertThrows(ChecksumMismatchException.class, context::finish);
        }
        assertFalse(Files.exists(temp));
        assertEquals("previous", Files.readString(destination));
    }

    /// The cancellation check passed to finish must run between integrity handlers
    /// even when the context is used outside a task execution.
    @Test
    void cancelsBetweenIntegrityChecks(@TempDir Path directory) throws IOException {
        Path destination = Files.writeString(directory.resolve("artifact"), "previous");
        var task = new FileDownloadTask("https://example.org/", destination);
        var cancelled = new AtomicBoolean();
        task.addIntegrityCheckHandler((source, target) -> cancelled.set(true));
        task.addIntegrityCheckHandler((source, target) -> fail("Ran another check after cancellation"));
        try (var context = task.getContext(null)) {
            assertThrows(CancellationException.class, () -> context.finish(() -> {
                if (cancelled.get())
                    throw new CancellationException();
            }));
        }
        assertEquals("previous", Files.readString(destination));
    }

    /// Cache publication retains the verified copy when the temporary file is deleted.
    @Test
    void cacheAssembledFile(@TempDir Path directory) throws IOException {
        var repository = new CacheRepository(directory);
        String hash = DigestUtils.digestToString(CacheRepository.SHA1, "abcdef".getBytes(StandardCharsets.US_ASCII));
        var task = new CacheFileTask(DownloadCandidates.of("https://example.org/"), hash);
        task.setCacheRepository(repository);
        Path temp;
        Path cached;
        try (var context = (FileDownloadContext<?>) task.getContext(null)) {
            temp = context.temp;
            assertTrue(context.hasExpectedChecksum());
            writeRanges(context);
            cached = assertInstanceOf(Path.class, context.finish());
        }
        assertFalse(Files.exists(temp));
        assertEquals("abcdef", Files.readString(cached));
    }

    /// A different writer can replace the destination before the HTTP cache
    /// copies the response. The entry must still contain this download's bytes.
    @Test
    void cachesVerifiedResponseWhenDestinationChanges(@TempDir Path directory) throws IOException {
        Path destination = directory.resolve("artifact");
        var repository = new CacheRepository() {
            /// Simulates the other writer committing just before the cache copy.
            @Override
            public @Nullable Path cacheRemoteFile(UrlResponseInfo info, Path file, Runnable checkCancellation) throws IOException {
                Files.writeString(destination, "other response");
                return super.cacheRemoteFile(info, file, checkCancellation);
            }
        };
        repository.changeDirectory(directory);
        var url = WebURL.parse("https://example.org/file");
        var headers = HttpHeaders.of(Map.of("etag", List.of("\"revision\""), "cache-control", List.of("max-age=3600")), (name, value) -> true);
        var task = new FileDownloadTask(url.href(), destination);
        task.setCacheRepository(repository);
        try (var context = (FileDownloadContext<?>) task.getContext(new UrlResponseInfo(200, url, headers, repository.snapshot(url)))) {
            writeRanges(context);
            context.finish();
        }
        assertEquals("abcdef", Files.readString(destination));
        assertEquals("abcdef", Files.readString(Objects.requireNonNull(repository.getCachedResponse(url)).file()));
    }

    /// Concurrent downloads of the same object can all return the same complete
    /// cache entry. A later writer must not truncate or unlink an earlier result.
    @Test
    void publishesSharedCacheFileConcurrently(@TempDir Path directory) throws Exception {
        int writers = 12;
        var ready = new CountDownLatch(writers);
        var repository = new CacheRepository() {
            /// Releases the writers together after each has verified its staged content.
            @Override
            public Path cacheFile(Path file, String algorithm, String hash) throws IOException {
                ready.countDown();
                try {
                    if (!ready.await(10, TimeUnit.SECONDS))
                        throw new IOException("Timed out waiting for cache writers");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
                return super.cacheFile(file, algorithm, hash);
            }
        };
        repository.changeDirectory(directory);
        byte @Unmodifiable [] bytes = "shared file".repeat(32768).getBytes(StandardCharsets.US_ASCII);
        String expected = DigestUtils.digestToString(CacheRepository.SHA1, bytes);
        var results = new ArrayList<Future<Path>>();
        for (int i = 0; i < writers; i++) {
            results.add(Schedulers.io().submit(() -> {
                var task = new CacheFileTask(DownloadCandidates.of("https://example.org/file"), expected);
                task.setCacheRepository(repository);
                try (var context = (FileDownloadContext<?>) task.getContext(null)) {
                    context.beginSplit();
                    context.writeAt(0, bytes, 0, bytes.length);
                    Path published = assertInstanceOf(Path.class, context.finish());
                    assertArrayEquals(bytes, Files.readAllBytes(published));
                    return published;
                }
            }));
        }
        Path cached = results.get(0).get(15, TimeUnit.SECONDS);
        for (var result : results)
            assertEquals(cached, result.get(15, TimeUnit.SECONDS));
        assertArrayEquals(bytes, Files.readAllBytes(cached));
    }

    /// Cancelling the digest required by HTTP caching must leave both the
    /// destination and the index untouched, even without an expected checksum.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cancelsDuringRemoteCacheDigest(boolean cacheOnly, @TempDir Path directory) throws IOException {
        var repository = new CacheRepository(directory) {
            /// Limits cancellation to the cache operation, after the task's own checks.
            boolean caching;

            /// Runs the real cache path with the cancellation check supplied by the download.
            @Override
            public @Nullable Path cacheRemoteFile(UrlResponseInfo info, Path file, Runnable checkCancellation) throws IOException {
                caching = true;
                try {
                    return super.cacheRemoteFile(info, file, checkCancellation);
                } finally {
                    caching = false;
                }
            }
        };
        var url = WebURL.parse("https://example.org/file");
        var headers = HttpHeaders.of(Map.of("etag", List.of("\"version\"")), (name, value) -> true);
        Path destination = Files.writeString(directory.resolve("destination"), "previous");
        var task = cacheOnly ? new CacheFileTask(url) : new FileDownloadTask(url.href(), destination);
        task.setCacheRepository(repository);
        Path temp;
        try (var context = (FileDownloadContext<?>) task.getContext(new UrlResponseInfo(200, url, headers, repository.snapshot(url)))) {
            temp = context.temp;
            writeRanges(context);
            assertThrows(CancellationException.class, () -> context.finish(() -> {
                if (repository.caching)
                    throw new CancellationException();
            }));
        }
        assertFalse(Files.exists(temp));
        assertEquals("previous", Files.readString(destination));
        assertNull(repository.snapshot(url).hash());
        assertTrue(repository.snapshot(url).validators().isEmpty());
    }

    /// A hash from the response cannot authorize splitting without an independent validator.
    @Test
    void responseHashIsNotAnExpectedChecksum(@TempDir Path directory) throws IOException {
        var url = WebURL.parse("https://example.org/");
        var headers = HttpHeaders.of(Map.of("x-bmclapi-hash", List.of("0".repeat(40))), (name, value) -> true);
        var task = new FileDownloadTask(url.href(), directory.resolve("artifact"));
        try (var context = (FileDownloadContext<?>) task.getContext(new UrlResponseInfo(200, url, headers))) {
            assertFalse(context.hasExpectedChecksum());
        }
    }
}
