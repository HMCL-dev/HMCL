// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util;

import org.jackhuang.hmcl.util.io.UrlResponseInfo;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.time.DateTimeException;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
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
                    if (separator < 0) {
                        noCache = true;
                    } else {
                        String value = directive.substring(separator + 1).trim();
                        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\""))
                            value = value.substring(1, value.length() - 1);
                        if (maxAge == null)
                            maxAge = value;
                        else if (!maxAge.equals(value))
                            noCache = true;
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
            long age = parseAge(info.headers().allValues("age"));
            if (age == Long.MAX_VALUE)
                return 0;
            long lifetime;
            if (maxAge != null)
                lifetime = deltaSecondsToMillis(maxAge);
            else if (expiresHeader != null)
                lifetime = Math.subtractExact(parseDate(expiresHeader), date);
            else
                return 0;
            if (lifetime <= 0)
                return 0;
            // Subtracting Age from request time also accounts for the time spent awaiting the response.
            long origin = Math.min(date, Math.subtractExact(requestTime, age));
            if (origin >= 0 && lifetime > Long.MAX_VALUE - origin)
                return Long.MAX_VALUE;
            return Math.max(0L, origin + lifetime);
        } catch (DateTimeException | ArithmeticException | NumberFormatException e) {
            return 0;
        }
    }

    /// Returns the largest valid Age header value in milliseconds, or zero when absent.
    private static long parseAge(@Unmodifiable List<String> values) {
        long age = 0L;
        for (String value : values) {
            age = Math.max(age, deltaSecondsToMillis(value));
        }
        return age;
    }

    /// Parses a nonnegative HTTP delta-seconds value in milliseconds, saturating overflow to [Long#MAX_VALUE] (RFC 9111 §1.2.2).
    private static long deltaSecondsToMillis(String value) {
        String trimmed = value.trim();
        if (trimmed.isEmpty() || !trimmed.chars().allMatch(c -> c >= '0' && c <= '9'))
            throw new NumberFormatException(value);
        try {
            long seconds = Long.parseLong(trimmed);
            return seconds > Long.MAX_VALUE / 1000L ? Long.MAX_VALUE : seconds * 1000L;
        } catch (NumberFormatException e) {
            // All characters are ASCII digits, so parsing failed only because the value exceeds Long.MAX_VALUE.
            return Long.MAX_VALUE;
        }
    }

    /// Converts an RFC 1123 date to epoch milliseconds.
    private static long parseDate(String value) {
        return ZonedDateTime.parse(value.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli();
    }
}
