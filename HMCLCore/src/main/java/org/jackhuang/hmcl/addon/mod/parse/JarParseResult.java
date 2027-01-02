// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.parse;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;

/// The outcome of parsing one mod file in a batch.
///
/// A failure never aborts the batch; it is reported through [#error()] while the other files keep
/// their results.
///
/// @param path the parsed file
/// @param jar the parsed tree, or `null` when the file could not be read
/// @param error the failure, or `null` when parsing succeeded
@NotNullByDefault
public record JarParseResult(Path path, @Nullable JarNode jar, @Nullable Throwable error) {

    /// Returns whether the file was parsed.
    public boolean isSucceeded() {
        return jar != null;
    }
}
