// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util;

import org.glavo.url.WebURL;
import org.jackhuang.hmcl.util.io.UrlResponseInfo;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;

import java.net.http.HttpHeaders;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/// Checks HTTP freshness deadlines independently of the wall clock.
@NotNullByDefault
class HttpCachePolicyTest {
    /// Uses the larger of apparent age and the age reported by the intermediary.
    @Test
    void freshnessDeadline() {
        long requestTime = Instant.parse("2026-01-01T00:00:30Z").toEpochMilli();
        var url = WebURL.parse("https://example.org/file");
        var headers = HttpHeaders.of(Map.of(
                "Date", List.of("Thu, 1 Jan 2026 00:00:00 GMT"),
                "Age", List.of("10")), (name, value) -> true);
        var response = new UrlResponseInfo(304, url, headers, requestTime);
        assertEquals(requestTime + 30_000, HttpCachePolicy.parse(response, "max-age=60", null).expires());

        var older = HttpHeaders.of(Map.of(
                "Date", List.of("Thu, 1 Jan 2026 00:00:00 GMT"),
                "Age", List.of("59")), (name, value) -> true);
        var cached = new UrlResponseInfo(304, url, older, requestTime);
        String expires = "Thu, 1 Jan 2026 00:01:00 GMT";
        assertEquals(requestTime + 1_000, HttpCachePolicy.parse(cached, "max-age=60", null).expires());
        assertEquals(requestTime + 1_000, HttpCachePolicy.parse(cached, "s-maxage=3600", expires).expires());
        assertEquals(0, HttpCachePolicy.parse(cached, "no-cache", expires).expires());
        assertEquals(Long.MAX_VALUE, HttpCachePolicy.parse(cached, "max-age=9223372036854775807", expires).expires());
        assertEquals(Long.MAX_VALUE, HttpCachePolicy.parse(cached, "max-age=99999999999999999999999999", expires).expires());
    }

    /// Trims Age values, takes the maximum across repeated headers, and expires overflowing Age.
    @Test
    void ageAndRepeatedMaxAge() {
        long requestTime = Instant.parse("2026-01-01T00:00:30Z").toEpochMilli();
        var url = WebURL.parse("https://example.org/file");
        var spacedAge = new UrlResponseInfo(304, url, HttpHeaders.of(Map.of(
                "Date", List.of("Thu, 1 Jan 2026 00:00:00 GMT"),
                "Age", List.of(" 10 ")), (name, value) -> true), requestTime);
        assertEquals(requestTime + 30_000, HttpCachePolicy.parse(spacedAge, "max-age=60", null).expires());
        assertEquals(requestTime + 30_000, HttpCachePolicy.parse(spacedAge, "max-age=60, max-age=60", null).expires());
        assertEquals(requestTime + 30_000, HttpCachePolicy.parse(spacedAge, "max-age=60, max-age=\"60\"", null).expires());
        assertEquals(0, HttpCachePolicy.parse(spacedAge, "max-age=60, max-age=120", null).expires());
        assertEquals(0, HttpCachePolicy.parse(spacedAge, "max-age, max-age=60", null).expires());

        var repeatedAge = new UrlResponseInfo(304, url, HttpHeaders.of(Map.of(
                "Date", List.of("Thu, 1 Jan 2026 00:00:00 GMT"),
                "Age", List.of("10", "59")), (name, value) -> true), requestTime);
        assertEquals(requestTime + 1_000, HttpCachePolicy.parse(repeatedAge, "max-age=60", null).expires());

        var overflowAge = new UrlResponseInfo(304, url, HttpHeaders.of(Map.of(
                "Date", List.of("Thu, 1 Jan 2026 00:00:00 GMT"),
                "Age", List.of("9223372036854775807")), (name, value) -> true), requestTime);
        assertEquals(0, HttpCachePolicy.parse(overflowAge, "max-age=9223372036854775807", null).expires());
    }
}
