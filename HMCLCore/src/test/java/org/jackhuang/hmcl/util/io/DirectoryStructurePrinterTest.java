// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.io;

import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/// Tests directory tree formatting in [DirectoryStructurePrinter].
@NotNullByDefault
final class DirectoryStructurePrinterTest {

    /// A parent directory containing an empty subdirectory is not itself reported as empty.
    @Test
    void parentDirectoryWithEmptySubdirectoryIsNotMarkedEmpty(@TempDir Path tempDir) throws IOException {
        Path root = Files.createDirectory(tempDir.resolve("root"));
        Files.createDirectory(root.resolve("empty-child"));

        String output = FileUtils.printFileStructure(root, 4);
        String expected = String.join("\n",
                "Filesystem structure of: " + root,
                "|-> root",
                "|  |-> empty-child",
                "|  |  | <empty directory>");
        assertEquals(expected, output);
    }

    /// An actually empty root directory still prints a single empty-directory marker.
    @Test
    void emptyRootDirectoryPrintsEmptyMarker(@TempDir Path tempDir) throws IOException {
        Path root = Files.createDirectory(tempDir.resolve("empty-root"));

        String output = FileUtils.printFileStructure(root, 4);
        String expected = String.join("\n",
                "Filesystem structure of: " + root,
                "|-> empty-root",
                "|  | <empty directory>");
        assertEquals(expected, output);
    }
}
