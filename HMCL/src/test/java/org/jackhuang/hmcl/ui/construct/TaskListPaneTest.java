// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.construct;

import javafx.application.Platform;
import javafx.collections.ListChangeListener;
import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import org.jackhuang.hmcl.download.InstallStage;
import org.jackhuang.hmcl.game.GameComponentType;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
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
import java.util.concurrent.atomic.AtomicInteger;

import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.junit.jupiter.api.Assertions.*;

/// Checks the progress rows rendered for nested task stages.
@NotNullByDefault
@EnabledIf("org.jackhuang.hmcl.JavaFXLauncher#isStarted")
final class TaskListPaneTest {
    /// Grouped downloads and independently constructed component stages reuse their declared rows.
    @Test
    void groupsDownloadsAndMatchesComponentHints() throws Exception {
        Task<?> root = new Task<@Nullable Void>() {
            /// Adds a total to the grouped row before the counter credits the item.
            @Override
            public @Nullable Void execute(TaskExecutionContext context) {
                context.addStageItems(2);
                return null;
            }
        }.withCounter()
                .withStage(InstallStage.ASSETS)
                .withStageHints(InstallStage.ASSETS)
                .withStage(new InstallStage.Component(GameComponentType.FORGE, "build:1"))
                .withStage(new InstallStage.Component(GameComponentType.FORGE, "build:2"))
                .withStageHints(
                        new TaskStage.Hint(InstallStage.MODPACK_DOWNLOAD, List.of(InstallStage.ASSETS)),
                        new TaskStage.Hint(new InstallStage.Component(GameComponentType.FORGE, "build:1")));
        TaskListPane pane = onFxThread(() -> {
            TaskListPane view = new TaskListPane();
            view.setTask(root);
            return view;
        });
        assertTrue(root.test());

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
            assertTrue(titles.contains(i18n("launch.state.modpack") + " - 1/2"), titles::toString);
            assertTrue(titles.contains(i18n("install.installer.install", i18n("install.installer.forge") + " build:1")), titles::toString);
            assertTrue(titles.contains(i18n("install.installer.install", i18n("install.installer.forge") + " build:2")), titles::toString);
            return true;
        });
    }

    /// A task that finishes before the next UI update never inserts a transient row.
    @Test
    void skipsRowsForAlreadyCompletedTasks() throws Exception {
        AtomicInteger additions = new AtomicInteger();
        Task<?> task = new Task<@Nullable Void>() {
            /// Reports several values before the UI can render the task.
            @Override
            public @Nullable Void execute(TaskExecutionContext context) {
                context.progress().update(0.25);
                context.progress().update(0.75);
                return null;
            }
        };
        onFxThread(() -> {
            TaskListPane pane = new TaskListPane();
            pane.setTask(task);
            ListView<?> list = (ListView<?>) pane.getChildren().get(0);
            list.getItems().addListener((ListChangeListener<Object>) change -> {
                while (change.next())
                    additions.addAndGet(change.getAddedSize());
            });
            // The task uses only background workers, keeping all queued row updates pending.
            assertTrue(task.test());
            return true;
        });
        assertEquals(0, onFxThread(additions::get));
    }

    /// Waits for the requested action and any earlier progress updates on the JavaFX thread.
    private static <T> T onFxThread(Callable<T> action) throws Exception {
        FutureTask<T> result = new FutureTask<>(action);
        Platform.runLater(result);
        return result.get(30, TimeUnit.SECONDS);
    }
}
