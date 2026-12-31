// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.pack.resourcepack;

import org.jackhuang.hmcl.addon.pack.PackMcMeta;
import org.jackhuang.hmcl.image.ImageLoader;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// A resource pack stored in a directory.
final class ResourcePackFolder extends ResourcePackFile {

    /// Reads `pack.mcmeta` from the directory, retaining the pack without metadata if parsing fails.
    static ResourcePackFolder load(ResourcePackManager manager, Path path) {
        PackMcMeta.@Nullable PackInfo info = null;
        try {
            info = PackMcMeta.fromNonNullJsonFile(path.resolve("pack.mcmeta")).pack();
        } catch (IOException | RuntimeException e) {
            LOG.warning("Failed to read resource pack metadata from " + path, e);
        }
        return new ResourcePackFolder(manager, path, info);
    }

    /// Creates a pack backed by the given directory.
    ///
    /// @param info the parsed pack metadata, or `null` if unavailable
    private ResourcePackFolder(ResourcePackManager manager, Path path, PackMcMeta.@Nullable PackInfo info) {
        super(manager, path, info);
    }

    /// Loads `pack.png` from the resource pack directory.
    @Override
    public <I> @Nullable I loadIcon(ImageLoader<I> loader, int requestedWidth, int requestedHeight,
                                    boolean preserveRatio, boolean smooth) {
        Path iconPath = getFile().resolve("pack.png");
        if (!Files.isRegularFile(iconPath))
            return null;

        try {
            return loader.load(iconPath, requestedWidth, requestedHeight, preserveRatio, smooth);
        } catch (Exception e) {
            LOG.warning("Failed to load resource pack icon " + iconPath, e);
            return null;
        }
    }

    /// Recursively deletes the pack directory if it exists.
    /// A failure may leave some of its contents deleted.
    @Override
    public void delete() throws IOException {
        FileUtils.forceDeleteIfExists(getFile());
    }
}
