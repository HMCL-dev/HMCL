// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.shader;

import org.jackhuang.hmcl.addon.LocalAddonFile;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.io.CompressingUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// A directory or ZIP shader pack with metadata captured when the pack is loaded.
@NotNullByDefault
public sealed abstract class ShaderPackFile extends LocalAddonFile<ShaderPackFile> permits ShaderPackFolder, ShaderPackZipFile {

    /// Loads a pack recognized by [#isFileShaderPack(Path)] without registering it with the manager.
    ///
    /// @return the loaded pack, or `null` if the layout is not recognized
    /// @throws IOException if the archive cannot be opened, traversed or closed
    static @Nullable ShaderPackFile fromFile(ShaderPackManager manager, Path file) throws IOException {
        @Nullable Layout layout = inspect(file);
        if (layout == null)
            return null;
        return Files.isDirectory(file) ? new ShaderPackFolder(manager, file, layout) : new ShaderPackZipFile(manager, file, layout);
    }

    /// Tests whether a directory or a regular file with a case-insensitive `.zip`
    /// extension contains a recognized shader pack.
    ///
    /// Aperture packs have a root `src` directory and a nonblank `api` value in the
    /// root `pack.json`. Otherwise a `shaders` directory identifies a pack even
    /// if its metadata is missing or malformed. This directory must be
    /// at the root of an unpacked pack but may be nested inside an archive.
    ///
    /// @return `false` if the layout is unrecognized or the archive cannot be inspected
    public static boolean isFileShaderPack(Path file) {
        try {
            return inspect(file) != null;
        } catch (IOException e) {
            LOG.warning("Failed to inspect shader pack " + file, e);
            return false;
        }
    }

    /// Information retained after the pack's file system is closed.
    ///
    /// @param possibleLoaders the loaders suggested by the directory layout
    /// @param meta the parsed metadata, or [ShaderPackMeta#EMPTY] if unavailable
    /// @param iconPath the path of the optional icon relative to the pack root
    @NotNullByDefault
    record Layout(@Unmodifiable Set<ShaderLoaderType> possibleLoaders, ShaderPackMeta meta, String iconPath) {
    }

    /// Inspects a pack directory or a ZIP file, closing the archive before returning.
    ///
    /// @return the recognized layout, or `null` if the path is not a shader pack
    /// @throws IOException if opening, traversing or closing the archive fails
    private static @Nullable Layout inspect(Path file) throws IOException {
        if (Files.isDirectory(file))
            return inspectRoot(file, false);
        if (!"zip".equalsIgnoreCase(FileUtils.getExtension(file)) || !Files.isRegularFile(file))
            return null;

        try (var archive = CompressingUtils.createReadOnlyZipFileSystem(file)) {
            return inspectRoot(archive.getPath("/"), true);
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    /// Looks for Aperture metadata first, then for a `shaders` directory.
    ///
    /// @param root the directory or archive root
    /// @param archive whether a nested `shaders` directory is accepted
    /// @return the recognized layout, or `null` if neither layout matches
    /// @throws IOException if the archive traversal cannot be started
    private static @Nullable Layout inspectRoot(Path root, boolean archive) throws IOException {
        if (Files.isDirectory(root.resolve("src"))) {
            ShaderPackMeta meta = ShaderPackMeta.read(root.resolve("pack.json"));
            if (StringUtils.isNotBlank(meta.apertureApiVersion()))
                return new Layout(Set.of(ShaderLoaderType.APERTURE), meta, "pack.png");
        }

        Path shaders = root.resolve("shaders");
        if (!Files.isDirectory(shaders)) {
            if (!archive)
                return null;
            try (var paths = Files.walk(root)) {
                var nested = paths.filter(path -> path.endsWith("shaders") && Files.isDirectory(path)).findFirst();
                if (nested.isEmpty())
                    return null;
                shaders = nested.get();
            }
        }

        ShaderPackMeta meta = ShaderPackMeta.read(shaders.resolve("pack.json"));
        return new Layout(Set.of(ShaderLoaderType.OPTIFINE, ShaderLoaderType.IRIS), meta,
                root.relativize(shaders.resolve("pack.png")).toString());
    }

    /// The manager that owns this pack.
    final ShaderPackManager manager;
    /// The current path, including any backup suffix.
    private Path file;
    /// The original directory name or ZIP file name without its extension.
    private final String fileName;
    /// The original file name with its extension, excluding any later backup suffix.
    private final String fileNameWithExtension;
    /// The layout and metadata identified at load time.
    final Layout layout;

    /// Creates a pack from the layout identified at the given path.
    ShaderPackFile(ShaderPackManager manager, Path file, Layout layout) {
        this.manager = manager;
        this.file = file;
        this.fileName = FileUtils.getNameWithoutExtension(file);
        this.fileNameWithExtension = FileUtils.getName(file);
        this.layout = layout;
    }

    /// Returns the current path, which may change when the pack is backed up or restored.
    @Override
    public Path getFile() {
        return file;
    }

    /// Returns the original directory name or the archive name without the ZIP extension.
    @Override
    public String getFileName() {
        return fileName;
    }

    /// Returns the original file name with its extension, excluding any later backup suffix.
    public String getFileNameWithExtension() {
        return fileNameWithExtension;
    }

    /// Returns the unmodifiable set of candidate loaders inferred from the pack layout.
    /// OptiFine and Iris both use a `shaders` directory. Its presence alone cannot
    /// establish which of the two can run the pack.
    public @Unmodifiable Set<ShaderLoaderType> getPossibleLoaders() {
        return layout.possibleLoaders();
    }

    /// Returns the metadata captured at load time, or [ShaderPackMeta#EMPTY] if unavailable.
    public ShaderPackMeta getMeta() {
        return layout.meta();
    }

    /// Returns the name from the metadata, falling back to [#getFileName()] if absent or blank.
    @Override
    public String getName() {
        @Nullable String name = getMeta().name();
        return name == null || name.isBlank() ? getFileName() : name;
    }

    /// Returns `false`. Shader packs do not use the disabled file suffix.
    @Override
    public boolean isDisabled() {
        return false;
    }

    /// Does nothing. Shader packs are not disabled by renaming their files.
    @Override
    public void markDisabled() {
    }

    /// Returns `false` so a backup need not be kept after a successful replacement.
    @Override
    public boolean keepOldFiles() {
        return false;
    }

    /// Backs up this pack when `old` is `true`, or restores it otherwise.
    /// Updates the current path and the manager's loaded set.
    ///
    /// @throws IOException if the pack cannot be moved
    @Override
    public void setOld(boolean old) throws IOException {
        file = manager.setOld(this, old);
    }

    /// Compares the original names returned by [#getFileName()] case-sensitively.
    @Override
    public int compareTo(ShaderPackFile other) {
        return fileName.compareTo(other.fileName);
    }

    /// Updates shader pack configuration references after this pack is replaced.
    @Override
    public void onUpdated(String newFileNameWithExt) {
        super.onUpdated(newFileNameWithExt);
        manager.updateConfig(this, newFileNameWithExt);
    }
}
