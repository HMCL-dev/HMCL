// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.instances;

import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/// Tests loading the screenshot list without creating or opening the JavaFX page.
@NotNullByDefault
public final class ScreenshotsPageTest {
    /// A new game instance has no screenshot directory until its first screenshot.
    @Test
    public void missingDirectoryIsEmpty(@TempDir Path tempDirectory) throws IOException {
        Path screenshots = tempDirectory.resolve("screenshots");
        assertTrue(ScreenshotsPage.loadScreenshots(screenshots).isEmpty());
        assertFalse(Files.exists(screenshots));
    }

    /// Normal screenshot discovery and reverse ordering are unchanged.
    @Test
    public void existingDirectoryListsOnlyPngFiles(@TempDir Path tempDirectory) throws IOException {
        Path screenshots = Files.createDirectory(tempDirectory.resolve("screenshots"));
        assertTrue(ScreenshotsPage.loadScreenshots(screenshots).isEmpty());
        Path first = Files.createFile(screenshots.resolve("a.png"));
        Path last = Files.createFile(screenshots.resolve("b.PNG"));
        Files.createFile(screenshots.resolve("notes.txt"));
        Files.createDirectory(screenshots.resolve("folder.png"));

        assertEquals(List.of(last, first), ScreenshotsPage.loadScreenshots(screenshots).stream()
                .map(ScreenshotsPage.Screenshot::getPath).toList());
    }

    /// A path that exists but is not a directory must still surface an I/O failure.
    @Test
    public void nonDirectoryIsAnError(@TempDir Path tempDirectory) throws IOException {
        Path screenshots = Files.createFile(tempDirectory.resolve("screenshots"));
        assertThrows(IOException.class, () -> ScreenshotsPage.loadScreenshots(screenshots));
    }
}
