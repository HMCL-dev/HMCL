// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.parse;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Unmodifiable;

import java.util.List;

/// The metadata formats read by default.
///
/// The order matters: when two formats describe the same mod for the same loader, the one applied
/// first wins. `neoforge.mods.toml` therefore comes before `mods.toml`, and both come before
/// `mcmod.info`.
@NotNullByDefault
public final class JarMetadataReaders {
    /// The readers used by [JarParserOptions#defaults()].
    private static final @Unmodifiable List<IJarMetadataReader> ALL = List.of(
            new FabricModJsonReader(),
            new QuiltModJsonReader(),
            ModsTomlReader.neoForge(),
            ModsTomlReader.forge(),
            new JarJarMetadataReader(),
            new LiteModReader(),
            new McModInfoReader(),
            new ManifestReader());

    private JarMetadataReaders() {
    }

    /// Returns the default readers, in application order.
    public static @Unmodifiable List<IJarMetadataReader> all() {
        return ALL;
    }
}
