// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.shader;

import org.jackhuang.hmcl.image.ImageLoader;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// A shader pack stored in a directory.
@NotNullByDefault
final class ShaderPackFolder extends ShaderPackFile {

    /// Creates a pack backed by the given directory.
    ShaderPackFolder(ShaderPackManager manager, Path file, Layout layout) {
        super(manager, file, layout);
    }

    /// Loads `pack.png` from the pack root for Aperture or from `shaders` otherwise.
    @Override
    public <I> @Nullable I loadIcon(ImageLoader<I> loader, int requestedWidth, int requestedHeight,
                                    boolean preserveRatio, boolean smooth) {
        Path iconPath = getFile().resolve(layout.iconPath());
        if (!Files.isRegularFile(iconPath))
            return null;

        try {
            return loader.load(iconPath, requestedWidth, requestedHeight, preserveRatio, smooth);
        } catch (Exception e) {
            LOG.warning("Failed to load shader pack icon at " + iconPath, e);
            return null;
        }
    }

    /// Recursively deletes the shader pack directory if it exists.
    /// A failure may leave some of its contents deleted.
    @Override
    public void delete() throws IOException {
        FileUtils.forceDeleteIfExists(getFile());
    }
}
