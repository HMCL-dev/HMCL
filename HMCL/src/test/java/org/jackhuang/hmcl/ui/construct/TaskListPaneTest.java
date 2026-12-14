// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.construct;

import javafx.application.Platform;
import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import org.jackhuang.hmcl.download.InstallStage;
import org.jackhuang.hmcl.game.GameComponentType;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutor;
import org.jackhuang.hmcl.task.TaskStage;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.junit.jupiter.api.Assertions.*;

/// Checks the progress rows rendered for nested task stages.
@NotNullByDefault
@EnabledIf("org.jackhuang.hmcl.JavaFXLauncher#isStarted")
final class TaskListPaneTest {
    /// Grouped downloads and independently constructed component stages reuse their declared rows.
    @Test
    void groupsDownloadsAndMatchesComponentHints() throws Exception {
        TaskExecutor executor = Task.completed(1)
                .withStage(InstallStage.ASSETS)
                .withStageHints(InstallStage.ASSETS)
                .withStage(new InstallStage.Component(GameComponentType.FORGE, "build:1"))
                .withStage(new InstallStage.Component(GameComponentType.FORGE, "build:2"))
                .withStageHints(
                        new TaskStage.Hint(InstallStage.MODPACK_DOWNLOAD, List.of(InstallStage.ASSETS)),
                        new TaskStage.Hint(new InstallStage.Component(GameComponentType.FORGE, "build:1")))
                .executor();
        TaskListPane pane = onFxThread(() -> {
            TaskListPane view = new TaskListPane();
            view.setExecutor(executor);
            return view;
        });
        assertTrue(executor.test());

        onFxThread(() -> {
            new Scene(pane, 600, 300);
            pane.applyCss();
            pane.layout();
            ListView<?> list = (ListView<?>) pane.getChildren().get(0);
            assertEquals(3, list.getItems().size());
            @Unmodifiable List<@Nullable String> titles = pane.lookupAll(".label").stream()
                    .filter(Label.class::isInstance)
                    .map(Label.class::cast)
                    .map(Label::getText)
                    .toList();
            assertTrue(titles.contains(i18n("launch.state.modpack")), titles::toString);
            assertTrue(titles.contains(i18n("install.installer.install", i18n("install.installer.forge") + " build:1")), titles::toString);
            assertTrue(titles.contains(i18n("install.installer.install", i18n("install.installer.forge") + " build:2")), titles::toString);
            return true;
        });
    }

    /// Waits for the requested action and any earlier progress updates on the JavaFX thread.
    private static <T> T onFxThread(Callable<T> action) throws Exception {
        FutureTask<T> result = new FutureTask<>(action);
        Platform.runLater(result);
        return result.get(30, TimeUnit.SECONDS);
    }
}
