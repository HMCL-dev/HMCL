// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download;

import com.google.gson.JsonSyntaxException;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Records library variants for a single cache directory. Writers must hold
/// the directory's index file lock when adding entries or checking references.
@NotNullByDefault
final class LibraryIndex {
    /// Persistent library mappings.
    private final Path file;
    /// Identity and timestamp of the last index read or written.
    private @Nullable CacheRepository.IndexVersion version;
    /// Library variants available to local lookups.
    private final Set<Entry> entries = new HashSet<>();

    /// Creates an empty index backed by the given file.
    LibraryIndex(Path file) {
        this.file = file;
    }

    /// Returns whether the snapshot needs to be checked under the directory lock.
    synchronized boolean needsRefresh() {
        return CacheRepository.needsRefresh(file, version);
    }

    /// Refreshes the snapshot if it is readable.
    synchronized void load() {
        try {
            reload();
        } catch (Exception e) {
            LOG.warning("Unable to read " + file, e);
        }
    }

    /// Returns whether any variant of the library has been indexed.
    synchronized boolean contains(String name) {
        return entries.stream().anyMatch(entry -> name.equals(entry.name));
    }

    /// Returns a snapshot of Forge checksums for verification outside the index lock.
    synchronized @Unmodifiable List<String> forgeHashes(String name) {
        return entries.stream()
                .filter(entry -> name.equals(entry.name) && "forge".equalsIgnoreCase(entry.type))
                .map(Entry::hash)
                .toList();
    }

    /// Checks the latest persisted mappings before an HTTP response is reclaimed.
    synchronized boolean references(String hash) throws IOException {
        try {
            reload();
        } catch (JsonSyntaxException e) {
            // An unreadable index cannot establish that the file is unused.
            return true;
        }
        return entries.stream().anyMatch(entry -> hash.equalsIgnoreCase(entry.hash));
    }

    /// Merges a verified library into the index. The cached file remains usable
    /// if the updated index cannot be saved.
    synchronized void add(String name, String hash, boolean forge) {
        try {
            try {
                reload();
            } catch (JsonSyntaxException e) {
                LOG.warning("Rebuilding invalid library index " + file, e);
            }
            write(new Entry(name, hash, forge ? "forge" : "jar"));
            version = CacheRepository.indexVersion(file);
        } catch (IOException e) {
            LOG.warning("Unable to update " + file, e);
        }
    }

    /// Rolls back a new mapping if the index cannot be replaced, so a later scan can retry.
    private void write(Entry added) throws IOException {
        boolean inserted = entries.add(added);
        try {
            FileUtils.replaceFile(file, temp -> {
                try (var writer = Files.newBufferedWriter(temp)) {
                    CacheRepository.writeIndex(writer, new Snapshot(UUID.randomUUID().toString(), entries));
                }
            });
        } catch (IOException | RuntimeException e) {
            if (inserted)
                entries.remove(added);
            throw e;
        }
    }

    /// Refreshes the mappings after another repository has replaced the index.
    private void reload() throws IOException {
        @Nullable var current = CacheRepository.indexVersion(file);
        if (Objects.equals(version, current))
            return;
        if (current == null) {
            entries.clear();
            version = null;
            return;
        }

        @Nullable Snapshot snapshot = CacheRepository.readIndexFile(file, Snapshot.class);
        entries.clear();
        if (snapshot != null && snapshot.libraries != null) {
            for (@Nullable Entry entry : snapshot.libraries) {
                if (entry != null && entry.name != null && entry.type != null && DigestUtils.isSha1Digest(entry.hash))
                    entries.add(entry);
            }
        }
        version = current;
    }

    /// Serialized library index.
    ///
    /// @param revision publication identifier, absent in legacy files
    /// @param libraries library variants, possibly incomplete when read from disk
    @NotNullByDefault
    private record Snapshot(@Nullable String revision, @Nullable Set<@Nullable Entry> libraries) {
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
