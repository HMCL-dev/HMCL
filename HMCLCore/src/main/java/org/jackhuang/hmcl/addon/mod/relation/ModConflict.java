// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.relation;

import org.jackhuang.hmcl.addon.mod.parse.DependencyKind;
import org.jackhuang.hmcl.addon.mod.parse.ModInfo;
import org.jetbrains.annotations.NotNullByDefault;

import java.nio.file.Path;

/// Two mods installed at the same time that declare they cannot or should not be used together.
///
/// A pair declared by both sides is reported once, keeping the stronger kind.
///
/// @param declaringFile the file declaring the conflict
/// @param declaringMod the mod declaring the conflict
/// @param targetFile the file of the mod it conflicts with
/// @param targetMod the mod it conflicts with
/// @param kind whether the combination is refused or only discouraged
@NotNullByDefault
public record ModConflict(Path declaringFile,
                          ModInfo declaringMod,
                          Path targetFile,
                          ModInfo targetMod,
                          DependencyKind kind) {

    /// Returns whether the loaders refuse to load both mods at once.
    public boolean isIncompatible() {
        return kind == DependencyKind.INCOMPATIBLE;
    }

    @Override
    public String toString() {
        return declaringMod + " " + kind + " " + targetMod;
    }
}
