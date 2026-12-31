// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.pack.resourcepack;

import org.jackhuang.hmcl.addon.pack.PackMcMeta;
import org.jackhuang.hmcl.addon.update.AddonUpdateConditions;
import org.jackhuang.hmcl.image.ImageLoader;
import org.jackhuang.hmcl.util.io.CompressingUtils;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// A resource pack stored in a ZIP archive.
final class ResourcePackZipFile extends ResourcePackFile {

    /// Reads `pack.mcmeta` from the archive root, retaining the pack without metadata if loading fails.
    public static ResourcePackZipFile load(ResourcePackManager manager, Path path) {
        @Nullable PackMcMeta meta = null;
        try (var zipFileTree = CompressingUtils.openZipTree(path)) {
            meta = PackMcMeta.fromNonNullJson(zipFileTree.readTextEntry("/pack.mcmeta"));
        } catch (Exception e) {
            LOG.warning("Failed to parse resource pack meta", e);
        }

        return new ResourcePackZipFile(manager, path, meta != null ? meta.pack() : null);
    }

    /// Creates a pack backed by the given ZIP archive.
    ///
    /// @param info the parsed pack metadata, or `null` if unavailable
    private ResourcePackZipFile(ResourcePackManager manager, Path path, PackMcMeta.@Nullable PackInfo info) {
        super(manager, path, info);
    }

    /// Loads `pack.png` from the root of the resource pack archive.
    @Override
    public <I> @Nullable I loadIcon(ImageLoader<I> loader, int requestedWidth, int requestedHeight,
                                    boolean preserveRatio, boolean smooth) {
        return loadIconFromArchive("pack.png", loader, requestedWidth, requestedHeight, preserveRatio, smooth);
    }

    /// Allows update checks without additional pack-specific restrictions.
    @Override
    protected AddonUpdateConditions getTargetVersionRestrictions() {
        return new AddonUpdateConditions();
    }

    /// Updates references to the old archive name in the instance's resource pack options.
    @Override
    public void onUpdated(String newFileNameWithExt) {
        super.onUpdated(newFileNameWithExt);
        manager.updateOptions(getFileNameWithExtension(), newFileNameWithExt);
    }
}

