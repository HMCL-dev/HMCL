// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.parse;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

/// A dependency one mod declares on another.
///
/// The version range is reported in the syntax of the loader that declared it and is not evaluated
/// here; callers that judge compatibility interpret it themselves.
///
/// @param modId the required mod id, never blank
/// @param versionRange the accepted range as declared, or `null` when the declaration has none
/// @param kind how strongly the dependency is declared
/// @param side the environment the dependency applies to
@NotNullByDefault
public record ModDependency(String modId, @Nullable String versionRange, DependencyKind kind, DependencySide side) {

    public ModDependency {
        modId = modId.trim();
        if (modId.isEmpty())
            throw new IllegalArgumentException("Dependency mod id is blank");
        versionRange = versionRange == null || versionRange.isBlank() ? null : versionRange.trim();
    }

    /// Creates a required dependency that applies to both sides and accepts any version.
    public static ModDependency required(String modId) {
        return new ModDependency(modId, null, DependencyKind.REQUIRED, DependencySide.BOTH);
    }

    /// Creates a required dependency that applies to both sides.
    public static ModDependency required(String modId, @Nullable String versionRange) {
        return new ModDependency(modId, versionRange, DependencyKind.REQUIRED, DependencySide.BOTH);
    }

    @Override
    public String toString() {
        return versionRange == null ? kind + " " + modId : kind + " " + modId + " " + versionRange;
    }
}
