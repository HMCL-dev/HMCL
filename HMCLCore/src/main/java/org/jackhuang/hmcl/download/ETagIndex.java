// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download;

import com.google.gson.JsonSyntaxException;
import com.google.gson.annotations.SerializedName;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.Lang;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Predicate;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Tracks HTTP validators for one directory. Callers must hold the directory's
/// index file lock when publishing entries or saving pending removals.
@NotNullByDefault
final class ETagIndex {
    /// Persistent HTTP metadata for this directory.
    private final Path file;
    /// File identity and timestamp corresponding to the last loaded or saved index.
    private @Nullable BasicFileAttributes attributes;
    /// Valid entries keyed by fragment-free URLs.
    private Map<WebURL, Entry> entries = new HashMap<>();
    /// Versions removed locally but not yet removed from disk.
    private final Map<WebURL, Entry> removed = new HashMap<>();

    /// Creates an empty index backed by the given file.
    ETagIndex(Path file) {
        this.file = file;
    }

    /// Checks whether the on-disk snapshot needs to be read under the index lock.
    synchronized boolean hasChanged() {
        try {
            return CacheRepository.indexChanged(attributes, CacheRepository.indexAttributes(file));
        } catch (IOException e) {
            // Retry under the lock if the file was being replaced.
            return true;
        }
    }

    /// Loads the latest snapshot if it is readable.
    synchronized void load() {
        try {
            reload();
        } catch (Exception e) {
            LOG.warning("Unable to read " + file, e);
        }
    }

    /// Older indexes may refer to transcoded text. Refresh those entries before reusing their bytes.
    synchronized @Nullable Entry get(WebURL url) {
        @Nullable Entry entry = entries.get(url);
        return entry != null && entry.contentType != null ? entry : null;
    }

    /// Queues removal of only the observed version of this URL.
    synchronized void remove(WebURL url) {
        @Nullable Entry old = entries.remove(url);
        if (old != null)
            removed.put(url, old);
    }

    /// Returns the conditional request headers for the currently indexed version.
    @Unmodifiable Map<String, String> validators(WebURL url) {
        @Nullable Entry entry = get(url);
        return entry == null ? Map.of() : entry.validators();
    }

    /// Merges a response and returns the displaced hash only if no saved URL uses it.
    /// Only a matching request snapshot allows a rollback over a verified newer response.
    synchronized @Nullable String put(WebURL url, Entry entry, @Nullable @Unmodifiable Map<String, String> validators,
                                      Predicate<String> isCached) throws IOException {
        reload();
        @Nullable Entry old = entries.get(url);
        if (old != null && old.contentType != null && old.shouldKeep(entry, validators) && isCached.test(old.hash)) {
            if (!removed.isEmpty())
                write();
            return null;
        }

        entries.put(url, entry);
        try {
            write();
        } catch (IOException | RuntimeException e) {
            if (old == null)
                entries.remove(url);
            else
                entries.put(url, old);
            throw e;
        }
        if (old == null || old.hash.equalsIgnoreCase(entry.hash))
            return null;
        return entries.values().stream().anyMatch(item -> old.hash.equalsIgnoreCase(item.hash)) ? null : old.hash;
    }

    /// Persists pending removals without overwriting other writers' updates.
    synchronized void save() throws IOException {
        reload();
        write();
    }

    /// Reads a changed index and applies removals only to matching versions.
    synchronized void reload() throws IOException {
        @Nullable BasicFileAttributes current = CacheRepository.indexAttributes(file);
        if (!CacheRepository.indexChanged(attributes, current))
            return;
        if (current == null) {
            entries.clear();
            removed.clear();
            attributes = null;
            return;
        }

        @Nullable Snapshot snapshot;
        try {
            snapshot = CacheRepository.readIndexFile(file, Snapshot.class);
        } catch (JsonSyntaxException e) {
            LOG.warning("Unable to parse " + file, e);
            return;
        }
        var loaded = new HashMap<WebURL, Entry>();
        if (snapshot != null && snapshot.eTag != null) {
            for (@Nullable Entry item : snapshot.eTag) {
                if (item == null || item.url == null || !DigestUtils.isSha1Digest(item.hash))
                    continue;
                @Nullable WebURL url = WebURL.tryParse(item.url);
                if (url != null)
                    loaded.merge(CacheRepository.remoteCacheKey(url), item, (old, next) -> next.isNewerThan(old) ? next : old);
            }
        }
        if (loaded.isEmpty())
            removed.clear();
        removed.forEach(loaded::remove);
        entries = loaded;
        attributes = current;
    }

    /// Replaces the on-disk index only after its JSON has been flushed to storage.
    private void write() throws IOException {
        FileUtils.replaceFile(file, temp -> {
            try (FileChannel output = FileChannel.open(temp, StandardOpenOption.WRITE);
                 var writer = new BufferedWriter(Channels.newWriter(output, UTF_8))) {
                CacheRepository.writeIndex(writer, new Snapshot(entries.values()));
                writer.flush();
                output.force(true);
            }
        });
        attributes = Files.readAttributes(file, BasicFileAttributes.class);
        removed.clear();
    }

    /// Serialized HTTP index.
    ///
    /// @param eTag validators, possibly incomplete when read from disk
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
    @NotNullByDefault
    record Entry(String url, @Nullable String eTag, String hash, @SerializedName("local") long localLastModified,
                 @SerializedName("remote") @Nullable String remoteLastModified, long expires, @Nullable String contentType) {
        /// Returns the conditional request headers identifying this response.
        @Unmodifiable Map<String, String> validators() {
            if (!StringUtils.isBlank(eTag))
                return Map.of("if-none-match", eTag);
            if (!StringUtils.isBlank(remoteLastModified))
                return Map.of("if-modified-since", remoteLastModified);
            return Map.of();
        }

        /// A competing refresh wins unless the incoming response is demonstrably newer.
        /// Without a request snapshot only a known newer server date prevents replacement.
        private boolean shouldKeep(Entry incoming, @Nullable @Unmodifiable Map<String, String> observed) {
            if (observed == null)
                return isNewerThan(incoming);
            return !validators().equals(observed) && !incoming.isNewerThan(this);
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
