// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.parse;

import kala.compress.archivers.zip.ZipArchiveEntry;
import kala.compress.archivers.zip.ZipArchiveReader;
import org.jackhuang.hmcl.util.io.CompressingUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/// A [JarArchive] backed by a zip reader.
///
/// A mod file is read from disk; an embedded jar is read from the bytes already decompressed from
/// its parent, because a nested zip cannot be addressed through the channel of the outer one.
@NotNullByDefault
final class ZipJarArchive implements JarArchive {
    /// The underlying zip reader.
    private final ZipArchiveReader reader;
    /// The file entries, collected on first use.
    private @Nullable List<String> entryNames;

    private ZipJarArchive(ZipArchiveReader reader) {
        this.reader = reader;
    }

    /// Opens a mod file, detecting the filename encoding.
    ///
    /// @throws IOException if the file cannot be opened or read
    static ZipJarArchive open(Path file) throws IOException {
        return new ZipJarArchive(CompressingUtils.openZipFile(file));
    }

    /// Opens an embedded jar from its decompressed bytes.
    ///
    /// @throws IOException if the content is not a readable zip archive
    static ZipJarArchive open(byte[] content) throws IOException {
        return new ZipJarArchive(new ZipArchiveReader(new MemoryByteChannel(content)));
    }

    @Override
    public boolean hasEntry(String entryPath) {
        return reader.getEntry(entryPath) != null;
    }

    @Override
    public long entrySize(String entryPath) {
        ZipArchiveEntry entry = reader.getEntry(entryPath);
        return entry != null ? entry.getSize() : -1;
    }

    @Override
    public @Nullable InputStream openEntry(String entryPath) throws IOException {
        ZipArchiveEntry entry = reader.getEntry(entryPath);
        return entry != null ? reader.getInputStream(entry) : null;
    }

    @Override
    public @Unmodifiable List<String> entryNames() {
        if (entryNames == null) {
            List<String> names = new ArrayList<>();
            for (ZipArchiveEntry entry : reader.getEntries()) {
                if (!entry.isDirectory())
                    names.add(entry.getName());
            }
            entryNames = List.copyOf(names);
        }
        return entryNames;
    }

    @Override
    public void close() throws IOException {
        reader.close();
    }
}
