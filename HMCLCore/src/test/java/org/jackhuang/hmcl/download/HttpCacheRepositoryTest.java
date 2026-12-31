// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download;

import org.glavo.url.WebURL;
import org.jackhuang.hmcl.util.io.UrlResponseInfo;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.http.HttpHeaders;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Checks HTTP freshness calculation and multi-instance eviction behavior of [CacheRepository].
@NotNullByDefault
final class HttpCacheRepositoryTest {
    /// Reads the body of a fresh entry without issuing a conditional request.
    private static String freshText(CacheRepository repository, WebURL url) throws IOException {
        return Files.readString(Objects.requireNonNull(repository.getCachedResponse(url)).file());
    }

    /// Checks that the entry is still indexed but cannot be served without validation.
    private static void assertStale(CacheRepository repository, WebURL url) {
        assertNull(repository.getCachedResponse(url));
        assertNotNull(repository.snapshot(url).hash());
    }

    /// An outstanding request cannot populate a different cache when the common directory changes.
    @Test
    void requestKeepsItsCacheDirectory(@TempDir Path directory) throws Exception {
        Path first = directory.resolve("first");
        Path second = directory.resolve("second");
        var repository = new CacheRepository(first);
        var url = WebURL.parse("https://example.org/file");
        var headers = HttpHeaders.of(Map.of("Cache-Control", List.of("max-age=3600")), (k, v) -> true);
        var request = repository.snapshot(url);
        var response = new UrlResponseInfo(200, url, headers, request);
        repository.changeDirectory(second);
        Path result = Objects.requireNonNull(repository.cacheText(response, "first"));
        assertEquals("first", Files.readString(result));
        assertTrue(result.startsWith(first));
        assertNull(repository.snapshot(url).hash());
        repository.changeDirectory(second);
        assertNull(repository.snapshot(url).hash());
    }

    /// An explicit cache miss cannot authorize replacing or evicting a later mapping.
    @ParameterizedTest
    @ValueSource(strings = {"max-age=3600", "no-store"})
    void lateResponseToMissPreservesNewEntry(String policy, @TempDir Path directory) throws IOException {
        var repository = new CacheRepository(directory);
        var url = WebURL.parse("https://example.org/file");
        var headers = HttpHeaders.of(Map.of("Cache-Control", List.of(policy)), (k, v) -> true);
        var pending = new UrlResponseInfo(200, url, headers, UrlResponseInfo.CacheSnapshot.MISS);
        var fresh = HttpHeaders.of(Map.of("Cache-Control", List.of("max-age=3600")), (k, v) -> true);
        repository.cacheText(new UrlResponseInfo(200, url, fresh), "new");
        repository.cacheText(pending, "late");
        assertEquals("new", freshText(new CacheRepository(directory), url));
    }

    /// Evicting an entry invalidates outstanding writes that observed it.
    @Test
    void lateResponseCannotRestoreEvictedEntry(@TempDir Path directory) throws IOException {
        var repository = new CacheRepository(directory);
        var url = WebURL.parse("https://example.org/file");
        var headers = HttpHeaders.of(Map.of("Cache-Control", List.of("max-age=3600")), (k, v) -> true);
        repository.cacheText(new UrlResponseInfo(200, url, headers), "old");
        var pending = new UrlResponseInfo(200, url, headers, repository.snapshot(url));
        new CacheRepository(directory).snapshot(url).evict();
        repository.cacheText(pending, "late");
        assertNull(new CacheRepository(directory).snapshot(url).hash());
    }

    /// Malformed index data must not prevent a later download from installing a persistent mapping.
    @ParameterizedTest
    @ValueSource(strings = {"{\"eTag\":[", "{}", "{\"eTag\":[null,{}]}", "{\"eTag\":[{\"url\":\"broken\"}]}"})
    void recoverDamagedIndex(String content, @TempDir Path directory) throws Exception {
        Path index = Files.createDirectories(directory.resolve("cache")).resolve("etag.json");
        Files.writeString(index, content);
        var repository = new CacheRepository(directory);
        var url = WebURL.parse("https://example.org/file");
        var headers = HttpHeaders.of(Map.of("Cache-Control", List.of("max-age=3600")), (k, v) -> true);
        repository.cacheText(new UrlResponseInfo(200, url, headers), "new");
        assertEquals("new", freshText(repository, url));
        repository.changeDirectory(directory);
        assertEquals("new", freshText(repository, url));
    }

    /// A damaged entry cannot displace a usable mapping in the same index.
    @Test
    void preserveHealthyIndexEntries(@TempDir Path directory) throws Exception {
        var repository = new CacheRepository(directory);
        var url = WebURL.parse("https://example.org/file");
        var headers = HttpHeaders.of(Map.of("Cache-Control", List.of("max-age=3600")), (k, v) -> true);
        repository.cacheText(new UrlResponseInfo(200, url, headers), "body");
        Path file = directory.resolve("cache/etag.json");
        String json = Files.readString(file);
        int end = json.lastIndexOf(']');
        Files.writeString(file, json.substring(0, end) + ",null,{}, {\"url\":\"" + url + "\",\"hash\":\"bad\"}" + json.substring(end));
        repository.changeDirectory(directory);
        assertEquals("body", freshText(repository, url));
        var other = url.resolve("/other");
        repository.cacheText(new UrlResponseInfo(200, other, headers), "other");
        repository.changeDirectory(directory);
        assertEquals("body", freshText(repository, url));
        assertEquals("other", freshText(repository, other));
    }

    /// Replacing one URL must leave the previous file available to other URLs that share its hash.
    @Test
    void replacingSharedContent(@TempDir Path directory) throws Exception {
        var repository = new CacheRepository(directory);
        var url = WebURL.parse("https://example.org/file");
        var mirror = url.resolve("/mirror");
        var headers = HttpHeaders.of(Map.of("Cache-Control", List.of("max-age=3600")), (k, v) -> true);
        repository.cacheText(new UrlResponseInfo(200, url, headers), "shared");
        repository.cacheText(new UrlResponseInfo(200, mirror, headers), "shared");
        repository.cacheText(new UrlResponseInfo(200, url, headers), "new");
        repository.changeDirectory(directory);
        assertEquals("new", freshText(repository, url));
        assertEquals("shared", freshText(repository, mirror));
    }

    /// If-None-Match must identify one stored representation, never a wildcard or a list of unrelated tags.
    @ParameterizedTest
    @ValueSource(strings = {"*", "\"a\", \"b\"", "w/\"v1\"", "not-quoted"})
    void invalidEntityTagCannotValidate(String tag, @TempDir Path directory) throws Exception {
        var repository = new CacheRepository(directory);
        var url = WebURL.parse("https://example.org/file");
        String modified = "Thu, 27 Oct 2022 07:23:58 GMT";
        var headers = HttpHeaders.of(Map.of("ETag", List.of(tag), "Last-Modified", List.of(modified)), (k, v) -> true);
        repository.cacheText(new UrlResponseInfo(200, url, headers), "body");
        repository.changeDirectory(directory);
        assertEquals(Map.of("if-modified-since", modified), repository.snapshot(url).validators());
    }

    /// Conflicting singleton fields in a 304 cannot establish a match with the stored response.
    @Test
    void ambiguousValidatorsDoNotRefresh(@TempDir Path directory) throws Exception {
        var repository = new CacheRepository(directory);
        var url = WebURL.parse("https://example.org/file");
        var headers = HttpHeaders.of(Map.of("ETag", List.of("\"a\"")), (k, v) -> true);
        repository.cacheText(new UrlResponseInfo(200, url, headers), "body");
        var response = HttpHeaders.of(Map.of("ETag", List.of("\"a\"", "\"b\""),
                "Cache-Control", List.of("max-age=3600")), (k, v) -> true);
        var request = repository.snapshot(url);
        assertThrows(IOException.class, () -> request.use(new UrlResponseInfo(304, url, response, request),
                cached -> Files.readString(cached.file())));
        repository.changeDirectory(directory);
        assertNull(repository.snapshot(url).hash());
    }

    /// Computes freshness deadlines using apparent age, Age, repeated max-age, and overflow clamping.
    @Test
    void freshnessDeadline() {
        long requestTime = Instant.parse("2026-01-01T00:00:30Z").toEpochMilli();
        var url = WebURL.parse("https://example.org/file");
        var headers = HttpHeaders.of(Map.of(
                "Date", List.of("Thu, 1 Jan 2026 00:00:00 GMT"),
                "Age", List.of("10")), (name, value) -> true);
        var response = new UrlResponseInfo(304, url, headers, requestTime);
        assertEquals(requestTime + 30_000, CacheRepository.CachePolicy.parse(response, "max-age=60", null).expires());

        var older = HttpHeaders.of(Map.of(
                "Date", List.of("Thu, 1 Jan 2026 00:00:00 GMT"),
                "Age", List.of("59")), (name, value) -> true);
        var cached = new UrlResponseInfo(304, url, older, requestTime);
        String expires = "Thu, 1 Jan 2026 00:01:00 GMT";
        long clamped = requestTime - 59_000 + CacheRepository.CachePolicy.MAX_DELTA_SECONDS * 1000L;
        assertEquals(requestTime + 1_000, CacheRepository.CachePolicy.parse(cached, "max-age=60", null).expires());
        assertEquals(requestTime + 1_000, CacheRepository.CachePolicy.parse(cached, "s-maxage=3600", expires).expires());
        assertEquals(0, CacheRepository.CachePolicy.parse(cached, "no-cache", expires).expires());
        assertEquals(clamped, CacheRepository.CachePolicy.parse(cached, "max-age=9223372036854775807", expires).expires());
        assertEquals(clamped, CacheRepository.CachePolicy.parse(cached, "max-age=99999999999999999999999999", expires).expires());

        var spacedAge = new UrlResponseInfo(304, url, HttpHeaders.of(Map.of(
                "Date", List.of("Thu, 1 Jan 2026 00:00:00 GMT"),
                "Age", List.of(" 10 ")), (name, value) -> true), requestTime);
        assertEquals(requestTime + 30_000, CacheRepository.CachePolicy.parse(spacedAge, "max-age=60", null).expires());
        assertEquals(requestTime + 30_000, CacheRepository.CachePolicy.parse(spacedAge, "max-age=60, max-age=60", null).expires());
        assertEquals(requestTime + 30_000, CacheRepository.CachePolicy.parse(spacedAge, "max-age=60, max-age=\"60\"", null).expires());
        assertEquals(0, CacheRepository.CachePolicy.parse(spacedAge, "max-age=60, max-age=120", null).expires());
        assertEquals(0, CacheRepository.CachePolicy.parse(spacedAge, "max-age, max-age=60", null).expires());

        var overflowAge = new UrlResponseInfo(304, url, HttpHeaders.of(Map.of(
                "Date", List.of("Thu, 1 Jan 2026 00:00:00 GMT"),
                "Age", List.of("9223372036854775807")), (name, value) -> true), requestTime);
        assertEquals(0, CacheRepository.CachePolicy.parse(overflowAge, "max-age=9223372036854775807", null).expires());
    }

    /// A matching weak ETag or Last-Modified permits refresh, but a 304 with neither does not.
    @ParameterizedTest
    @CsvSource({
            "ETag, W/\"v1\", true",
            "ETag, W/\"v1\", false",
            "Last-Modified, 'Thu, 27 Oct 2022 07:23:58 GMT', true"
    })
    void refreshRequiresMatchingValidator(String name, String value, boolean echoValidator,
                                          @TempDir Path directory) throws Exception {
        var url = WebURL.parse("https://example.org/file");
        var repository = new CacheRepository(directory);
        var initial = HttpHeaders.of(Map.of(name, List.of(value)), (k, v) -> true);
        repository.cacheText(new UrlResponseInfo(200, url, initial), "body");

        var response = HttpHeaders.of(Map.of(name, List.of(value), "Cache-Control", List.of("max-age=3600")),
                (k, v) -> echoValidator || !k.equalsIgnoreCase(name));
        var request = repository.snapshot(url);
        assertEquals("body", request.use(new UrlResponseInfo(304, url, response, request),
                cached -> Files.readString(cached.file())));

        repository.changeDirectory(directory);
        if (echoValidator)
            assertEquals("body", freshText(repository, url));
        else
            assertStale(repository, url);
    }

    /// Invalid dates cannot become validators, and ambiguous dates cannot extend freshness.
    @Test
    void invalidCacheDates(@TempDir Path directory) throws Exception {
        var repository = new CacheRepository(directory);
        var url = WebURL.parse("https://example.org/file");
        var invalid = HttpHeaders.of(Map.of("Last-Modified", List.of("not-a-date")), (k, v) -> true);
        repository.cacheText(new UrlResponseInfo(200, url, invalid), "body");
        assertTrue(repository.snapshot(url).validators().isEmpty());

        String future = "Thu, 1 Jan 2099 00:00:00 GMT";
        String past = "Thu, 1 Jan 2026 00:00:00 GMT";
        var ambiguous = HttpHeaders.of(Map.of("Date", List.of(future, past)), (k, v) -> true);
        var response = new UrlResponseInfo(304, url, ambiguous);
        assertEquals(0L, CacheRepository.CachePolicy.parse(response, "max-age=3600", null).expires());

        var initial = HttpHeaders.of(Map.of("ETag", List.of("\"v1\"")), (k, v) -> true);
        repository.cacheText(new UrlResponseInfo(200, url, initial), "body");
        var updated = HttpHeaders.of(Map.of("ETag", List.of("\"v1\""), "Expires", List.of(future, past)), (k, v) -> true);
        var request = repository.snapshot(url);
        request.use(new UrlResponseInfo(304, url, updated, request), cached -> Files.readString(cached.file()));
        repository.changeDirectory(directory);
        assertStale(repository, url);
    }

    /// A Vary restriction introduced by either response survives revalidation and index reloads.
    @ParameterizedTest
    @CsvSource({"200, *", "200, Accept-Language", "304, *", "304, Accept-Language"})
    void varyRequiresRevalidation(int introduced, String field, @TempDir Path directory) throws Exception {
        var repository = new CacheRepository(directory);
        var url = WebURL.parse("https://example.org/file");
        var headers = HttpHeaders.of(Map.of("ETag", List.of("\"v1\""),
                "Cache-Control", List.of("max-age=3600"), "Vary", List.of(field)), (k, v) -> true);
        var ordinary = HttpHeaders.of(Map.of("ETag", List.of("\"v1\""),
                "Cache-Control", List.of("max-age=3600")), (k, v) -> true);
        repository.cacheText(new UrlResponseInfo(200, url, introduced == 200 ? headers : ordinary), "body");
        if (introduced == 200)
            assertStale(repository, url);

        for (int round = 0; round < 2; round++) {
            var request = repository.snapshot(url);
            assertEquals(Map.of("if-none-match", "\"v1\""), request.validators());
            var response = new UrlResponseInfo(304, url, introduced == 304 && round == 0 ? headers : ordinary, request);
            assertEquals("body", request.use(response, cached -> Files.readString(cached.file())));
            repository.changeDirectory(directory);
            assertStale(repository, url);
        }

        repository.cacheText(new UrlResponseInfo(200, url, ordinary), "body");
        assertEquals("body", freshText(repository, url));
    }

    /// A download that outlives max-age is still available to its caller but cannot satisfy another request.
    @Test
    void completedDownloadMayAlreadyBeStale(@TempDir Path directory) throws Exception {
        var url = WebURL.parse("https://example.org/file");
        var repository = new CacheRepository(directory);
        var headers = HttpHeaders.of(Map.of("Cache-Control", List.of("max-age=1")), (k, v) -> true);
        var response = new UrlResponseInfo(200, url, headers, System.currentTimeMillis() - 2_000);
        Path downloaded = Files.writeString(directory.resolve("download"), "content");
        Path cached = Objects.requireNonNull(repository.cacheRemoteFile(response, downloaded));
        Files.delete(downloaded);
        assertEquals("content", Files.readString(cached));
        assertEquals(Map.of(), repository.snapshot(url).validators());
        assertStale(repository, url);
    }

    /// A matching strong tag permits replacing Last-Modified, which can then validate a later response.
    @Test
    void strongTagTakesPrecedenceOverModificationTime(@TempDir Path directory) throws Exception {
        var url = WebURL.parse("https://example.org/file");
        var repository = new CacheRepository(directory);
        var initial = HttpHeaders.of(Map.of("ETag", List.of("\"v1\""),
                "Last-Modified", List.of("Thu, 27 Oct 2022 07:23:58 GMT")), (k, v) -> true);
        repository.cacheText(new UrlResponseInfo(200, url, initial), "body");

        String modified = "Fri, 28 Oct 2022 07:23:58 GMT";
        var changed = HttpHeaders.of(Map.of("ETag", List.of("\"v1\""),
                "Last-Modified", List.of(modified)), (k, v) -> true);
        var request = repository.snapshot(url);
        assertEquals("body", request.use(new UrlResponseInfo(304, url, changed, request),
                cached -> Files.readString(cached.file())));

        repository.changeDirectory(directory);
        var later = HttpHeaders.of(Map.of("Last-Modified", List.of(modified),
                "Cache-Control", List.of("max-age=3600")), (k, v) -> true);
        var next = repository.snapshot(url);
        assertEquals("body", next.use(new UrlResponseInfo(304, url, later, next),
                cached -> Files.readString(cached.file())));
        assertEquals("body", freshText(repository, url));
    }

    /// A consumer that rejects an old file cannot evict an entry installed during consumption.
    @Test
    void rejectedFileDoesNotEvictReplacement(@TempDir Path directory) throws Exception {
        var url = WebURL.parse("https://example.org/file");
        var repository = new CacheRepository(directory);
        var initial = HttpHeaders.of(Map.of("ETag", List.of("\"old\"")), (k, v) -> true);
        repository.cacheText(new UrlResponseInfo(200, url, initial), "old");
        var request = repository.snapshot(url);
        var replacement = HttpHeaders.of(Map.of("Cache-Control", List.of("max-age=3600")), (k, v) -> true);
        IOException rejection = new IOException("Rejected cached file");
        IOException failure = assertThrows(IOException.class, () ->
                request.use(new UrlResponseInfo(304, url, initial, request), cached -> {
                    repository.cacheText(new UrlResponseInfo(200, url, replacement), "new");
                    throw rejection;
                }));
        assertEquals(rejection, failure);
        repository.changeDirectory(directory);
        assertEquals("new", freshText(repository, url));
    }

    /// Preserves a newer disk entry across conditional refresh and eviction, even with identical file timestamps.
    @ParameterizedTest
    @CsvSource({
            "remove, 0", "no-store, 0", "max-age=3600, 0",
            "remove, 5000", "no-store, 5000", "max-age=3600, 5000"
    })
    void conditionalUpdatePreservesNewerDiskEntry(String policy, long offsetMillis, @TempDir Path directory) throws Exception {
        var url = WebURL.parse("https://example.org/file");
        var repoA = new CacheRepository(directory);
        var oldHeaders = HttpHeaders.of(Map.of(
                "ETag", List.of("\"old\""),
                "Cache-Control", List.of("no-cache")), (name, value) -> true);
        repoA.cacheText(new UrlResponseInfo(200, url, oldHeaders), "old");

        Path indexFile = directory.resolve("cache/etag.json");
        FileTime timestamp = Files.getLastModifiedTime(indexFile);
        var repoB = new CacheRepository(directory);
        var newHeaders = HttpHeaders.of(Map.of(
                "ETag", List.of("\"new\""),
                "Cache-Control", List.of("max-age=3600")), (name, value) -> true);
        var replacement = new UrlResponseInfo(200, url, newHeaders);
        FileTime modified = FileTime.from(timestamp.toInstant().plusMillis(offsetMillis));
        var request = repoA.snapshot(url);
        if (policy.equals("remove")) {
            repoB.cacheText(replacement, "new");
            Files.setLastModifiedTime(indexFile, modified);
            request.evict();
        } else {
            var revalidationHeaders = HttpHeaders.of(Map.of(
                    "ETag", List.of("\"old\""),
                    "Cache-Control", List.of(policy)), (name, value) -> true);
            request.use(new UrlResponseInfo(304, url, revalidationHeaders, request), cached -> {
                assertEquals("old", Files.readString(cached.file()));
                repoB.cacheText(replacement, "new");
                Files.setLastModifiedTime(indexFile, modified);
                return null;
            });
        }

        assertEquals(Map.of("if-none-match", "\"new\""), repoA.snapshot(url).validators());
        var reloaded = new CacheRepository(directory);
        assertEquals(Map.of("if-none-match", "\"new\""), reloaded.snapshot(url).validators());
        assertEquals("new", freshText(reloaded, url));
    }
}
