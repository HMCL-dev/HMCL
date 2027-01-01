// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.parse;

import org.jetbrains.annotations.NotNullByDefault;

/// Reads one mod metadata format.
///
/// Implementations are shared between parses and must be thread-safe; they must not keep state
/// between calls.
@NotNullByDefault
public interface IJarMetadataReader {

    /// Returns the archive entry path this reader reads, for example `fabric.mod.json`.
    String entryPath();

    /// Reads the content of [#entryPath()] and reports what it declares.
    ///
    /// @param content the decompressed entry content
    /// @param sink the receiver for declared mods and embedded jars
    /// @throws RuntimeException when the content is malformed; the parser records the failure as a
    ///         [JarProblem] and continues with the other formats
    void read(byte[] content, IJarMetadataSink sink);
}
