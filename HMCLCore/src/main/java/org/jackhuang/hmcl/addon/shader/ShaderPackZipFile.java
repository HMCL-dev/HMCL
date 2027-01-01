// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.shader;

import org.jackhuang.hmcl.addon.update.AddonUpdateConditions;
import org.jackhuang.hmcl.image.ImageLoader;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;

/// A shader pack stored in a ZIP archive.
@NotNullByDefault
final class ShaderPackZipFile extends ShaderPackFile {

    /// Creates a pack backed by the given ZIP archive.
    ShaderPackZipFile(ShaderPackManager manager, Path file, Layout layout) {
        super(manager, file, layout);
    }

    /// Loads `pack.png` from the archive root for Aperture or the detected `shaders` directory otherwise.
    @Override
    public <I> @Nullable I loadIcon(ImageLoader<I> loader, int requestedWidth, int requestedHeight,
                                    boolean preserveRatio, boolean smooth) {
        return loadIconFromArchive(layout.iconPath(), loader, requestedWidth, requestedHeight, preserveRatio, smooth);
    }

    /// Requires a repository tag matching one of the loaders inferred from the archive.
    @Override
    protected AddonUpdateConditions getTargetVersionRestrictions() {
        return new AddonUpdateConditions(version -> version.loaders().stream()
                .anyMatch(loader -> loader.type() instanceof ShaderLoaderType type
                        && getPossibleLoaders().contains(type)));
    }
}
