// SPDX-FileCopyrightText: Copyright (C) 2025 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.io;

import org.glavo.url.WebURL;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jetbrains.annotations.Contract;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.net.*;
import java.net.http.HttpHeaders;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/// Captures request timing and the status, URL, and headers of an HTTP response.
///
/// @param responseCode the HTTP response status code
/// @param url the response URL
/// @param headers the response headers
/// @param requestTimeMillis the estimated request start time in milliseconds since the Unix epoch
/// @author Glavo
public record UrlResponseInfo(int responseCode, WebURL url, HttpHeaders headers, long requestTimeMillis) {
    /// Matches an RFC 9110 strong entity-tag (`DQUOTE *etagc DQUOTE`).
    private static final Pattern STRONG_ETAG_PATTERN = Pattern.compile("\"[\\x21\\x23-\\x7E\\x80-\\xFF]*\"");

    /// Returns whether `eTag` is a strong entity-tag as defined by RFC 9110.
    @Contract(value = "null -> false", pure = true)
    public static boolean isStrongETag(@Nullable String eTag) {
        return eTag != null && STRONG_ETAG_PATTERN.matcher(eTag).matches();
    }

    /// Returns the SHA-1 supplied by BMCLAPI, or null if the field is absent or malformed.
    public @Nullable String bmclapiHash() {
        return headers.firstValue("x-bmclapi-hash").filter(DigestUtils::isSha1Digest).orElse(null);
    }

    /// Uses the current time as the request start when timing information is unavailable.
    public UrlResponseInfo(int responseCode, WebURL url, HttpHeaders headers) {
        this(responseCode, url, headers, System.currentTimeMillis());
    }

    /// Records the time before requesting the response code and reads the response metadata.
    ///
    /// @throws IOException if the response code or URL cannot be read
    public static UrlResponseInfo of(HttpURLConnection connection) throws IOException {
        long requestTime = System.currentTimeMillis();
        int status = connection.getResponseCode();
        return new UrlResponseInfo(status, toWebURL(connection.getURL()), headers(connection), requestTime);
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

        LinkedHashMap<String, List<String>> headers = new LinkedHashMap<>();
        for (Map.Entry<@Nullable String, @Nullable List<String>> entry : headerFields.entrySet()) {
            @Nullable String name = entry.getKey();
            @Nullable List<String> values = entry.getValue();
            if (name != null && values != null) {
                headers.put(name, List.copyOf(values));
            }
        }
        return HttpHeaders.of(headers, (name, value) -> true);
    }
}
