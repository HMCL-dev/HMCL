// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.pack.resourcepack;

import org.jackhuang.hmcl.addon.LocalAddonFile;
import org.jackhuang.hmcl.addon.pack.PackMcMeta;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.io.CompressingUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jetbrains.annotations.Contract;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// A directory or ZIP resource pack with metadata captured when the pack is loaded.
public sealed abstract class ResourcePackFile extends LocalAddonFile<ResourcePackFile> permits ResourcePackFolder, ResourcePackZipFile {

    /// Loads a recognized pack, retaining it without metadata if reading or parsing the
    /// `pack.mcmeta` file fails.
    ///
    /// @return the loaded pack, or `null` if the path lacks the required structure
    /// @throws IOException if opening or closing a ZIP archive fails
    static @Nullable ResourcePackFile fromFile(ResourcePackManager manager, Path path) throws IOException {
        if (!mightBeResourcePack(path))
            return null;
        return Files.isDirectory(path) ? ResourcePackFolder.load(manager, path) : ResourcePackZipFile.load(manager, path);
    }

    /// Screens candidates without opening archives.
    ///
    /// @return `true` for a directory containing a regular `pack.mcmeta` file or a
    ///         regular file with a case-insensitive `.zip` extension
    /// @see #isFileResourcePack(Path)
    public static boolean mightBeResourcePack(Path file) {
        if (Files.isDirectory(file))
            return Files.isRegularFile(file.resolve("pack.mcmeta"));
        return "zip".equalsIgnoreCase(FileUtils.getExtension(file)) && Files.isRegularFile(file);
    }

    /// Tests whether a directory or ZIP archive contains a file named `pack.mcmeta`
    /// at its root. The contents of that file are not parsed.
    ///
    /// @return `false` if the path fails [#mightBeResourcePack(Path)], the archive
    ///         cannot be opened or the metadata file is absent
    public static boolean isFileResourcePack(Path file) {
        if (!mightBeResourcePack(file))
            return false;
        if (Files.isDirectory(file))
            return true;

        try (var archive = CompressingUtils.openZipFile(file)) {
            return ResourcePackZipFile.getMetadataEntry(archive) != null;
        } catch (IOException e) {
            LOG.warning("Failed to inspect resource pack " + file, e);
            return false;
        }
    }

    /// The instance manager that owns this pack.
    protected final ResourcePackManager manager;
    /// The current path, including any backup suffix.
    protected Path file;
    /// The parsed pack section, or `null` if the metadata could not be read or decoded.
    private final PackMcMeta.@Nullable PackInfo packInfo;
    /// The original name with recognized color codes and any ZIP extension removed.
    protected final String fileName;
    /// The original file name used to identify this pack in the game options.
    protected final String fileNameWithExtension;

    /// The cached compatibility result, or `null` before the first check.
    private @Nullable Compatibility compatibility;

    /// Creates a pack at the given path with the result of reading its metadata.
    ///
    /// @param packInfo the parsed pack section, or `null` if unavailable
    protected ResourcePackFile(ResourcePackManager manager, Path file, PackMcMeta.@Nullable PackInfo packInfo) {
        this.manager = manager;
        this.file = file;
        this.packInfo = packInfo;
        this.fileName = StringUtils.parseColorEscapes(FileUtils.getNameWithoutExtension(file));
        this.fileNameWithExtension = file.getFileName().toString();
    }

    /// Returns the current path, which may change when the pack is backed up or restored.
    @Override
    public Path getFile() {
        return file;
    }

    /// Returns the original display name without the ZIP extension or recognized color codes.
    @Override
    public String getFileName() {
        return fileName;
    }

    /// Returns the original file name used in the game options, excluding any later backup suffix.
    public String getFileNameWithExtension() {
        return fileNameWithExtension;
    }

    /// Returns the compatibility with this instance, caching the result on first use.
    public Compatibility getCompatibility() {
        if (compatibility == null) {
            compatibility = manager.getCompatibility(this);
        }
        return compatibility;
    }

    /// Returns whether [#getCompatibility()] is [Compatibility#COMPATIBLE].
    public boolean isCompatible() {
        return getCompatibility() == Compatibility.COMPATIBLE;
    }

    /// Returns whether the game options list this pack with the expected compatibility status.
    public boolean isEnabled() {
        return manager.isEnabled(this);
    }

    /// Asks the manager to enable or disable the pack in the game options.
    public void setEnabled(boolean enabled) {
        if (enabled) {
            manager.enableResourcePacks(List.of(this));
        } else {
            manager.disableResourcePacks(List.of(this));
        }
    }

    /// Backs up or restores the pack through its manager and updates its current path.
    ///
    /// @throws IOException if the pack cannot be moved
    @Override
    public void setOld(boolean old) throws IOException {
        this.file = manager.setOld(this, old);
    }

    /// Returns `false` so the updater removes the backup after a successful update.
    @Override
    public final boolean keepOldFiles() {
        return false;
    }

    /// Does nothing. Resource pack activation is controlled by the game options.
    @Override
    public void markDisabled() {
    }

    /// Returns the pack section read at load time, or `null` if reading or parsing failed.
    @Contract(pure = true)
    public PackMcMeta.@Nullable PackInfo getPackInfo() {
        return packInfo;
    }

    /// Returns the parsed description, or `null` if pack metadata is unavailable.
    public LocalAddonFile.@Nullable Description getDescription() {
        return packInfo == null ? null : packInfo.description();
    }

    /// The result of comparing the pack's supported formats with the instance's required format.
    public enum Compatibility {
        /// The required format is within the supported range.
        COMPATIBLE,
        /// The minimum supported format exceeds the required format.
        TOO_NEW,
        /// The maximum supported format is below the required format.
        TOO_OLD,
        /// The metadata does not provide a usable format range for this game version.
        INVALID,
        /// The pack metadata could not be read or decoded.
        MISSING_PACK_META,
        /// The required format could not be determined for the game.
        MISSING_GAME_META
    }
}
