// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download;

import com.google.gson.annotations.SerializedName;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.Lang;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.io.UrlResponseInfo.CacheSnapshot;
import org.jetbrains.annotations.Contract;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.file.Path;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/// Tracks HTTP validators for one directory. Callers must hold the directory's
/// index file lock when updating the index.
@NotNullByDefault
final class ETagIndex extends CacheIndex {
    /// The last complete snapshot, keyed by fragment-free URLs.
    private volatile @Unmodifiable Map<WebURL, Entry> entries = Map.of();

    /// Creates an empty index backed by the given file.
    ETagIndex(Path file) {
        super(file);
    }

    /// Older indexes may refer to transcoded text. Refresh those entries before reusing their bytes.
    @Nullable Entry get(WebURL url) {
        @Nullable Entry entry = entries.get(url);
        return entry != null && entry.contentType != null ? entry : null;
    }

    /// Updates or removes the observed entry unless a concurrent writer has replaced it.
    boolean replace(WebURL url, Entry observed, @Nullable Entry replacement) throws IOException {
        reload();
        if (!observed.equals(entries.get(url)))
            return false;
        var updated = new HashMap<>(entries);
        if (replacement == null)
            updated.remove(url);
        else
            updated.put(url, replacement);
        save(updated);
        return true;
    }

    /// Merges a response and returns the displaced hash only if no saved URL uses it.
    /// Only a matching request snapshot allows a rollback over a verified newer response.
    @Nullable String put(WebURL url, Entry entry, @Nullable CacheSnapshot observed, Predicate<String> isCached) throws IOException {
        reload();
        @Nullable Entry old = entries.get(url);
        if (old != null && old.contentType != null && old.shouldKeep(entry, observed) && isCached.test(old.hash))
            return null;

        var updated = new HashMap<>(entries);
        updated.put(url, entry);
        save(updated);
        if (old == null || old.hash.equalsIgnoreCase(entry.hash))
            return null;
        return updated.values().stream().anyMatch(item -> old.hash.equalsIgnoreCase(item.hash)) ? null : old.hash;
    }

    /// Exposes changes to readers only after publication succeeds.
    private void save(Map<WebURL, Entry> updated) throws IOException {
        write("eTag", updated.values());
        entries = Collections.unmodifiableMap(updated);
    }

    /// Merges entries that differ only in their URL fragment.
    @Override
    void read(String json) {
        @Nullable Snapshot snapshot = JsonUtils.fromJson(json, Snapshot.class);
        var parsed = new HashMap<WebURL, Entry>();
        if (snapshot != null && snapshot.eTag != null) {
            for (@Nullable Entry item : snapshot.eTag) {
                if (item == null || item.url == null || !DigestUtils.isSha1Digest(item.hash))
                    continue;
                @Nullable WebURL url = WebURL.tryParse(item.url);
                if (url != null)
                    parsed.merge(CacheRepository.remoteCacheKey(url), item, (old, next) -> next.isNewerThan(old) ? next : old);
            }
        }
        entries = Collections.unmodifiableMap(parsed);
    }

    /// HTTP entries from disk. Older files may contain incomplete records.
    @NotNullByDefault
    private record Snapshot(@Nullable Collection<@Nullable Entry> eTag) {
    }

    /// Matches an RFC 9110 strong entity-tag (`DQUOTE *etagc DQUOTE`).
    private static final Pattern STRONG_ETAG_PATTERN = Pattern.compile("\"[\\x21\\x23-\\x7E\\x80-\\xFF]*\"");

    /// Returns whether `eTag` is a strong entity-tag as defined by RFC 9110.
    @Contract(value = "null -> false", pure = true)
    static boolean isStrongETag(@Nullable String eTag) {
        return eTag != null && STRONG_ETAG_PATTERN.matcher(eTag).matches();
    }

    /// Returns whether `value` is a single strong or weak entity-tag, excluding wildcards and tag lists.
    @Contract(value = "null -> false", pure = true)
    static boolean isEntityTag(@Nullable String value) {
        return value != null && isStrongETag(value.startsWith("W/") ? value.substring(2) : value);
    }

    /// HTTP metadata associated with a content-addressed file.
    ///
    /// @param url cache key without a fragment
    /// @param eTag server validator, if available
    /// @param hash SHA-1 of the stored bytes
    /// @param localLastModified modification time of the cached copy in epoch milliseconds
    /// @param remoteLastModified server modification date, if available
    /// @param expires expiration time in epoch milliseconds, or zero for immediate revalidation
    /// @param contentType response Content-Type, empty when absent and `null` for legacy entries
    /// @param cacheControl combined Cache-Control fields, empty if absent and `null` for legacy entries
    /// @param expiresHeader original Expires field, independent of any max-age override
    @NotNullByDefault
    record Entry(String url, @Nullable String eTag, String hash, @SerializedName("local") long localLastModified,
                 @SerializedName("remote") @Nullable String remoteLastModified, long expires, @Nullable String contentType,
                 @Nullable String cacheControl, @Nullable String expiresHeader) implements CacheSnapshot {
        /// Discards malformed entity-tags so they are never sent in conditional requests.
        Entry {
            if (!isEntityTag(eTag))
                eTag = null;
        }

        /// Uses the ETag in preference to a modification date.
        @Override
        public @Unmodifiable Map<String, String> validators() {
            if (eTag != null)
                return Map.of("if-none-match", eTag);
            if (remoteLastModified != null && modificationTime() != null)
                return Map.of("if-modified-since", remoteLastModified);
            return Map.of();
        }

        /// A competing refresh wins unless the incoming response is demonstrably newer.
        /// Without a request snapshot only a known newer server date prevents replacement.
        private boolean shouldKeep(Entry incoming, @Nullable CacheSnapshot observed) {
            if (observed == null)
                return isNewerThan(incoming);
            return !equals(observed) && !incoming.isNewerThan(this);
        }

        /// Returns whether both server dates are known and this response is newer.
        boolean isNewerThan(Entry other) {
            @Nullable ZonedDateTime time = modificationTime();
            @Nullable ZonedDateTime otherTime = other.modificationTime();
            return time != null && otherTime != null && time.isAfter(otherTime);
        }

        /// Returns the parsed server timestamp, or `null` when unavailable.
        private @Nullable ZonedDateTime modificationTime() {
            return remoteLastModified == null ? null : Lang.ignoringException(
                    () -> ZonedDateTime.parse(remoteLastModified, DateTimeFormatter.RFC_1123_DATE_TIME), null);
        }
    }
}
