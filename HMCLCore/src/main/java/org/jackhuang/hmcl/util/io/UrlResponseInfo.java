// SPDX-FileCopyrightText: Copyright (C) 2025 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.io;

import org.glavo.url.WebURL;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.net.*;
import java.net.http.HttpHeaders;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/// Captures the status, URL, and headers of an HTTP response.
///
/// @param responseCode the HTTP response status code
/// @param url the response URL
/// @param headers the response headers
/// @param cacheSnapshot the entry observed before the request, or `null` if unknown
/// @author Glavo
@NotNullByDefault
public record UrlResponseInfo(int responseCode, WebURL url, HttpHeaders headers,
                              @Nullable CacheSnapshot cacheSnapshot) {
    /// The immutable cache entry observed before connecting, including its freshness policy.
    @NotNullByDefault
    public interface CacheSnapshot {
        /// A lookup that found no cached response.
        CacheSnapshot MISS = () -> null;

        /// Returns the body hash, or null for a miss.
        @Nullable String hash();

        /// Returns the conditional headers for this request, empty when no validator is available.
        default @Unmodifiable Map<String, String> validators() {
            return Map.of();
        }
    }

    /// Creates response metadata without a request snapshot.
    public UrlResponseInfo(int responseCode, WebURL url, HttpHeaders headers) {
        this(responseCode, url, headers, null);
    }

    /// Returns the declared Content-Type or an empty string when absent.
    public String contentType() {
        return headers.firstValue("content-type").orElse("");
    }

    /// Creates response metadata from a URL connection.
    public static UrlResponseInfo of(HttpURLConnection connection) throws IOException {
        return of(connection, null);
    }

    /// Associates the response with the validators observed before connecting.
    public static UrlResponseInfo of(HttpURLConnection connection, @Nullable CacheSnapshot cacheSnapshot) throws IOException {
        return new UrlResponseInfo(connection.getResponseCode(), toWebURL(connection.getURL()), headers(connection), cacheSnapshot);
    }

    /// Parses a response URL, reporting invalid response addresses as I/O failures.
    private static WebURL toWebURL(URL url) throws IOException {
        try {
            return WebURL.of(url);
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid response URL: " + url, e);
        }
    }

    /// Combines differently capitalized occurrences of each named response field.
    private static HttpHeaders headers(URLConnection connection) {
        @Nullable Map<@Nullable String, @Nullable List<String>> headerFields = connection.getHeaderFields();
        if (headerFields == null || headerFields.isEmpty()) {
            return HttpHeaders.of(Map.of(), (k, v) -> true);
        }

        var headers = new TreeMap<String, List<String>>(String.CASE_INSENSITIVE_ORDER);
        for (Map.Entry<@Nullable String, @Nullable List<String>> entry : headerFields.entrySet()) {
            @Nullable String name = entry.getKey();
            @Nullable List<String> values = entry.getValue();
            if (name != null && values != null) {
                headers.computeIfAbsent(name, key -> new ArrayList<>()).addAll(values);
            }
        }
        return HttpHeaders.of(headers, (name, value) -> true);
    }
}
