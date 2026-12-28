// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util;

import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.download.DefaultCacheRepository;
import org.jackhuang.hmcl.game.Library;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.UrlResponseInfo;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.http.HttpHeaders;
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

import static org.junit.jupiter.api.Assertions.*;

/// Verifies publication and reuse of cached download results.
@NotNullByDefault
final class CacheRepositoryTest {
    /// A verified local candidate remains available if it cannot be linked
    /// to the cache because it resides on a different file system.
    @Test
    void preservesCandidateOnAnotherFileSystem(@TempDir Path directory) throws Exception {
        var repository = new CacheRepository();
        repository.changeDirectory(directory);
        try (var fileSystem = Jimfs.newFileSystem(Configuration.unix())) {
            Path source = Files.writeString(fileSystem.getPath("/asset"), "contents");
            String hash = DigestUtils.digestToString(CacheRepository.SHA1, source);
            Path cached = repository.checkExistentFile(source, CacheRepository.SHA1, hash).orElseThrow();
            assertEquals("contents", Files.readString(cached));
            assertEquals("contents", Files.readString(source));
        }
    }

    /// Returns the verified path even when the selected directory changes
    /// between checksum verification and returning the lookup result.
    @Test
    void retainsVerifiedPathWhenDirectoryChanges(@TempDir Path directory) throws IOException {
        Path other = directory.resolve("other");
        var repository = new CacheRepository() {
            /// Switches directories immediately after checking the original file.
            @Override
            protected @Nullable Path findVerifiedFile(String algorithm, @Nullable String hash) {
                @Nullable Path verified = super.findVerifiedFile(algorithm, hash);
                changeDirectory(other);
                return verified;
            }
        };
        repository.changeDirectory(directory);
        Path source = Files.writeString(directory.resolve("source"), "contents");
        String hash = DigestUtils.digestToString(CacheRepository.SHA1, source);
        Path original = repository.cacheFile(source, CacheRepository.SHA1, hash);
        assertEquals(original, repository.checkExistentFile(null, CacheRepository.SHA1, hash).orElseThrow());
        assertEquals(other, repository.getCommonDirectory());
    }

    /// A library copied into an old directory must not create an entry in the new index.
    @Test
    void isolatesLibraryIndexByDirectory(@TempDir Path directory) throws IOException {
        Path other = directory.resolve("other");
        var repository = new DefaultCacheRepository(directory) {
            /// Changes directories before the library index update.
            @Override
            public Path cacheFile(Path file, String algorithm, String hash) throws IOException {
                Path cached = super.cacheFile(file, algorithm, hash);
                changeDirectory(other);
                return cached;
            }
        };
        Path source = Files.writeString(directory.resolve("source"), "contents");
        Path cached = repository.cacheLibrary(new Library("example", "library", "1"), source, false);
        assertTrue(cached.startsWith(directory.resolve("cache")));
        assertEquals("contents", Files.readString(cached));
        assertFalse(Files.exists(other.resolve("cache/index.json")));
    }

    /// A file installed under a previous directory must not replace the active
    /// directory's URL mapping when its digest and index update finish later.
    @Test
    void isolatesPendingPublicationsByDirectory(@TempDir Path directory) throws IOException {
        Path other = directory.resolve("other");
        var repository = new CacheRepository() {
            /// Switches to another initialized cache between the copy and the index update.
            @Override
            public Path cacheFile(Path file, String algorithm, String hash) throws IOException {
                Path cached = super.cacheFile(file, algorithm, hash);
                changeDirectory(other);
                return cached;
            }
        };
        var headers = HttpHeaders.of(Map.of("etag", List.of("\"revision\"")), (name, value) -> true);
        var info = new UrlResponseInfo(200, WebURL.parse("https://example.org/file"), headers);
        repository.changeDirectory(other);
        Path active = Objects.requireNonNull(repository.cacheText(info, "active"));
        repository.changeDirectory(directory);
        Path input = Files.writeString(directory.resolve("download"), "other");
        Path cached = Objects.requireNonNull(repository.cacheRemoteFile(info, input));
        assertEquals("other", Files.readString(cached));
        assertEquals(active, repository.getCachedRemoteFile(info.url(), false));
        assertEquals("active", Files.readString(active));
    }

    /// Updating one URL must not remove the file shared by another fresh entry.
    @Test
    void preservesContentSharedByOtherUrls(@TempDir Path directory) throws IOException {
        var repository = new CacheRepository();
        repository.changeDirectory(directory);
        var headers = HttpHeaders.of(Map.of("cache-control", List.of("max-age=3600")), (name, value) -> true);
        var first = new UrlResponseInfo(200, WebURL.parse("https://example.org/first"), headers);
        var second = new UrlResponseInfo(200, WebURL.parse("https://example.org/second"), headers);
        Path shared = Objects.requireNonNull(repository.cacheText(first, "original"));
        assertEquals(shared, repository.cacheText(second, "original"));
        repository.cacheText(first, "replacement");

        var reloaded = new CacheRepository();
        reloaded.changeDirectory(directory);
        assertEquals("replacement", Files.readString(reloaded.getCachedRemoteFile(first.url(), true)));
        assertEquals("original", Files.readString(reloaded.getCachedRemoteFile(second.url(), true)));
        reloaded.cacheText(second, "other");
        assertFalse(Files.exists(shared));
    }

    /// Replacing an index within one timestamp tick must not hide another
    /// repository's reference to a shared file.
    @Test
    void mergesReplacedIndexWithSameTimestamp(@TempDir Path directory) throws IOException {
        var first = new CacheRepository();
        first.changeDirectory(directory);
        var headers = HttpHeaders.of(Map.of("cache-control", List.of("max-age=3600")), (name, value) -> true);
        var a = new UrlResponseInfo(200, WebURL.parse("https://example.org/a"), headers);
        var b = new UrlResponseInfo(200, WebURL.parse("https://example.org/b"), headers);
        Path shared = Objects.requireNonNull(first.cacheText(a, "original"));
        first.cacheText(b, "previous");
        Path index = directory.resolve("cache/etag.json");
        var timestamp = Files.getLastModifiedTime(index);

        var second = new CacheRepository();
        second.changeDirectory(directory);
        assertEquals(shared, second.cacheText(b, "original"));
        Files.setLastModifiedTime(index, timestamp);
        first.cacheText(a, "replacement");

        second.changeDirectory(directory);
        assertEquals(shared, second.getCachedRemoteFile(b.url(), true));
        assertEquals("replacement", Files.readString(second.getCachedRemoteFile(a.url(), true)));
    }

    /// Abandoned writes must not keep later replacements from reclaiming the old file.
    @Test
    void releasesFailedPublication(@TempDir Path directory) throws IOException {
        var repository = new CacheRepository();
        repository.changeDirectory(directory);
        var headers = HttpHeaders.of(Map.of("etag", List.of("\"revision\"")), (name, value) -> true);
        var info = new UrlResponseInfo(200, WebURL.parse("https://example.org/file"), headers);
        Path original = Objects.requireNonNull(repository.cacheText(info, "original"));
        assertThrows(IOException.class, () -> repository.cacheRemoteFile(info, directory.resolve("missing")));
        assertEquals(original, repository.getCachedRemoteFile(info.url(), false));
        repository.cacheText(info, "replacement");
        assertFalse(Files.exists(original));
    }

    /// Incomplete persisted metadata must not disrupt cleanup for valid entries.
    @Test
    void skipsIncompleteIndexEntry(@TempDir Path directory) throws IOException {
        Path index = Files.createDirectories(directory.resolve("cache")).resolve("etag.json");
        Files.writeString(index, """
                {"eTag":[{"url":"https://example.org/other","eTag":"old"}]}
                """);
        var repository = new CacheRepository();
        repository.changeDirectory(directory);
        var headers = HttpHeaders.of(Map.of("etag", List.of("\"revision\"")), (name, value) -> true);
        var info = new UrlResponseInfo(200, WebURL.parse("https://example.org/file"), headers);
        Path cached = Objects.requireNonNull(repository.cacheText(info, "original"));
        repository.cacheText(info, "new");
        assertFalse(Files.exists(cached));
        assertEquals("new", Files.readString(repository.getCachedRemoteFile(info.url(), false)));
    }

    /// A concurrent writer can have installed shared bytes before adding their
    /// URL to the index. Updating an older entry must not unlink those bytes.
    @Test
    void preservesContentAwaitingIndexUpdate(@TempDir Path directory) throws Exception {
        var written = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        Path download = Files.writeString(directory.resolve("download"), "original");
        var repository = new CacheRepository() {
            /// Pauses after publication but before the remote entry becomes visible.
            @Override
            public Path cacheFile(Path file, String algorithm, String hash) throws IOException {
                Path result = super.cacheFile(file, algorithm, hash);
                written.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS))
                        throw new IOException("Timed out waiting for cache refresh");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
                return result;
            }
        };
        repository.changeDirectory(directory);
        var headers = HttpHeaders.of(Map.of("cache-control", List.of("max-age=3600")), (name, value) -> true);
        var first = new UrlResponseInfo(200, WebURL.parse("https://example.org/first"), headers);
        var second = new UrlResponseInfo(200, WebURL.parse("https://example.org/second"), headers);
        Path shared = Objects.requireNonNull(repository.cacheText(first, "original"));
        var result = Schedulers.io().submit(() -> repository.cacheRemoteFile(second, download));
        try {
            assertTrue(written.await(5, TimeUnit.SECONDS));
            repository.cacheText(first, "replacement");
        } finally {
            release.countDown();
        }
        assertEquals(shared, result.get(5, TimeUnit.SECONDS));
        assertEquals("original", Files.readString(repository.getCachedRemoteFile(second.url(), true)));
    }

    /// A failed writer leaves the old destination intact and removes the staged copy.
    @Test
    void discardsCancelledReplacement(@TempDir Path directory) throws IOException {
        Path destination = Files.writeString(directory.resolve("file"), "previous");
        assertThrows(CancellationException.class, () -> FileUtils.replaceFile(destination, temp -> {
            assertEquals(destination.getParent(), temp.getParent());
            Files.writeString(temp, "partial");
            throw new CancellationException();
        }));
        assertEquals("previous", Files.readString(destination));
        try (var children = Files.list(directory)) {
            assertEquals(List.of(destination), children.toList());
        }
    }

    /// Multiple writers can install the same content without truncating the
    /// visible file or sharing a staging path.
    @Test
    void publishesConcurrentCopies(@TempDir Path directory) throws Exception {
        var repository = new CacheRepository();
        repository.changeDirectory(directory);
        Path source = Files.writeString(directory.resolve("source"), "contents".repeat(8192));
        String hash = DigestUtils.digestToString(CacheRepository.SHA1, source);
        Path cached = repository.cacheFile(source, CacheRepository.SHA1, hash);
        var start = new CountDownLatch(1);
        var writes = new ArrayList<Future<Path>>();
        for (int i = 0; i < 8; i++) {
            writes.add(Schedulers.io().submit(() -> {
                assertTrue(start.await(5, TimeUnit.SECONDS));
                Path result = repository.cacheFile(source, CacheRepository.SHA1, hash);
                assertEquals(-1L, Files.mismatch(source, result));
                return result;
            }));
        }
        start.countDown();
        for (var write : writes)
            assertEquals(cached, write.get(10, TimeUnit.SECONDS));
        try (var files = Files.list(Objects.requireNonNull(cached.getParent()))) {
            assertEquals(List.of(cached), files.toList());
        }
    }
}
