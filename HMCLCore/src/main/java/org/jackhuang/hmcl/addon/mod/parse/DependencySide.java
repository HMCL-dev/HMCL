// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.parse;

import org.jetbrains.annotations.NotNullByDefault;

/// The environment a declared dependency applies to.
@NotNullByDefault
public enum DependencySide {
    /// Applies to both the client and the dedicated server.
    BOTH,

    /// Applies to the client only.
    CLIENT,

    /// Applies to the dedicated server only.
    SERVER
}
