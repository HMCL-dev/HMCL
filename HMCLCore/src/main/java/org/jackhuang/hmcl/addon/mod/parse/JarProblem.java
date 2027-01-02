// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.parse;

import org.jetbrains.annotations.NotNullByDefault;

/// A non-fatal problem found while reading a jar.
///
/// @param kind the category of the problem
/// @param entryPath the entry involved, or the empty string when it concerns the jar itself
/// @param message a human-readable description, never localized
@NotNullByDefault
public record JarProblem(JarProblemKind kind, String entryPath, String message) {

    @Override
    public String toString() {
        return entryPath.isEmpty() ? kind + ": " + message : kind + " [" + entryPath + "]: " + message;
    }
}
