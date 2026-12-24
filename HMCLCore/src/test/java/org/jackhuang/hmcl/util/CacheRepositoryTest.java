// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util;

import org.glavo.url.WebURL;
import org.jackhuang.hmcl.util.io.UrlResponseInfo;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.http.HttpHeaders;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/// Checks HTTP freshness calculation and multi-instance eviction behavior of [CacheRepository].
@NotNullByDefault
class CacheRepositoryTest {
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

    /// Preserves a newer disk entry when a stale repository instance evicts its old snapshot.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void evictionPreservesNewerDiskEntry(boolean viaRefresh, @TempDir Path directory) throws Exception {
        var url = WebURL.parse("https://example.org/file");
        var repoA = new CacheRepository();
        repoA.changeDirectory(directory);
        var oldHeaders = HttpHeaders.of(Map.of(
                "ETag", List.of("\"old\""),
                "Cache-Control", List.of("no-cache")), (name, value) -> true);
        repoA.cacheText(new UrlResponseInfo(200, url, oldHeaders), "old");

        var repoB = new CacheRepository();
        repoB.changeDirectory(directory);
        var newHeaders = HttpHeaders.of(Map.of(
                "ETag", List.of("\"new\""),
                "Cache-Control", List.of("max-age=3600")), (name, value) -> true);
        repoB.cacheText(new UrlResponseInfo(200, url, newHeaders), "new");

        // Advance mtime so repoA reloads the index written by repoB before persisting its eviction.
        Path indexFile = directory.resolve("cache/etag.json");
        Files.setLastModifiedTime(indexFile, FileTime.fromMillis(Files.getLastModifiedTime(indexFile).toMillis() + 5_000));

        if (viaRefresh) {
            var revalidationHeaders = HttpHeaders.of(Map.of(
                    "ETag", List.of("\"old\""),
                    "Cache-Control", List.of("no-store")), (name, value) -> true);
            repoA.refreshRemoteCache(new UrlResponseInfo(304, url, revalidationHeaders), Map.of("if-none-match", "\"old\""));
        } else {
            repoA.removeRemoteEntry(url);
        }

        var reloaded = new CacheRepository();
        reloaded.changeDirectory(directory);
        assertEquals(Map.of("if-none-match", "\"new\""), reloaded.injectConnection(url));
        assertEquals("new", Files.readString(reloaded.getCachedRemoteFile(url, false)));
    }
}
