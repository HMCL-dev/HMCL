// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util;

import org.jackhuang.hmcl.util.io.UrlResponseInfo;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.time.DateTimeException;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/// Storage and freshness rules for a private HTTP cache.
///
/// @param noStore whether the response must be excluded from the URL index
/// @param hasMaxAge whether a max-age value was supplied for a storable response
/// @param expires the exclusive expiration time in epoch milliseconds, or zero to require validation
@NotNullByDefault
record HttpCachePolicy(boolean noStore, boolean hasMaxAge, long expires) {
    /// Interprets the effective cache fields using the timing and age of the latest response.
    static HttpCachePolicy parse(UrlResponseInfo info, String cacheControl, @Nullable String expiresHeader) {
        boolean noCache = false;
        @Nullable String maxAge = null;
        for (int start = 0, end; start < cacheControl.length(); start = end + 1) {
            end = directiveEnd(cacheControl, start);
            String directive = cacheControl.substring(start, end).trim();
            int separator = directive.indexOf('=');
            String name = separator < 0 ? directive : directive.substring(0, separator).trim();
            switch (name.toLowerCase(Locale.ROOT)) {
                case "no-store" -> {
                    return new HttpCachePolicy(true, false, 0);
                }
                case "no-cache" -> noCache = true;
                case "max-age" -> {
                    if (maxAge != null || separator < 0) {
                        noCache = true;
                    } else {
                        maxAge = directive.substring(separator + 1).trim();
                        if (maxAge.length() >= 2 && maxAge.startsWith("\"") && maxAge.endsWith("\""))
                            maxAge = maxAge.substring(1, maxAge.length() - 1);
                    }
                }
            }
        }
        long expires = noCache ? 0 : expirationTime(info, maxAge, expiresHeader);
        return new HttpCachePolicy(false, maxAge != null, expires);
    }

    /// Finds the next comma outside a quoted directive argument, or the end of the field.
    private static int directiveEnd(String value, int start) {
        boolean quoted = false;
        for (int i = start; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"')
                quoted = !quoted;
            else if (quoted && c == '\\')
                i++;
            else if (!quoted && c == ',')
                return i;
        }
        return value.length();
    }

    /// Computes the freshness deadline accounting for both apparent age and transfer time (RFC 9111 §4.2.3).
    private static long expirationTime(UrlResponseInfo info, @Nullable String maxAge, @Nullable String expiresHeader) {
        try {
            long requestTime = info.requestTimeMillis();
            long date = info.headers().firstValue("date").map(HttpCachePolicy::parseDate).orElse(requestTime);
            long age = secondsToMillis(info.headers().firstValue("age").orElse("0"));
            long lifetime;
            if (maxAge != null)
                lifetime = secondsToMillis(maxAge);
            else if (expiresHeader != null)
                lifetime = Math.subtractExact(parseDate(expiresHeader), date);
            else
                return 0;
            // Subtracting Age from request time also accounts for the time spent awaiting the response.
            long origin = Math.min(date, Math.subtractExact(requestTime, age));
            return lifetime <= 0 ? 0 : Math.addExact(origin, lifetime);
        } catch (DateTimeException | ArithmeticException | NumberFormatException e) {
            return 0;
        }
    }

    /// Parses a nonnegative HTTP delta-seconds value without wrapping on overflow.
    private static long secondsToMillis(String value) {
        if (value.isEmpty() || !value.chars().allMatch(c -> c >= '0' && c <= '9'))
            throw new NumberFormatException(value);
        return Math.multiplyExact(Long.parseLong(value), 1000L);
    }

    /// Converts an RFC 1123 date to epoch milliseconds.
    private static long parseDate(String value) {
        return ZonedDateTime.parse(value.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli();
    }
}
