// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.parse;

import org.jetbrains.annotations.NotNullByDefault;

/// A mechanism through which a jar declares a jar embedded in it.
///
/// A jar declared by several mechanisms keeps every flag. Root files and jars found only by
/// enumeration carry no flag at all.
@NotNullByDefault
public enum JiJSource {
    /// Declared in `fabric.mod.json` by `jars[].file`.
    FABRIC,

    /// Declared in `quilt.mod.json` by `quilt_loader.jars[]`.
    QUILT,

    /// Declared in `META-INF/jarjar/metadata.json`, usually with Maven coordinates.
    JAR_JAR,

    /// Declared in `META-INF/MANIFEST.MF` by `ContainedDeps` or `Embedded-Dependencies-Mod`.
    MANIFEST
}
