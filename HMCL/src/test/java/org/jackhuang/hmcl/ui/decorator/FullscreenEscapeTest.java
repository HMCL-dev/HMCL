// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.decorator;

import javafx.application.Platform;
import javafx.event.Event;
import javafx.event.EventType;
import javafx.scene.Scene;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.StackPane;
import javafx.stage.Stage;
import org.jackhuang.hmcl.JavaFXLauncher;
import org.jackhuang.hmcl.setting.LauncherSettings;
import org.jackhuang.hmcl.setting.LauncherState;
import org.jackhuang.hmcl.setting.SettingsManager;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.lang.reflect.Field;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Verifies fullscreen Escape routing without showing a native window.
@NotNullByDefault
@DisabledOnOs(OS.MAC)
final class FullscreenEscapeTest {
    /// Sends keys to the Scene, the dispatch target when no node owns focus.
    @Test
    void exitsFullscreenOnUnmodifiedEscapeWithoutFocus() throws Exception {
        assertTrue(JavaFXLauncher.isStarted());
        FutureTask<@Nullable Void> task = new FutureTask<>(() -> {
            Field settings = SettingsManager.class.getDeclaredField("launcherSettings");
            settings.setAccessible(true);
            @Nullable Object previous = settings.get(null);
            LauncherSettings launcherSettings = new LauncherSettings();
            launcherSettings.animationDisabledProperty().set(true);
            settings.set(null, launcherSettings);
            Field state = SettingsManager.class.getDeclaredField("launcherState");
            state.setAccessible(true);
            @Nullable Object previousState = state.get(null);
            state.set(null, new LauncherState());
            try {
                Decorator decorator = new Decorator(new StackPane(), stage -> { });
                Stage stage = new Stage();
                Scene scene = decorator.attachStage(stage);
                try {
                    assertNull(scene.getFocusOwner());
                    stage.setFullScreen(true);
                    assertTrue(stage.isFullScreen());
                    Event.fireEvent(scene, escape(KeyEvent.KEY_PRESSED, true));
                    Event.fireEvent(scene, escape(KeyEvent.KEY_RELEASED, false));
                    assertTrue(stage.isFullScreen());
                    Event.fireEvent(scene, escape(KeyEvent.KEY_PRESSED, false));
                    assertFalse(stage.isFullScreen());
                } finally {
                    stage.setFullScreen(false);
                    decorator.detachStage();
                    stage.close();
                }
            } finally {
                state.set(null, previousState);
                settings.set(null, previous);
            }
            return null;
        });
        Platform.runLater(task);
        task.get(10, TimeUnit.SECONDS);
    }

    /// Creates an Escape event with an optional Shift modifier.
    private static KeyEvent escape(EventType<KeyEvent> type, boolean shift) {
        return new KeyEvent(type, "", "", KeyCode.ESCAPE, shift, false, false, false);
    }
}
