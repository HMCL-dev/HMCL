// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.parse;

import org.jetbrains.annotations.NotNullByDefault;

/// How strongly a mod declares another mod, following the semantics of the loader that declares it.
@NotNullByDefault
public enum DependencyKind {
    /// The declaring mod refuses to load without it.
    REQUIRED,

    /// Suggested by the author and not enforced by the loader.
    RECOMMENDED,

    /// Used only when it happens to be installed.
    OPTIONAL,

    /// Known to misbehave together, but the loader does not refuse the combination.
    DISCOURAGED,

    /// Declared incompatible, so loaders refuse to load both mods.
    INCOMPATIBLE
}
