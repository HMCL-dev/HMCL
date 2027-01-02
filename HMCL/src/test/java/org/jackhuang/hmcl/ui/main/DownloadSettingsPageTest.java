// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.main;

import com.jfoenix.controls.JFXTextField;
import javafx.application.Platform;
import javafx.beans.property.SimpleStringProperty;
import javafx.beans.property.StringProperty;
import org.jackhuang.hmcl.ui.construct.FileSelector;
import org.jackhuang.hmcl.ui.construct.Validator;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/// Tests custom cache directory input validation.
@NotNullByDefault
final class DownloadSettingsPageTest {

    /// Accepts blank and creatable directories while rejecting paths that cannot be created.
    @Test
    void validatesCustomCommonDirectoryPaths(@TempDir Path tempDir) throws Exception {
        Path regularFile = Files.writeString(tempDir.resolve("file.txt"), "x");

        assertTrue(DownloadSettingsPage.isValidCommonDirectory(null));
        assertTrue(DownloadSettingsPage.isValidCommonDirectory(""));
        assertTrue(DownloadSettingsPage.isValidCommonDirectory("   "));
        assertTrue(DownloadSettingsPage.isValidCommonDirectory(tempDir.toString()));
        assertTrue(DownloadSettingsPage.isValidCommonDirectory(tempDir.resolve("cache").toString()));
        assertFalse(DownloadSettingsPage.isValidCommonDirectory(regularFile.toString()));
        assertFalse(DownloadSettingsPage.isValidCommonDirectory("C\uFF1A/"));
    }

    /// FileSelector with a validator marks invalid input as error and keeps the bound property unchanged.
    @Test
    @EnabledIf("org.jackhuang.hmcl.JavaFXLauncher#isStarted")
    void fileSelectorRejectsInvalidPathInput(@TempDir Path tempDir) throws Exception {
        String validPath = tempDir.toString();
        String invalidPath = Files.writeString(tempDir.resolve("not-a-dir.txt"), "x").toString();

        runOnFxThread(() -> {
            StringProperty bound = new SimpleStringProperty(validPath);
            FileSelector selector = new FileSelector()
                    .setValidators(new Validator(DownloadSettingsPage::isValidCommonDirectory));
            selector.valueProperty().bindBidirectional(bound);

            JFXTextField field = selector.getChildren().stream()
                    .filter(JFXTextField.class::isInstance)
                    .map(JFXTextField.class::cast)
                    .findFirst()
                    .orElseThrow();

            assertTrue(field.validate());
            field.setText(invalidPath);
            assertFalse(field.validate());
            assertEquals(validPath, bound.get());
        });
    }

    /// Runs a task on the JavaFX application thread and waits for completion.
    private static void runOnFxThread(Runnable action) throws Exception {
        FutureTask<Void> task = new FutureTask<>(() -> {
            action.run();
            return null;
        });
        Platform.runLater(task);
        task.get(30, TimeUnit.SECONDS);
    }
}
