// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.parse;

import org.jetbrains.annotations.NotNullByDefault;

/// The kind of a non-fatal problem found while reading a jar.
@NotNullByDefault
public enum JarProblemKind {
    /// A metadata file or an embedded jar the metadata declares is missing.
    MISSING_ENTRY,

    /// A metadata file could not be parsed.
    MALFORMED_METADATA,

    /// An entry exceeds the configured size limit and was skipped.
    TOO_LARGE,

    /// An entry is encrypted and cannot be read.
    ENCRYPTED,

    /// An embedded jar cannot be opened as an archive.
    CORRUPT,

    /// Reading an entry failed for another I/O reason.
    IO_ERROR
}
