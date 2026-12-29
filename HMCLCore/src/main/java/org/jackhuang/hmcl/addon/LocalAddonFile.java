// SPDX-FileCopyrightText: Copyright (C) 2025 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon;

import org.jackhuang.hmcl.addon.mod.LocalModFile;
import org.jackhuang.hmcl.addon.mod.ModLoaderType;
import org.jackhuang.hmcl.addon.repository.CurseForgeRemoteAddonRepository.FileListQuery;
import org.jackhuang.hmcl.addon.update.AddonUpdate;
import org.jackhuang.hmcl.addon.update.AddonUpdateConditions;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.util.Pair;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.function.ExceptionalFunction;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/// @param <T> this type of addon
public abstract class LocalAddonFile<T extends LocalAddonFile<T>> implements Comparable<T> {

    protected LocalAddonFile() {
    }

    public abstract Path getFile();

    /// Without extension
    public abstract String getFileName();

    public boolean isDisabled() {
        return FileUtils.getName(getFile()).endsWith(LocalAddonManager.DISABLED_EXTENSION);
    }

    public abstract void markDisabled() throws IOException;

    public abstract void setOld(boolean old) throws IOException;

    public abstract boolean keepOldFiles();

    public abstract void delete() throws IOException;

    /// @return the update target version restrictions for this addon file, or null if not upgradable.
    @Nullable
    public AddonUpdateConditions getTargetVersionRestrictions() {
        return null;
    }

    /// @return A pair of addon update info, the first for all versions and the second for release versions only (might be null).
    @Nullable
    public Pair<AddonUpdate, @Nullable AddonUpdate> checkUpdates(DownloadProvider downloadProvider, String gameVersion, RemoteAddon.Source source) throws IOException {
        return checkUpdates(downloadProvider, gameVersion, source, Map.of(), FileListQuery::fetch);
    }

    /// Checks for updates using previously matched versions and a CurseForge file list provider.
    /// An empty optional denotes a known miss. A missing path triggers an individual lookup.
    ///
    /// @return the newest matching update and an optional release update, or null if no update is available
    /// @throws IOException if a repository query fails
    public @Nullable Pair<AddonUpdate, @Nullable AddonUpdate> checkUpdates(
            DownloadProvider downloadProvider, String gameVersion, RemoteAddon.Source source,
            Map<Path, Optional<RemoteAddon.Version>> currentVersions,
            ExceptionalFunction<FileListQuery, Stream<RemoteAddon.Version>, IOException> curseForgeFiles) throws IOException {
        @Nullable AddonUpdateConditions restrictions = getTargetVersionRestrictions();
        if (restrictions == null || !source.getRepository().isAvailable()) return null;

        RemoteAddonRepository repo = source.getRepository();
        Path file = getFile();
        Optional<RemoteAddon.Version> currentVersion = currentVersions.containsKey(file)
                ? currentVersions.get(file) : repo.getRemoteVersionByLocalFile(file);
        if (currentVersion.isEmpty()) return null;
        var current = currentVersion.orElseThrow();

        var stream = source == RemoteAddon.Source.CURSEFORGE
                ? curseForgeFiles.apply(new FileListQuery(current.projectId(), gameVersion,
                        this instanceof LocalModFile mod ? mod.getModLoaderType() : ModLoaderType.UNKNOWN))
                : repo.getRemoteVersionsById(downloadProvider, current.projectId(), gameVersion);
        if (current.gameVersions().contains(gameVersion)) // Otherwise it means we are upgrading from another game version
            stream = stream.filter(version -> version.datePublished().isAfter(current.datePublished()));
        for (var p : restrictions.restrictions())
            stream = stream.filter(p);

        @Unmodifiable List<RemoteAddon.Version> remoteVersions = stream.sorted(Comparator.comparing(RemoteAddon.Version::datePublished).reversed()).toList();
        if (remoteVersions.isEmpty()) return null;
        @Nullable RemoteAddon.Version release = remoteVersions.stream()
                .filter(v -> v.versionType() == RemoteAddon.VersionType.Release)
                .findFirst().orElse(null);

        return Pair.pair(
                new AddonUpdate(this, current, remoteVersions.get(0)), // All channels
                release != null ? new AddonUpdate(this, current, release) : null // Release channel
        );
    }

    public void onUpdated(String newFileNameWithExt) {
    }

    @Override
    public int compareTo(@NotNull T o) {
        return getFileName().compareToIgnoreCase(o.getFileName());
    }

    @NotNullByDefault
    public record Description(@Unmodifiable List<Part> parts) {

        public Description {
            parts = List.copyOf(parts);
        }

        public Description(String text) {
            this(List.of(new Part(text, "black")));
        }

        @Override
        public String toString() {
            StringBuilder builder = new StringBuilder();
            for (Part part : parts) {
                builder.append(part.text);
            }
            return builder.toString();
        }

        public String toStringSingleLine() {
            return toString().lines().map(String::trim).filter(StringUtils::isNotBlank).collect(Collectors.joining(" | "));
        }

        public record Part(String text, String color) {

            public Part {
                Objects.requireNonNull(text);
                Objects.requireNonNull(color);
            }

            public Part(String text) {
                this(text, "");
            }
        }
    }
}
