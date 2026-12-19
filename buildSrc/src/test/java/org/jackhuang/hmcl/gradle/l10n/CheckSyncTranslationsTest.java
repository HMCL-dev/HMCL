// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.gradle.l10n;

import org.gradle.api.GradleException;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/// Verifies that synchronization checks report unsynchronized files and do not modify them.
@NotNullByDefault
class CheckSyncTranslationsTest {

    /// Reports only unsynchronized files and tells the contributor how to fix them.
    @Test
    void reportsUnsynchronizedFiles(@TempDir Path dir) throws IOException {
        Path source = dir.resolve("I18N.properties");
        Files.writeString(source, "first=First\n\nsecond=Second\n");
        Path synchronizedFile = dir.resolve("I18N_one.properties");
        Files.writeString(synchronizedFile, "first=One\n\n# second=\n");
        Path changed = dir.resolve("I18N_two.properties");
        Files.writeString(changed, "second=Two\nfirst=One\n");

        GradleException exception = assertThrows(GradleException.class,
                () -> CheckSyncTranslations.check(source, List.of(synchronizedFile.toFile(), changed.toFile())));

        assertTrue(exception.getMessage().contains("I18N_two.properties"));
        assertFalse(exception.getMessage().contains("I18N_one.properties"));
        assertTrue(exception.getMessage().contains("./gradlew syncTranslations"));
        assertEquals("second=Two\nfirst=One\n", Files.readString(changed));
    }

    /// Accepts translation files whose contents are already synchronized.
    @Test
    void acceptsSynchronizedFiles(@TempDir Path dir) throws IOException {
        Path source = dir.resolve("I18N.properties");
        Files.writeString(source, "first=First\n\nsecond=Second\n");
        Path translation = dir.resolve("I18N_test.properties");
        Files.writeString(translation, "first=One\n\n# second=\n");

        assertDoesNotThrow(() -> CheckSyncTranslations.check(source, List.of(translation.toFile())));
    }
}
