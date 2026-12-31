// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download;

import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Records library variants for a single cache directory. Writers must hold
/// the directory's index file lock when adding entries or checking references.
@NotNullByDefault
final class LibraryIndex extends CacheIndex {
    /// The last complete set of library variants.
    private volatile @Unmodifiable Set<Entry> entries = Set.of();

    /// Creates an empty index backed by the given file.
    LibraryIndex(Path file) {
        super(file);
    }

    /// Returns whether any variant of the library has been indexed.
    boolean contains(String name) {
        return entries.stream().anyMatch(entry -> name.equals(entry.name));
    }

    /// Returns a snapshot of Forge checksums for verification outside the index lock.
    @Unmodifiable List<String> forgeHashes(String name) {
        return entries.stream()
                .filter(entry -> name.equals(entry.name) && "forge".equalsIgnoreCase(entry.type))
                .map(Entry::hash)
                .toList();
    }

    /// Checks the latest persisted mappings before an HTTP response is reclaimed.
    boolean references(String hash) throws IOException {
        // An unreadable index cannot establish that the file is unused.
        return !reload() || entries.stream().anyMatch(entry -> hash.equalsIgnoreCase(entry.hash));
    }

    /// Merges a verified library into the index. The cached file remains usable
    /// if the updated index cannot be saved.
    void add(String name, String hash, boolean forge) {
        try {
            reload();
            var updated = new HashSet<>(entries);
            if (updated.add(new Entry(name, hash, forge ? "forge" : "jar"))) {
                write("libraries", updated);
                entries = Collections.unmodifiableSet(updated);
            }
        } catch (IOException e) {
            LOG.warning("Unable to update " + file, e);
        }
    }

    /// Discards incomplete records from older indexes.
    @Override
    void read(String json) {
        @Nullable Snapshot snapshot = JsonUtils.fromJson(json, Snapshot.class);
        var parsed = new HashSet<Entry>();
        if (snapshot != null && snapshot.libraries != null) {
            for (@Nullable Entry entry : snapshot.libraries) {
                if (entry != null && entry.name != null && entry.type != null && DigestUtils.isSha1Digest(entry.hash))
                    parsed.add(entry);
            }
        }
        entries = Collections.unmodifiableSet(parsed);
    }

    /// Library variants from disk, including potentially incomplete records.
    @NotNullByDefault
    private record Snapshot(@Nullable Set<@Nullable Entry> libraries) {
    }

    /// Identifies a library variant.
    ///
    /// @param name library coordinates
    /// @param hash SHA-1 of the library file
    /// @param type library source, either `jar` or `forge`
    @NotNullByDefault
    private record Entry(String name, String hash, String type) {
    }
}
