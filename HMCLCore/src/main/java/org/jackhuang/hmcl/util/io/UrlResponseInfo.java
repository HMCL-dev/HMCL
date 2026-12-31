// SPDX-FileCopyrightText: Copyright (C) 2025 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.io;

import org.glavo.url.WebURL;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jetbrains.annotations.Contract;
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
import java.util.regex.Pattern;

/// Captures request timing and the status, URL, and headers of an HTTP response.
///
/// @param responseCode the HTTP response status code
/// @param url the response URL
/// @param headers the response headers
/// @param requestTimeMillis the estimated request start time in milliseconds since the Unix epoch
/// @param cacheSnapshot the URL mapping observed before the request, or `null` if unknown
/// @author Glavo
@NotNullByDefault
public record UrlResponseInfo(int responseCode, WebURL url, HttpHeaders headers, long requestTimeMillis,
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

    /// Matches an RFC 9110 strong entity-tag (`DQUOTE *etagc DQUOTE`).
    private static final Pattern STRONG_ETAG_PATTERN = Pattern.compile("\"[\\x21\\x23-\\x7E\\x80-\\xFF]*\"");

    /// Returns whether `eTag` is a strong entity-tag as defined by RFC 9110.
    @Contract(value = "null -> false", pure = true)
    public static boolean isStrongETag(@Nullable String eTag) {
        return eTag != null && STRONG_ETAG_PATTERN.matcher(eTag).matches();
    }

    /// Returns whether the field contains one strong or weak entity tag, excluding lists and wildcards.
    @Contract(value = "null -> false", pure = true)
    public static boolean isEntityTag(@Nullable String value) {
        return value != null && isStrongETag(value.startsWith("W/") ? value.substring(2) : value);
    }

    /// Returns a singleton field's value, or null if the field is absent or repeated.
    public @Nullable String singleValue(String name) {
        @Unmodifiable List<String> values = headers.allValues(name);
        return values.size() == 1 ? values.get(0) : null;
    }

    /// Returns the declared Content-Type, or an empty string for an absent or repeated field.
    public String contentType() {
        @Nullable String type = singleValue("content-type");
        return type == null ? "" : type;
    }

    /// Returns the SHA-1 supplied by BMCLAPI, or null if the field is absent or malformed.
    public @Nullable String bmclapiHash() {
        @Nullable String hash = singleValue("x-bmclapi-hash");
        return hash != null && DigestUtils.isSha1Digest(hash) ? hash : null;
    }

    /// Uses the current time as the request start when timing information is unavailable.
    public UrlResponseInfo(int responseCode, WebURL url, HttpHeaders headers) {
        this(responseCode, url, headers, System.currentTimeMillis(), null);
    }

    /// Creates metadata for a request with a known start time and no cache snapshot.
    public UrlResponseInfo(int responseCode, WebURL url, HttpHeaders headers, long requestTimeMillis) {
        this(responseCode, url, headers, requestTimeMillis, null);
    }

    /// Associates a response with a cache snapshot when the request start time is unknown.
    public UrlResponseInfo(int responseCode, WebURL url, HttpHeaders headers, @Nullable CacheSnapshot cacheSnapshot) {
        this(responseCode, url, headers, System.currentTimeMillis(), cacheSnapshot);
    }

    /// Records the time before requesting the response code and reads the response metadata.
    ///
    /// @throws IOException if the response code or URL cannot be read
    public static UrlResponseInfo of(HttpURLConnection connection) throws IOException {
        return of(connection, null);
    }

    /// Captures the start time before requesting the response code and retains the request's cache snapshot.
    ///
    /// @throws IOException if the response code or URL cannot be read
    public static UrlResponseInfo of(HttpURLConnection connection, @Nullable CacheSnapshot cacheSnapshot) throws IOException {
        long requestTime = System.currentTimeMillis();
        int status = connection.getResponseCode();
        return new UrlResponseInfo(status, toWebURL(connection.getURL()), headers(connection), requestTime, cacheSnapshot);
    }

    /// Parses a response URL, reporting invalid response addresses as I/O failures.
    private static WebURL toWebURL(URL url) throws IOException {
        try {
            return WebURL.of(url);
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid response URL: " + url, e);
        }
    }

    /// Copies named header fields from a URL connection.
    private static HttpHeaders headers(URLConnection connection) {
        @Nullable Map<@Nullable String, @Nullable List<String>> headerFields = connection.getHeaderFields();
        if (headerFields == null || headerFields.isEmpty()) {
            return HttpHeaders.of(Map.of(), (k, v) -> true);
        }

        // URLConnection can expose different spellings of the same field as separate keys.
        Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (Map.Entry<@Nullable String, @Nullable List<String>> entry : headerFields.entrySet()) {
            @Nullable String name = entry.getKey();
            @Nullable List<String> values = entry.getValue();
            if (name != null && values != null) {
                headers.computeIfAbsent(name, ignored -> new ArrayList<>()).addAll(values);
            }
        }
        return HttpHeaders.of(headers, (name, value) -> true);
    }
}
