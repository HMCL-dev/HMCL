// SPDX-FileCopyrightText: Copyright (C) 2025 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon;

import org.jackhuang.hmcl.addon.mod.LocalModFile;
import org.jackhuang.hmcl.addon.mod.ModLoaderType;
import org.jackhuang.hmcl.addon.repository.CurseForgeRemoteAddonRepository.FileListQuery;
import org.jackhuang.hmcl.addon.update.AddonUpdate;
import org.jackhuang.hmcl.addon.update.AddonUpdateConditions;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.image.ImageLoader;
import org.jackhuang.hmcl.util.Pair;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.function.ExceptionalFunction;
import org.jackhuang.hmcl.util.io.CompressingUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// A local addon stored as an archive or a directory.
///
/// @param <T> this type of addon
public abstract class LocalAddonFile<T extends LocalAddonFile<T>> implements Comparable<T> {

    protected LocalAddonFile() {
    }

    public abstract Path getFile();

    /// Returns the display name of this addon.
    ///
    /// @implSpec The default implementation returns [#getFileName()].
    public String getName() {
        return getFileName();
    }

    /// Returns the file name without its extension.
    public abstract String getFileName();

    public boolean isDisabled() {
        return FileUtils.getName(getFile()).endsWith(LocalAddonManager.DISABLED_EXTENSION);
    }

    public abstract void markDisabled() throws IOException;

    public abstract void setOld(boolean old) throws IOException;

    public abstract boolean keepOldFiles();

    /// Deletes this addon's current file or directory if it exists.
    /// This operation does not remove the addon from its manager's list.
    ///
    /// @implSpec The default implementation calls [Files#deleteIfExists(Path)].
    /// Directory addons may override this method to remove their contents.
    /// @throws IOException if deletion fails
    public void delete() throws IOException {
        Files.deleteIfExists(getFile());
    }

    /// Loads the icon with a requested size of 64 by 64 pixels.
    /// Requests aspect ratio preservation and smooth scaling.
    ///
    /// @return the decoded icon, or `null` if it is missing or cannot be loaded
    /// @see #loadIcon(ImageLoader, int, int, boolean, boolean)
    public <I> @Nullable I loadIcon(ImageLoader<I> loader) {
        return loadIcon(loader, 64, 64, true, true);
    }

    /// Loads this addon's icon synchronously with the supplied decoder.
    /// The decoder determines the actual dimensions and filtering.
    ///
    /// @param <I> the decoded image type
    /// @param loader the image decoder
    /// @param requestedWidth the requested width in pixels, or zero for no explicit width
    /// @param requestedHeight the requested height in pixels, or zero for no explicit height
    /// @param preserveRatio whether to request scaling that preserves the aspect ratio
    /// @param smooth whether to request higher-quality filtering
    /// @return the decoded icon, or `null` if it is missing or loading fails
    public abstract <I> @Nullable I loadIcon(ImageLoader<I> loader, int requestedWidth, int requestedHeight,
                                             boolean preserveRatio, boolean smooth);

    /// Loads an icon from a ZIP entry using its final path component as the decoder's file name.
    /// Closes the entry stream and archive before returning, including on failure.
    ///
    /// @param entryName the icon path within the archive
    /// @return the decoded icon, or `null` if the entry is missing or loading fails
    /// @see #loadIcon(ImageLoader, int, int, boolean, boolean)
    protected final <I> @Nullable I loadIconFromArchive(String entryName, ImageLoader<I> loader,
                                                        int requestedWidth, int requestedHeight,
                                                        boolean preserveRatio, boolean smooth) {
        Path file = getFile();
        try (var archive = CompressingUtils.openZipTree(file)) {
            @Nullable var entry = archive.getEntry(entryName);
            if (entry == null || entry.isDirectory())
                return null;

            try (var input = archive.getInputStream(entry)) {
                String fileName = entryName.substring(entryName.lastIndexOf('/') + 1);
                return loader.load(input, fileName, requestedWidth, requestedHeight, preserveRatio, smooth);
            }
        } catch (Exception e) {
            LOG.warning("Failed to load addon icon " + entryName + " from " + file, e);
            return null;
        }
    }

    /// @return the update target version restrictions for this addon file, or null if not upgradable.
    @Nullable
    protected AddonUpdateConditions getTargetVersionRestrictions() {
        return null;
    }

    /// Checks the source for updates compatible with the target game version.
    ///
    /// @return the newest matching update and the newest matching release (or `null` if none),
    ///         or `null` if no update is available
    /// @throws IOException if a local file or remote lookup fails with an I/O error
    @Nullable
    public Pair<AddonUpdate, @Nullable AddonUpdate> checkUpdates(DownloadProvider downloadProvider, String gameVersion, RemoteAddon.Source source) throws IOException {
        return checkUpdates(downloadProvider, gameVersion, source, Map.of(), FileListQuery::fetch);
    }

    /// Checks for updates using previously identified files and a supplied CurseForge file lookup.
    /// If the installed version supports the target game version, only later publications qualify.
    ///
    /// @param currentVersions installed versions for this source, with an empty optional for a known
    ///        non-match. A missing path triggers a lookup when the addon supports updates.
    /// @param curseForgeFiles supplies candidate versions for CurseForge queries only
    /// @return the newest matching update and the newest matching release (or `null` if none),
    ///         or `null` if the addon cannot be updated, is unidentified, or has no matching update
    /// @throws IOException if a local file or remote lookup fails with an I/O error
    public @Nullable Pair<AddonUpdate, @Nullable AddonUpdate> checkUpdates(
            DownloadProvider downloadProvider, String gameVersion, RemoteAddon.Source source,
            Map<Path, Optional<RemoteAddon.Version>> currentVersions,
            ExceptionalFunction<FileListQuery, Stream<RemoteAddon.Version>, IOException> curseForgeFiles) throws IOException {
        @Nullable AddonUpdateConditions restrictions = getTargetVersionRestrictions();
        if (restrictions == null) return null;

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
        RemoteAddon.@Nullable Version release = remoteVersions.stream()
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
