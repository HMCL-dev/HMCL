// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.parse;

import org.jackhuang.hmcl.addon.mod.ModLoaderType;
import org.jetbrains.annotations.NotNullByDefault;

/// The loader families whose mods can depend on each other.
///
/// Fabric, Legacy Fabric and Quilt read the same metadata and share one family; Forge, Cleanroom and
/// NeoForge share another; LiteLoader stands alone. A dependency declared in one family is never
/// satisfied by a mod of another family.
@NotNullByDefault
public enum LoaderFamily {
    /// Fabric, Legacy Fabric and Quilt.
    FABRIC,

    /// Forge, Cleanroom and NeoForge.
    FORGE,

    /// LiteLoader.
    LITE_LOADER,

    /// A loader that declares no mods, or one whose metadata could not be read.
    OTHER;

    /// Returns the family the given loader belongs to.
    public static LoaderFamily of(ModLoaderType loader) {
        return switch (loader) {
            case FABRIC, LEGACY_FABRIC, QUILT -> FABRIC;
            case FORGE, CLEANROOM, NEO_FORGE -> FORGE;
            case LITE_LOADER -> LITE_LOADER;
            default -> OTHER;
        };
    }
}
