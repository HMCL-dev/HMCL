// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.relation;

import org.jetbrains.annotations.NotNullByDefault;

/// Whether an installed instance satisfies a dependency that a mod declares.
///
/// The game version and the installed mods are the only things the launcher can verify. Anything it
/// cannot verify, such as the version of a loader, is reported as [#UNCHECKED] rather than as a
/// failure, so a mod is never reported broken on a guess.
@NotNullByDefault
public enum DependencyStatus {
    /// A jar embedded in the declaring file provides the dependency.
    SATISFIED_IN_FILE,

    /// Another installed mod file, or the installed game version itself, provides the dependency.
    SATISFIED_BY_INSTALLED,

    /// Nothing installed provides the dependency.
    MISSING,

    /// Something installed provides the dependency, but its version lies outside the declared range.
    VERSION_MISMATCH,

    /// Something installed provides the dependency, but only for a loader family the declaring mod
    /// cannot use.
    LOADER_MISMATCH,

    /// The declaration cannot be judged, for example because its range uses an unknown syntax or
    /// because the provider declares no version.
    UNCHECKED;

    /// Returns whether the dependency is usable.
    public boolean isSatisfied() {
        return this == SATISFIED_IN_FILE || this == SATISFIED_BY_INSTALLED;
    }

    /// Returns whether the dependency is unusable, as far as the launcher can tell.
    public boolean isProblem() {
        return this == MISSING || this == VERSION_MISMATCH || this == LOADER_MISMATCH;
    }
}
