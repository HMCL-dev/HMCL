// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.game.Artifact;
import org.jackhuang.hmcl.game.Library;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.io.UrlResponseInfo;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Unmodifiable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.http.HttpHeaders;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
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

    /// A separate no-store field prevents storage, but the same text inside a quoted extension does not.
    @Test
    void respectsCacheControlFields(@TempDir Path directory) throws IOException {
        var cache = new CacheRepository(directory);
        var url = WebURL.parse("https://example.org/file");
        var noStore = HttpHeaders.of(Map.of("Cache-Control", List.of("max-age=3600", "No-Store")), (k, v) -> true);
        var extension = HttpHeaders.of(Map.of("Cache-Control", List.of("hint=\"max-age=3600\"")), (k, v) -> true);
        var fresh = HttpHeaders.of(Map.of("Cache-Control", List.of(
                "private, hint=\"a\\\", no-store, b\"", "Max-Age=\"3600\"")), (k, v) -> true);
        assertNull(cache.cacheText(new UrlResponseInfo(200, url, noStore), "private"));
        assertNull(cache.cacheText(new UrlResponseInfo(200, url, extension), "extension"));
        assertNotNull(cache.cacheText(new UrlResponseInfo(200, url, fresh), "new"));
        assertEquals("new", cachedText(cache, url));
    }

    /// Computes freshness deadlines using Date, Age, Expires, directives, and overflow clamping.
    @Test
    void freshnessDeadline() {
        long requestTime = Instant.parse("2026-01-01T00:00:30Z").toEpochMilli();
        var url = WebURL.parse("https://example.org/file");
        var base = new UrlResponseInfo(304, url, HttpHeaders.of(Map.of(
                "Date", List.of("Thu, 1 Jan 2026 00:00:00 GMT"),
                "Age", List.of(" 10 ")), (k, v) -> true), requestTime);
        assertEquals(requestTime + 30_000, CacheRepository.parseCachePolicy(base, "max-age=60", null).expires());
        assertEquals(requestTime + 30_000, CacheRepository.parseCachePolicy(base, "Max-Age=60", null).expires());
        assertEquals(requestTime + 30_000, CacheRepository.parseCachePolicy(base, "max-age=\"6\\0\"", null).expires());
        assertEquals(requestTime + 30_000, CacheRepository.parseCachePolicy(base, "max-age=60, max-age=\"60\"", null).expires());
        assertEquals(requestTime + 30_000, CacheRepository.parseCachePolicy(base, "ext=\"a, no-store, max-age=0\", max-age=60", null).expires());
        assertEquals(0L, CacheRepository.parseCachePolicy(base, "max-age=60, max-age=120", null).expires());
        assertEquals(0L, CacheRepository.parseCachePolicy(base, "max-age, max-age=60", null).expires());
        assertEquals(0L, CacheRepository.parseCachePolicy(base, "foo-max-age=3600, max-age=0", null).expires());
        assertTrue(CacheRepository.parseCachePolicy(base, "No-Store, max-age=3600", null).noStore());

        var aged = new UrlResponseInfo(304, url, HttpHeaders.of(Map.of(
                "Date", List.of("Thu, 1 Jan 2026 00:00:00 GMT"),
                "Age", List.of("59")), (k, v) -> true), requestTime);
        String expires = "Thu, 1 Jan 2026 00:01:00 GMT";
        long clamped = requestTime - 59_000 + CacheRepository.MAX_DELTA_SECONDS * 1000L;
        assertEquals(requestTime + 1_000, CacheRepository.parseCachePolicy(aged, "max-age=60", null).expires());
        assertEquals(requestTime + 1_000, CacheRepository.parseCachePolicy(aged, "s-maxage=3600", expires).expires());
        assertEquals(0L, CacheRepository.parseCachePolicy(aged, "no-cache", expires).expires());
        assertEquals(clamped, CacheRepository.parseCachePolicy(aged, "max-age=9223372036854775807", expires).expires());
        assertEquals(clamped, CacheRepository.parseCachePolicy(aged, "max-age=99999999999999999999999999", expires).expires());

        var overflowAge = new UrlResponseInfo(304, url, HttpHeaders.of(Map.of(
                "Date", List.of("Thu, 1 Jan 2026 00:00:00 GMT"),
                "Age", List.of("9223372036854775807")), (k, v) -> true), requestTime);
        assertEquals(0L, CacheRepository.parseCachePolicy(overflowAge, "max-age=9223372036854775807", null).expires());

        var repeatedDate = new UrlResponseInfo(304, url, HttpHeaders.of(Map.of(
                "Date", List.of("Thu, 1 Jan 2099 00:00:00 GMT", "Thu, 1 Jan 2026 00:00:00 GMT")), (k, v) -> true), requestTime);
        assertEquals(0L, CacheRepository.parseCachePolicy(repeatedDate, "max-age=3600", null).expires());

        for (String date : List.of("invalid", "1 Jan 999999999 00:00:00 GMT")) {
            var invalidDate = new UrlResponseInfo(304, url, HttpHeaders.of(Map.of(
                    "Date", List.of(date)), (k, v) -> true), requestTime);
            assertEquals(0L, CacheRepository.parseCachePolicy(invalidDate, "max-age=3600", null).expires(), date);
        }
    }

    /// A 304 retains the previous Vary restriction until the server replaces it.
    @ParameterizedTest
    @ValueSource(strings = {"Accept-Language", "Accept-Encoding, *"})
    void revalidatesVaryingResponse(String vary, @TempDir Path directory) throws IOException {
        var cache = new CacheRepository(directory);
        var url = WebURL.parse("https://example.org/variant");
        var headers = HttpHeaders.of(Map.of("ETag", List.of("\"v1\""), "Vary", List.of(vary),
                "Cache-Control", List.of("max-age=3600")), (k, v) -> true);
        cache.cacheText(new UrlResponseInfo(200, url, headers), "body");
        assertNull(cache.getCachedResponse(url));

        var unchanged = HttpHeaders.of(Map.of("ETag", List.of("\"v1\"")), (k, v) -> true);
        var reopened = new CacheRepository(directory);
        assertNotNull(reopened.getRevalidatedResponse(new UrlResponseInfo(304, url, unchanged, reopened.snapshot(url))));
        assertNull(cache.getCachedResponse(url));

        var encoding = HttpHeaders.of(Map.of("ETag", List.of("\"v1\""), "Vary", List.of("Accept-Encoding")), (k, v) -> true);
        assertNotNull(cache.getRevalidatedResponse(new UrlResponseInfo(304, url, encoding, cache.snapshot(url))));
        assertEquals("body", cachedText(reopened, url));
    }

    /// Equal modification times cannot distinguish representations selected by language.
    @Test
    void varyingResponseNeedsMoreThanAModificationTime(@TempDir Path directory) throws IOException {
        var cache = new CacheRepository(directory);
        var url = WebURL.parse("https://example.org/variant");
        String modified = "Thu, 27 Oct 2022 07:23:58 GMT";
        var initial = HttpHeaders.of(Map.of("Last-Modified", List.of(modified)), (k, v) -> true);
        var varying = HttpHeaders.of(Map.of("Last-Modified", List.of(modified),
                "Vary", List.of("Accept-Language")), (k, v) -> true);
        cache.cacheText(new UrlResponseInfo(200, url, initial), "old");
        assertNull(cache.getRevalidatedResponse(new UrlResponseInfo(304, url, varying, cache.snapshot(url))));

        cache.cacheText(new UrlResponseInfo(200, url, varying), "new");
        assertTrue(cache.snapshot(url).validators().isEmpty());
    }

    /// Rejects malformed entity-tags, invalid dates, and ambiguous 304 headers.
    @Test
    void invalidValidatorsAndAmbiguousHeaders(@TempDir Path directory) throws IOException {
        var cache = new CacheRepository(directory);
        String modified = "Thu, 27 Oct 2022 07:23:58 GMT";
        int index = 0;
        for (String badTag : List.of("*", "\"a\", \"b\"", "w/\"v1\"", "not-quoted")) {
            var url = WebURL.parse("https://example.org/file-" + index++);
            cache.cacheText(new UrlResponseInfo(200, url, HttpHeaders.of(
                    Map.of("ETag", List.of(badTag), "Last-Modified", List.of(modified)), (k, v) -> true)), "body");
            cache.changeDirectory(directory);
            assertEquals(Map.of("if-modified-since", modified), cache.snapshot(url).validators());
        }

        var badDateUrl = WebURL.parse("https://example.org/bad-date");
        assertNull(cache.cacheText(new UrlResponseInfo(200, badDateUrl, HttpHeaders.of(
                Map.of("Last-Modified", List.of("not-a-date")), (k, v) -> true)), "body"));
        assertTrue(cache.snapshot(badDateUrl).validators().isEmpty());

        var validUrl = WebURL.parse("https://example.org/valid");
        cache.cacheText(new UrlResponseInfo(200, validUrl, HttpHeaders.of(Map.of("ETag", List.of("\"a\"")), (k, v) -> true)), "body");
        var repeatedExpires = new UrlResponseInfo(304, validUrl, HttpHeaders.of(Map.of(
                "ETag", List.of("\"a\""),
                "Expires", List.of("Thu, 1 Jan 2099 00:00:00 GMT", "Thu, 1 Jan 2026 00:00:00 GMT")), (k, v) -> true),
                cache.snapshot(validUrl));
        assertNotNull(cache.getRevalidatedResponse(repeatedExpires));
        assertNull(cache.getCachedResponse(validUrl));

        var repeatedTag = new UrlResponseInfo(304, validUrl, HttpHeaders.of(Map.of(
                "ETag", List.of("\"a\"", "\"b\""),
                "Cache-Control", List.of("max-age=3600")), (k, v) -> true), cache.snapshot(validUrl));
        assertNull(cache.getRevalidatedResponse(repeatedTag));
        cache.changeDirectory(directory);
        assertNull(cache.snapshot(validUrl).hash());
    }

    /// An unmatched strong ETag cannot freshen a response validated by a weak ETag or a date.
    @Test
    void validatorUpgradeOn304(@TempDir Path directory) throws IOException {
        var cache = new CacheRepository(directory);
        var weakUrl = WebURL.parse("https://example.org/weak");
        cache.cacheText(new UrlResponseInfo(200, weakUrl, HttpHeaders.of(
                Map.of("ETag", List.of("W/\"v1\"")), (k, v) -> true)), "body");
        assertNotNull(cache.getRevalidatedResponse(new UrlResponseInfo(304, weakUrl, HttpHeaders.of(
                Map.of("ETag", List.of("\"v1\""), "Cache-Control", List.of("max-age=3600")), (k, v) -> true),
                cache.snapshot(weakUrl))));
        cache.changeDirectory(directory);
        assertNull(cache.getCachedResponse(weakUrl));
        assertEquals(Map.of("if-none-match", "W/\"v1\""), cache.snapshot(weakUrl).validators());

        var dateUrl = weakUrl.resolve("/date");
        String firstDate = "Thu, 27 Oct 2022 07:23:58 GMT";
        cache.cacheText(new UrlResponseInfo(200, dateUrl, HttpHeaders.of(
                Map.of("Last-Modified", List.of(firstDate)), (k, v) -> true)), "body");
        assertNotNull(cache.getRevalidatedResponse(new UrlResponseInfo(304, dateUrl, HttpHeaders.of(
                Map.of("ETag", List.of("\"added\""), "Cache-Control", List.of("max-age=3600")), (k, v) -> true),
                cache.snapshot(dateUrl))));
        cache.changeDirectory(directory);
        assertNull(cache.getCachedResponse(dateUrl));
        assertEquals(Map.of("if-modified-since", firstDate), cache.snapshot(dateUrl).validators());
    }

    /// A matching If-None-Match validator takes precedence over a changed Last-Modified.
    @ParameterizedTest
    @ValueSource(strings = {"\"v1\"", "W/\"v1\""})
    void matchingETagUpdatesModificationTime(String tag, @TempDir Path directory) throws IOException {
        var cache = new CacheRepository(directory);
        var url = WebURL.parse("https://example.org/file");
        String firstDate = "Thu, 27 Oct 2022 07:23:58 GMT";
        String secondDate = "Fri, 28 Oct 2022 07:23:58 GMT";
        cache.cacheText(new UrlResponseInfo(200, url, HttpHeaders.of(
                Map.of("ETag", List.of(tag), "Last-Modified", List.of(firstDate)), (k, v) -> true)), "body");
        assertNotNull(cache.getRevalidatedResponse(new UrlResponseInfo(304, url, HttpHeaders.of(
                Map.of("ETag", List.of(tag), "Last-Modified", List.of(secondDate)), (k, v) -> true),
                cache.snapshot(url))));
        cache.changeDirectory(directory);
        assertNotNull(cache.getRevalidatedResponse(new UrlResponseInfo(304, url, HttpHeaders.of(
                Map.of("Last-Modified", List.of(secondDate), "Cache-Control", List.of("max-age=3600")), (k, v) -> true),
                cache.snapshot(url))));
        assertEquals("body", cachedText(cache, url));
    }

    /// Only entries with a known original policy can be refreshed by Expires alone.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "none         | false | false | true",
            "none         | true  | true  | true",
            "max-age=3600 | false | true  | true",
            "no-store     | false | false | false"
    })
    void legacyIndexWithoutCacheControlOn304(String policy, boolean storedExpires, boolean fresh, boolean retained,
                                             @TempDir Path directory) throws IOException {
        var url = WebURL.parse("https://example.org/legacy");
        var cache = new CacheRepository(directory);
        cache.cacheText(new UrlResponseInfo(200, url, HttpHeaders.of(
                Map.of("ETag", List.of("\"old\""), "Expires", List.of("Thu, 01 Jan 1970 00:00:00 GMT")), (k, v) -> true)), "old");

        Path indexFile = directory.resolve("cache/etag.json");
        JsonObject root = JsonParser.parseString(Files.readString(indexFile)).getAsJsonObject();
        for (JsonElement element : root.getAsJsonArray("eTag")) {
            JsonObject entry = element.getAsJsonObject();
            entry.remove("cacheControl");
            if (!storedExpires)
                entry.remove("expiresHeader");
        }
        Files.writeString(indexFile, JsonUtils.GSON.toJson(root));

        var reopened = new CacheRepository(directory);
        @Unmodifiable Map<String, @Unmodifiable List<String>> responseHeaders = "none".equals(policy)
                ? Map.of("ETag", List.of("\"old\""), "Expires", List.of("Thu, 1 Jan 2099 00:00:00 GMT"))
                : Map.of("ETag", List.of("\"old\""), "Cache-Control", List.of(policy));
        var revalidated = Objects.requireNonNull(reopened.getRevalidatedResponse(
                new UrlResponseInfo(304, url, HttpHeaders.of(responseHeaders, (k, v) -> true), reopened.snapshot(url))));
        assertEquals("old", Files.readString(revalidated.file()));

        var verified = new CacheRepository(directory);
        assertEquals(retained, !verified.snapshot(url).validators().isEmpty());
        if (fresh)
            assertEquals("old", cachedText(verified, url));
        else
            assertNull(verified.getCachedResponse(url));
    }

    /// Only a response to a request that observed the current entry may evict it.
    @Test
    void conditionalEviction(@TempDir Path directory) throws IOException {
        var cache = new CacheRepository(directory);
        var url = WebURL.parse("https://example.org/file");
        var fresh = HttpHeaders.of(Map.of("Cache-Control", List.of("max-age=3600")), (k, v) -> true);
        var noStore = HttpHeaders.of(Map.of("Cache-Control", List.of("no-store")), (k, v) -> true);

        cache.cacheText(new UrlResponseInfo(200, url, fresh), "new");
        assertNull(cache.cacheText(new UrlResponseInfo(200, url, noStore, UrlResponseInfo.CacheSnapshot.MISS), "late"));
        assertNull(cache.cacheText(new UrlResponseInfo(200, url, noStore), "unknown"));
        assertEquals("new", cachedText(new CacheRepository(directory), url));

        var pending = new UrlResponseInfo(200, url, fresh, cache.snapshot(url));
        var other = new CacheRepository(directory);
        assertNull(other.cacheText(new UrlResponseInfo(200, url, noStore, other.snapshot(url)), "updated"));
        assertNull(new CacheRepository(directory).snapshot(url).hash());

        cache.cacheText(pending, "late");
        assertNull(new CacheRepository(directory).snapshot(url).hash());
    }

    /// The caller can still use a download that took longer than its freshness lifetime.
    @Test
    void downloadAlreadyStaleOnCompletion(@TempDir Path directory) throws IOException {
        var cache = new CacheRepository(directory);
        var slowUrl = WebURL.parse("https://example.org/slow");
        var shortLived = HttpHeaders.of(Map.of("Cache-Control", List.of("max-age=1")), (k, v) -> true);
        Path downloaded = Files.writeString(directory.resolve("download"), "content");
        Path cached = Objects.requireNonNull(cache.cacheRemoteFile(
                new UrlResponseInfo(200, slowUrl, shortLived, System.currentTimeMillis() - 2_000), downloaded));
        Files.delete(downloaded);
        assertEquals("content", Files.readString(cached));
        assertNull(cache.getCachedResponse(slowUrl));
        assertEquals(Map.of(), cache.snapshot(slowUrl).validators());
    }

    /// Index lock contention in the same JVM is reported as IOException and keeps 304 bodies usable.
    @Test
    void overlappingIndexLockKeepsRevalidatedBody(@TempDir Path directory) throws IOException {
        var cache = new CacheRepository(directory);
        var url = WebURL.parse("https://example.org/locked");
        cache.cacheText(new UrlResponseInfo(200, url, HttpHeaders.of(
                Map.of("ETag", List.of("\"v1\"")), (k, v) -> true)), "old");
        var snapshot = cache.snapshot(url);

        try (var channel = FileChannel.open(directory.resolve("cache/etag.json.lock"), StandardOpenOption.WRITE);
             var ignored = channel.lock()) {
            var revalidated = Objects.requireNonNull(cache.getRevalidatedResponse(new UrlResponseInfo(304, url,
                    HttpHeaders.of(Map.of("ETag", List.of("\"v1\""), "Cache-Control", List.of("max-age=3600")), (k, v) -> true),
                    snapshot)));
            assertEquals("old", Files.readString(revalidated.file()));
            assertThrows(IOException.class, () -> cache.cacheText(response("other"), "new"));
        }
        cache.changeDirectory(directory);
        assertNull(cache.getCachedResponse(url));
        assertEquals(snapshot.validators(), cache.snapshot(url).validators());
    }
}
