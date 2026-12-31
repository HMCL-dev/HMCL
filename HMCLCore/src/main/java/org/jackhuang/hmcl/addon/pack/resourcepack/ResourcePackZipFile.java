// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.pack.resourcepack;

import kala.compress.archivers.zip.ZipArchiveEntry;
import kala.compress.archivers.zip.ZipArchiveReader;
import org.jackhuang.hmcl.addon.pack.PackMcMeta;
import org.jackhuang.hmcl.addon.update.AddonUpdateConditions;
import org.jackhuang.hmcl.image.ImageLoader;
import org.jackhuang.hmcl.util.io.CompressingUtils;
import org.jackhuang.hmcl.util.io.IOUtils;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// A resource pack stored in a ZIP archive.
final class ResourcePackZipFile extends ResourcePackFile {

    /// Returns the root metadata file in the open archive, or `null` if it is absent.
    static @Nullable ZipArchiveEntry getMetadataEntry(ZipArchiveReader archive) {
        @Nullable ZipArchiveEntry entry = archive.getEntry("pack.mcmeta");
        return entry == null || entry.isDirectory() ? null : entry;
    }

    /// Loads a ZIP pack, retaining the pack if its metadata cannot be read or decoded.
    ///
    /// @return the pack, or `null` if there is no root metadata file
    /// @throws IOException if the archive cannot be opened or closed
    static @Nullable ResourcePackZipFile load(ResourcePackManager manager, Path path) throws IOException {
        try (var archive = CompressingUtils.openZipFile(path)) {
            @Nullable ZipArchiveEntry entry = getMetadataEntry(archive);
            if (entry == null)
                return null;

            PackMcMeta.@Nullable PackInfo info = null;
            try {
                String json = IOUtils.readFullyAsString(archive.getInputStream(entry));
                info = PackMcMeta.fromNonNullJson(json).pack();
            } catch (IOException | RuntimeException e) {
                LOG.warning("Failed to read resource pack metadata from " + path, e);
            }
            return new ResourcePackZipFile(manager, path, info);
        }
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

