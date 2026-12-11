// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.construct;

import javafx.application.Platform;
import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.scene.layout.StackPane;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.util.Objects;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests the heading layout of message dialogs.
@NotNullByDefault
@EnabledIf("org.jackhuang.hmcl.JavaFXLauncher#isStarted")
final class MessageDialogPaneTest {

    /// A long heading uses multiple lines instead of truncating at a narrow dialog width.
    @Test
    void wrapsLongHeading() throws Exception {
        FutureTask<Void> check = new FutureTask<>(() -> {
            String title = "You seem to have forgotten to launch the game. Start the game first to host a multiplayer session.";
            MessageDialogPane dialog = new MessageDialogPane("Try again after launching the game.", title, MessageDialogPane.MessageType.INFO);
            StackPane root = new StackPane(dialog);
            new Scene(root);
            root.resize(300, 600);
            root.applyCss();
            root.layout();
            Label heading = (Label) Objects.requireNonNull(dialog.lookup(".jfx-layout-heading .label"));
            assertTrue(heading.isWrapText(), "The heading should wrap rather than ellipsize");
            Label singleLine = new Label("Title");
            singleLine.setFont(heading.getFont());
            assertTrue(heading.getHeight() > singleLine.prefHeight(-1), "The heading should occupy more than one line");
            return null;
        });
        Platform.runLater(check);
        check.get(10, TimeUnit.SECONDS);
    }
}
