// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util;

import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.UrlResponseInfo;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.http.HttpHeaders;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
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

    /// Changing the launcher's common directory mid-read cannot redirect the
    /// returned path to a file that was never checked.
    @Test
    void retainsVerifiedPathWhenDirectoryChanges(@TempDir Path directory) throws IOException {
        var repository = new CacheRepository();
        repository.changeDirectory(directory);
        var headers = HttpHeaders.of(Map.of("etag", List.of("\"revision\"")), (name, value) -> true);
        var info = new UrlResponseInfo(200, WebURL.parse("https://example.org/file"), headers);
        Path original = Objects.requireNonNull(repository.cacheText(info, "original"));
        Path other = directory.resolve("other");
        Path verified = repository.getCachedRemoteFile(info.url(), false, () -> repository.changeDirectory(other));
        assertEquals(original, verified);
        assertTrue(repository.injectConnection(info.url()).isEmpty());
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

    /// Abandoned writes must not keep later replacements from reclaiming the old file.
    @Test
    void releasesCancelledPublication(@TempDir Path directory) throws IOException {
        var repository = new CacheRepository();
        repository.changeDirectory(directory);
        var headers = HttpHeaders.of(Map.of("etag", List.of("\"revision\"")), (name, value) -> true);
        var info = new UrlResponseInfo(200, WebURL.parse("https://example.org/file"), headers);
        Path original = Objects.requireNonNull(repository.cacheText(info, "original"));
        assertThrows(CancellationException.class, () -> repository.cacheRemoteFile(info, original, () -> {
            throw new CancellationException();
        }));
        assertEquals(original, repository.getCachedRemoteFile(info.url(), false));
        repository.cacheText(info, "replacement");
        assertFalse(Files.exists(original));
    }

    /// A stale cache entry needs a validator exchange before its file is used.
    /// Only the lookup after revalidation needs to read and hash the file.
    @Test
    void skipsDigestUntilRevalidation(@TempDir Path directory) throws IOException {
        var repository = new CacheRepository();
        repository.changeDirectory(directory);
        var headers = HttpHeaders.of(Map.of("etag", List.of("\"revision\"")), (name, value) -> true);
        var info = new UrlResponseInfo(200, WebURL.parse("https://example.org/file"), headers);
        Path cached = Objects.requireNonNull(repository.cacheText(info, "original"));
        assertThrows(CacheRepository.CacheExpiredException.class, () ->
                repository.getCachedRemoteFile(info.url(), true, () -> fail("Read an expired entry")));
        Files.writeString(cached, "modified");
        assertThrows(IOException.class, () -> repository.getCachedRemoteFile(info.url(), false));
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

    /// Cache directives are case-insensitive tokens. Quoted extension values
    /// cannot supply a freshness lifetime or override a separate no-store field.
    @Test
    void respectsCacheControlFields(@TempDir Path directory) throws IOException {
        var repository = new CacheRepository();
        repository.changeDirectory(directory);
        var url = WebURL.parse("https://example.org/file");
        var noStore = HttpHeaders.of(Map.of("cache-control", List.of("max-age=3600", "No-Store")), (name, value) -> true);
        var extension = HttpHeaders.of(Map.of("cache-control", List.of("hint=\"max-age=3600\"")), (name, value) -> true);
        var fresh = HttpHeaders.of(Map.of("cache-control", List.of("private, hint=\"a, no-store, b\", Max-Age=\"3600\"")), (name, value) -> true);
        assertNull(repository.cacheText(new UrlResponseInfo(200, url, noStore), "private"));
        assertNull(repository.cacheText(new UrlResponseInfo(200, url, extension), "extension"));
        assertNotNull(repository.cacheText(new UrlResponseInfo(200, url, fresh), "new"));
        assertEquals("new", Files.readString(repository.getCachedRemoteFile(url, true)));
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
            Files.writeString(temp, "partial");
            throw new CancellationException();
        }));
        assertEquals("previous", Files.readString(destination));
        try (var children = Files.list(directory)) {
            assertEquals(List.of(destination), children.toList());
        }
    }
}
