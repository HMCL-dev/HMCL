// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.parse;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;

/// Read-only access to one jar, either a mod file or a jar embedded in one.
///
/// Opening an entry does not require the previous one to be closed, so implementations keep the
/// archive open until [#close()].
@NotNullByDefault
interface JarArchive extends Closeable {

    /// Returns whether the archive contains the given entry.
    boolean hasEntry(String entryPath);

    /// Returns the uncompressed size of the entry, or `-1` when the archive does not declare it.
    long entrySize(String entryPath);

    /// Opens the entry content, or returns `null` when the entry is missing.
    @Nullable InputStream openEntry(String entryPath) throws IOException;

    /// Returns the names of all file entries, directories excluded.
    @Unmodifiable List<String> entryNames();
}
