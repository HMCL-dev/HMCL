// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.relation;

import org.jackhuang.hmcl.addon.mod.parse.DependencyKind;
import org.jackhuang.hmcl.addon.mod.parse.ModDependency;
import org.jackhuang.hmcl.addon.mod.parse.ModInfo;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;

/// One dependency declared by an installed mod, together with what the instance does about it.
///
/// Conflicting declarations, which [DependencyKind#INCOMPATIBLE] and
/// [DependencyKind#DISCOURAGED] express, are reported as [ModConflict] instead.
///
/// @param file the installed file declaring the mod
/// @param jarPath the jar declaring the mod: the file path itself, or the entry path of an embedded jar
/// @param declaringMod the mod declaring the dependency
/// @param dependency the declaration itself
/// @param status what the instance does about the declaration
/// @param providerFile the installed file providing it, or `null` when nothing does or the game does
/// @param providerVersion the version of the provider, or `null` when nothing provides it or the
///        provider declares no version
@NotNullByDefault
public record DependencyIssue(Path file,
                              String jarPath,
                              ModInfo declaringMod,
                              ModDependency dependency,
                              DependencyStatus status,
                              @Nullable Path providerFile,
                              @Nullable String providerVersion) {

    /// Returns whether this declaration is a required dependency the instance cannot satisfy.
    public boolean isProblem() {
        return dependency.kind() == DependencyKind.REQUIRED && status.isProblem();
    }

    @Override
    public String toString() {
        return declaringMod + " requires " + dependency + ": " + status
                + (providerVersion == null ? "" : " (found " + providerVersion + ")");
    }
}
