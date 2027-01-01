// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download;

import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.function.ExceptionalSupplier;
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
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;

import static org.junit.jupiter.api.Assertions.*;

/// Verifies publication and reuse of cached download results.
@NotNullByDefault
final class DownloadCacheTest {
    /// Creates a fresh response with a validator for a test URL.
    private static UrlResponseInfo response(String name) {
        var headers = HttpHeaders.of(Map.of("cache-control", List.of("max-age=3600"),
                "etag", List.of("\"revision\"")), (key, value) -> true);
        return new UrlResponseInfo(200, WebURL.parse("https://example.org/" + name), headers);
    }

    /// Returns the verified file for a fresh response.
    private static Path cachedFile(CacheRepository repository, WebURL url) {
        return Objects.requireNonNull(repository.getCachedResponse(url)).file();
    }

    /// Caching a file from a different file system must preserve the original.
    @Test
    void preservesCandidateOnAnotherFileSystem(@TempDir Path directory) throws Exception {
        var repository = new CacheRepository(directory);
        try (var fileSystem = Jimfs.newFileSystem(Configuration.unix())) {
            Path source = Files.writeString(fileSystem.getPath("/asset"), "contents");
            String hash = DigestUtils.digestToString(CacheRepository.SHA1, source);
            Path cached = repository.cacheFile(source, CacheRepository.SHA1, hash);
            assertEquals(cached, repository.findCachedFile(CacheRepository.SHA1, hash));
            assertEquals("contents", Files.readString(cached));
            assertEquals("contents", Files.readString(source));
        }
    }

    /// Changing the launcher's common directory mid-read cannot redirect the
    /// returned path to a file that was never checked.
    @Test
    void retainsVerifiedPathWhenDirectoryChanges(@TempDir Path directory) throws IOException {
        var repository = new CacheRepository(directory);
        var info = response("file");
        Path original = Objects.requireNonNull(repository.cacheText(info, "original"));
        Path other = directory.resolve("other");
        var verified = Objects.requireNonNull(repository.getCachedResponse(info.url(), () -> repository.changeDirectory(other)));
        assertEquals(original, verified.file());
        assertTrue(repository.snapshot(info.url()).validators().isEmpty());
    }

    /// A file installed under a previous directory must not replace the active
    /// directory's URL mapping when its digest and index update finish later.
    @Test
    void isolatesPendingPublicationsByDirectory(@TempDir Path directory) throws IOException {
        Path other = directory.resolve("other");
        var info = response("file");
        Path active = Objects.requireNonNull(new CacheRepository(other).cacheText(info, "active"));
        var repository = new CacheRepository(directory) {
            /// Switches to another initialized cache between the copy and the index update.
            @Override
            <T extends @Nullable Object> T withIndexLock(Path cache, ExceptionalSupplier<T, IOException> action) throws IOException {
                changeDirectory(other);
                return super.withIndexLock(cache, action);
            }
        };
        Path input = Files.writeString(directory.resolve("download"), "other");
        Path cached = Objects.requireNonNull(repository.cacheRemoteFile(info, input));
        assertEquals("other", Files.readString(cached));
        assertEquals(cached, cachedFile(new CacheRepository(directory), info.url()));
        assertEquals(active, cachedFile(repository, info.url()));
        assertEquals("active", Files.readString(active));
    }

    /// Updating one URL must not remove the file shared by another fresh entry.
    @Test
    void preservesContentSharedByOtherUrls(@TempDir Path directory) throws IOException {
        var repository = new CacheRepository(directory);
        var first = response("first");
        var second = response("second");
        Path shared = Objects.requireNonNull(repository.cacheText(first, "original"));
        assertEquals(shared, repository.cacheText(second, "original"));
        repository.cacheText(first, "replacement");

        var reloaded = new CacheRepository(directory);
        assertEquals("replacement", Files.readString(cachedFile(reloaded, first.url())));
        assertEquals("original", Files.readString(cachedFile(reloaded, second.url())));
        reloaded.cacheText(second, "other");
        assertFalse(Files.exists(shared));
    }

    /// Abandoned writes must not keep later replacements from reclaiming the old file.
    @Test
    void releasesCancelledPublication(@TempDir Path directory) throws IOException {
        var repository = new CacheRepository(directory);
        var info = response("file");
        Path original = Objects.requireNonNull(repository.cacheText(info, "original"));
        assertThrows(CancellationException.class, () -> repository.cacheRemoteFile(info, original, () -> {
            throw new CancellationException();
        }));
        assertEquals(original, cachedFile(repository, info.url()));
        repository.cacheText(info, "replacement");
        assertFalse(Files.exists(original));
    }

    /// A stale cache entry needs a validator exchange before its file is used.
    /// Only the lookup after revalidation needs to read and hash the file.
    @Test
    void skipsDigestUntilRevalidation(@TempDir Path directory) throws IOException {
        var repository = new CacheRepository(directory);
        var headers = HttpHeaders.of(Map.of("etag", List.of("\"revision\"")), (name, value) -> true);
        var info = new UrlResponseInfo(200, WebURL.parse("https://example.org/file"), headers);
        Path cached = Objects.requireNonNull(repository.cacheText(info, "original"));
        assertNull(repository.getCachedResponse(info.url(), () -> fail("Read an expired entry")));
        var revalidated = new UrlResponseInfo(304, info.url(), headers, repository.snapshot(info.url()));
        Files.writeString(cached, "modified");
        assertNull(repository.getRevalidatedResponse(revalidated));
        assertTrue(repository.snapshot(info.url()).validators().isEmpty());
    }

    /// Incomplete persisted metadata must not disrupt cleanup for valid entries.
    @Test
    void skipsIncompleteIndexEntry(@TempDir Path directory) throws IOException {
        Path index = Files.createDirectories(directory.resolve("cache")).resolve("etag.json");
        Files.writeString(index, """
                {"eTag":[{"url":"https://example.org/other","eTag":"old"}]}
                """);
        var repository = new CacheRepository(directory);
        var info = response("file");
        Path cached = Objects.requireNonNull(repository.cacheText(info, "original"));
        repository.cacheText(info, "new");
        assertFalse(Files.exists(cached));
        assertEquals("new", Files.readString(cachedFile(repository, info.url())));
    }

    /// Cache directives are case-insensitive tokens. Quoted extension values
    /// cannot supply a freshness lifetime or override a separate no-store field.
    @Test
    void respectsCacheControlFields(@TempDir Path directory) throws IOException {
        var repository = new CacheRepository(directory);
        var url = WebURL.parse("https://example.org/file");
        var noStore = HttpHeaders.of(Map.of("cache-control", List.of("max-age=3600", "No-Store")), (name, value) -> true);
        var extension = HttpHeaders.of(Map.of("cache-control", List.of("hint=\"max-age=3600\"")), (name, value) -> true);
        var fresh = HttpHeaders.of(Map.of("cache-control", List.of("private, hint=\"a, no-store, b\", Max-Age=\"3600\"")), (name, value) -> true);
        assertNull(repository.cacheText(new UrlResponseInfo(200, url, noStore), "private"));
        assertNull(repository.cacheText(new UrlResponseInfo(200, url, extension), "extension"));
        assertNotNull(repository.cacheText(new UrlResponseInfo(200, url, fresh), "new"));
        assertEquals("new", Files.readString(cachedFile(repository, url)));

        var duplicateSharedUrl = WebURL.parse("https://example.org/duplicate-shared");
        var duplicateShared = HttpHeaders.of(Map.of(
                "cache-control", List.of("s-maxage=0, s-maxage=3600"),
                "etag", List.of("\"v1\"")), (name, value) -> true);
        assertNotNull(repository.cacheText(new UrlResponseInfo(200, duplicateSharedUrl, duplicateShared), "stale"));
        assertNull(repository.getCachedResponse(duplicateSharedUrl));

        var bareSharedUrl = WebURL.parse("https://example.org/bare-shared");
        var bareShared = HttpHeaders.of(Map.of(
                "cache-control", List.of("s-maxage"),
                "etag", List.of("\"v2\"")), (name, value) -> true);
        assertNotNull(repository.cacheText(new UrlResponseInfo(200, bareSharedUrl, bareShared), "stale"));
        assertNull(repository.getCachedResponse(bareSharedUrl));

        var maxAgeOverrideUrl = WebURL.parse("https://example.org/max-age-override");
        var maxAgeOverride = HttpHeaders.of(Map.of(
                "cache-control", List.of("s-maxage=0, s-maxage=3600, max-age=3600"),
                "etag", List.of("\"v3\"")), (name, value) -> true);
        assertNotNull(repository.cacheText(new UrlResponseInfo(200, maxAgeOverrideUrl, maxAgeOverride), "fresh"));
        assertEquals("fresh", Files.readString(cachedFile(repository, maxAgeOverrideUrl)));
    }

    /// If another writer reclaims shared bytes before a pending update acquires
    /// the index lock, the pending update must still publish a usable response.
    @Test
    void preservesContentAwaitingIndexUpdate(@TempDir Path directory) throws IOException {
        Path download = Files.writeString(directory.resolve("download"), "original");
        var repository = new CacheRepository(directory);
        var first = response("first");
        var second = response("second");
        Path shared = Objects.requireNonNull(repository.cacheText(first, "original"));
        var pending = new CacheRepository(directory) {
            /// Replaces the only indexed reference just before publishing the second one.
            @Override
            <T extends @Nullable Object> T withIndexLock(Path cache, ExceptionalSupplier<T, IOException> action) throws IOException {
                repository.cacheText(first, "replacement");
                return super.withIndexLock(cache, action);
            }
        };
        assertEquals(shared, pending.cacheRemoteFile(second, download));
        var reloaded = new CacheRepository(directory);
        assertEquals("replacement", Files.readString(cachedFile(reloaded, first.url())));
        assertEquals("original", Files.readString(cachedFile(reloaded, second.url())));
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
