// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download;

import com.google.gson.annotations.SerializedName;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.download.CacheRepository.CachePolicy;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.Lang;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.io.UrlResponseInfo;
import org.jackhuang.hmcl.util.io.UrlResponseInfo.CacheSnapshot;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.file.Path;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Predicate;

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
        // An eviction invalidates outstanding requests that observed the removed entry.
        if (old == null && observed != null && observed.hash() != null)
            return null;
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
    ///
    /// @param eTag saved responses, possibly missing or incomplete
    @NotNullByDefault
    private record Snapshot(@Nullable Collection<@Nullable Entry> eTag) {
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
    /// @param cacheControl combined Cache-Control fields, empty if absent or null if unknown
    /// @param expiresHeader original Expires field, independent of any max-age override
    /// @param vary whether request fields must be checked before reuse
    @NotNullByDefault
    record Entry(String url, @Nullable String eTag, String hash, @SerializedName("local") long localLastModified,
                 @SerializedName("remote") @Nullable String remoteLastModified, long expires, @Nullable String contentType,
                 @Nullable String cacheControl, @Nullable String expiresHeader, boolean vary) implements CacheSnapshot {
        /// Discards malformed tags and requires validation when the request fields selected by Vary are unknown.
        Entry {
            if (!UrlResponseInfo.isEntityTag(eTag))
                eTag = null;
            if (vary)
                expires = 0L;
        }

        /// A 304 that omits Vary retains the stored restriction.
        static boolean varies(UrlResponseInfo info, boolean previous) {
            @Unmodifiable List<String> fields = info.headers().allValues("vary");
            return fields.isEmpty() ? previous : fields.stream().anyMatch(StringUtils::isNotBlank);
        }

        /// A modification date alone cannot distinguish variants with the same timestamp.
        @Override
        public @Unmodifiable Map<String, String> validators() {
            if (eTag != null)
                return Map.of("if-none-match", eTag);
            if (!vary && remoteLastModified != null && modificationTime() != null)
                return Map.of("if-modified-since", remoteLastModified);
            return Map.of();
        }

        /// Merges a 304 with this snapshot. Returns this entry for one-time reuse without
        /// refresh, or null for eviction. A conflicting validator requires a full response.
        @Nullable Entry revalidated(UrlResponseInfo info) throws IOException {
            boolean newVary = varies(info, vary);
            if (newVary && eTag == null)
                throw new IOException("Cannot validate a varying response by modification time alone");
            @Nullable String tag = info.singleValue("etag");
            @Nullable String modified = info.singleValue("last-modified");
            if ((!info.headers().allValues("etag").isEmpty() && !UrlResponseInfo.isEntityTag(tag))
                    || info.headers().allValues("last-modified").size() > 1)
                throw new IOException("Invalid validators in a 304 response");
            boolean refresh = matchesValidator(tag, modified);

            @Unmodifiable List<String> controls = info.headers().allValues("cache-control");
            @Nullable String control = controls.isEmpty() ? cacheControl : String.join(",", controls);
            // Legacy entries lack the original policy, which may have required validation.
            @Nullable String newExpiresHeader = control == null || info.headers().allValues("expires").isEmpty()
                    ? expiresHeader : info.singleValue("expires");
            long newExpires = expires;
            if (control != null) {
                CachePolicy policy = CachePolicy.parse(info, control, newExpiresHeader);
                if (policy.noStore())
                    return null;
                // Avoid rewriting the index solely to zero an already expired timestamp.
                if (policy.expires() != 0L || expires > info.requestTimeMillis())
                    newExpires = policy.expires();
            }
            if (!refresh)
                return this;
            @Nullable String type = info.singleValue("content-type");
            return new Entry(url, tag != null ? tag : eTag, hash, localLastModified,
                    modified != null ? modified : remoteLastModified, newExpires,
                    type != null ? type : contentType, control, newExpiresHeader, newVary);
        }

        /// Returns whether a 304 identifies this entry for refresh (RFC 9111 §4.3.4).
        /// A weak comparison can allow reuse even when a new strong tag cannot be adopted.
        ///
        /// @throws IOException if the response contradicts the cached validators
        private boolean matchesValidator(@Nullable String tag, @Nullable String modified) throws IOException {
            boolean strong = UrlResponseInfo.isStrongETag(tag);
            if (strong && tag.equals(eTag))
                return true;
            boolean hasTags = tag != null && eTag != null;
            if (hasTags && !weakETag(tag).equals(weakETag(eTag)))
                throw new IOException("ETag changed in a 304 response");
            if (modified != null && StringUtils.isNotBlank(remoteLastModified) && !modified.equals(remoteLastModified))
                throw new IOException("Last-Modified changed in a 304 response");
            return !strong && (hasTags || (modified != null && modified.equals(remoteLastModified)));
        }

        /// Normalizes an entity tag for weak comparison by trimming and dropping a leading `W/` (RFC 9110 §8.8.3.2).
        private static String weakETag(String eTag) {
            String trimmed = eTag.trim();
            return trimmed.startsWith("W/") ? trimmed.substring(2) : trimmed;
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
