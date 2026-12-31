// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download;

import org.glavo.url.WebURL;
import org.jackhuang.hmcl.game.Artifact;
import org.jackhuang.hmcl.game.Library;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.io.UrlResponseInfo;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.http.HttpHeaders;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.*;

/// Verifies file, library and HTTP cache behavior through the repository API.
@NotNullByDefault
final class CacheRepositoryTest {
    /// Creates a reusable response for a test URL.
    private static UrlResponseInfo response(String name) {
        return response(name, "Mon, 01 Jan 2024 12:00:00 GMT");
    }

    /// Creates a fresh response with a comparable server modification time.
    private static UrlResponseInfo response(String name, String modified) {
        var headers = HttpHeaders.of(Map.of("cache-control", List.of("max-age=3600"),
                "last-modified", List.of(modified)), (key, value) -> true);
        return new UrlResponseInfo(200, WebURL.parse("https://example.org/" + name), headers);
    }

    /// Reads the body of a fresh cache entry.
    private static String cachedText(CacheRepository cache, WebURL url) throws IOException {
        return Files.readString(Objects.requireNonNull(cache.getCachedResponse(url)).file());
    }

    /// Cached files are independent copies and can be repaired from the original.
    @Test
    void repairsDamagedCopy(@TempDir Path directory) throws IOException {
        var cache = new CacheRepository(directory);
        Path source = Files.writeString(directory.resolve("source"), "original");
        String hash = DigestUtils.digestToString(CacheRepository.SHA1, source);
        Path cached = cache.cacheFile(source, CacheRepository.SHA1, hash);

        Files.writeString(cached, "damaged");
        assertEquals("original", Files.readString(source));
        assertNull(cache.findCachedFile(CacheRepository.SHA1, hash));
        cache.cacheFile(source, CacheRepository.SHA1, hash);
        assertEquals("original", Files.readString(cached));
    }

    /// Both indexes survive reopening and can be cleared without deleting the source.
    @Test
    void reopensAndClearsCache(@TempDir Path directory) throws IOException {
        var cache = new CacheRepository(directory);
        var info = response("file");
        cache.cacheText(info, "body");
        Path source = Files.writeString(directory.resolve("library"), "contents");
        String hash = DigestUtils.digestToString(CacheRepository.SHA1, source).toUpperCase(Locale.ROOT);
        var library = new Library(new Artifact("example", "library", "1"), null, null, List.of(hash),
                null, null, null, null, null);
        cache.tryCacheLibrary(library, source);

        var reopened = new CacheRepository(directory);
        assertEquals("body", cachedText(reopened, info.url()));
        Path cached = reopened.getLibrary(library).orElseThrow();
        assertEquals(-1L, Files.mismatch(source, cached));

        reopened.clear(directory);
        assertNull(reopened.getCachedResponse(info.url()));
        assertTrue(reopened.getLibrary(library).isEmpty());
        assertFalse(Files.exists(cached));
        assertTrue(Files.exists(source));
    }

    /// A late response without a request snapshot cannot replace a newer version.
    @Test
    void preservesNewerResponse(@TempDir Path directory) throws IOException {
        var cache = new CacheRepository(directory);
        var older = response("file");
        cache.cacheText(response("file", "Tue, 02 Jan 2024 12:00:00 GMT"), "new");
        cache.cacheText(older, "old");
        assertEquals("new", cachedText(cache, older.url()));
    }

    /// Another repository's update invalidates the old request without losing a shared body.
    @Test
    void refreshesSharedResponse(@TempDir Path directory) throws IOException {
        var writer = new CacheRepository(directory);
        var first = response("first");
        var second = response("second");
        writer.cacheText(first, "old");
        writer.cacheText(second, "old");
        var reader = new CacheRepository(directory);
        var pending = new UrlResponseInfo(304, first.url(), first.headers(), reader.snapshot(first.url()));

        writer.cacheText(first, "new");
        assertEquals("new", cachedText(reader, first.url()));
        assertNull(reader.getRevalidatedResponse(pending));
        assertEquals("old", cachedText(reader, second.url()));
    }

    /// A missing body makes its validators unusable.
    @Test
    void dropsMissingResponse(@TempDir Path directory) throws IOException {
        var cache = new CacheRepository(directory);
        var info = response("file");
        Files.delete(Objects.requireNonNull(cache.cacheText(info, "body")));
        assertNull(cache.getCachedResponse(info.url()));
        assertTrue(cache.snapshot(info.url()).validators().isEmpty());
    }

    /// The next successful write replaces malformed JSON or truncated UTF-8.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rebuildsMalformedIndex(boolean truncated, @TempDir Path directory) throws IOException {
        Path index = Files.createDirectory(directory.resolve("cache")).resolve("etag.json");
        if (truncated)
            Files.write(index, new byte[]{(byte) 0xC3});
        else
            Files.writeString(index, "{\"eTag\":[{\"expires\":null}]}");

        var info = response("file");
        new CacheRepository(directory).cacheText(info, "body");
        assertEquals("body", cachedText(new CacheRepository(directory), info.url()));
    }
}
