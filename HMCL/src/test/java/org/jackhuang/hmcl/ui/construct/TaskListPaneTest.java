// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.construct;

import com.jfoenix.controls.JFXListView;
import com.jfoenix.controls.JFXProgressBar;
import javafx.application.Platform;
import javafx.collections.ListChangeListener;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.effect.DropShadow;
import javafx.scene.layout.Region;
import javafx.scene.paint.Color;
import javafx.scene.shape.Rectangle;
import org.jackhuang.hmcl.download.InstallStage;
import org.jackhuang.hmcl.game.GameComponentType;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.task.TaskListener;
import org.jackhuang.hmcl.task.TaskStage;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.junit.jupiter.api.Assertions.*;

/// Checks the progress rows rendered for nested task stages and collapsible stage details.
@NotNullByDefault
@EnabledIf("org.jackhuang.hmcl.JavaFXLauncher#isStarted")
final class TaskListPaneTest {
    /// Reused progress bars paint a themed segment within the track without a clip.
    @Test
    void sizesFillAfterProgressAndLayoutChanges() throws Exception {
        onFxThread(() -> {
            JFXProgressBar progress = new JFXProgressBar(0.25);
            progress.setStyle("-monet-primary: #234567; -monet-secondary-container: #ddd;");
            Scene scene = new Scene(progress, 200, 4);
            scene.getStylesheets().add(Objects.requireNonNull(
                    TaskListPaneTest.class.getResource("/assets/css/root.css")).toExternalForm());
            progress.applyCss();
            progress.layout();
            Region track = assertInstanceOf(Region.class, progress.lookup(".track"));
            Rectangle fill = assertInstanceOf(Rectangle.class, progress.lookup(".bar"));
            assertNull(fill.getClip());
            assertEquals(Color.web("#234567"), fill.getFill());
            assertEquals(50, fill.getWidth());
            assertEquals(track.getHeight(), fill.getHeight());
            progress.setProgress(0);
            assertEquals(0, fill.getWidth());
            progress.setProgress(-1);
            progress.setProgress(1);
            assertEquals(0, fill.getTranslateX());
            assertEquals(track.getWidth(), fill.getWidth());
            progress.resize(2, 4);
            progress.layout();
            progress.setProgress(0.01);
            assertEquals(2, fill.getWidth());
            return true;
        });
    }

    /// A flat task list does not render its cells through a transparent shadow.
    @Test
    void clearsVirtualFlowEffectAtZeroDepth() throws Exception {
        onFxThread(() -> {
            TaskListPane pane = new TaskListPane();
            new Scene(pane, 500, 200);
            pane.applyCss();
            JFXListView<?> list = (JFXListView<?>) pane.getChildren().get(0);
            @Nullable Node flow = list.lookup(".virtual-flow");
            assertNotNull(flow);
            assertNull(flow.getEffect());
            list.setDepth(2);
            assertInstanceOf(DropShadow.class, flow.getEffect());
            list.setDepth(0);
            assertNull(flow.getEffect());
            return true;
        });
    }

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

    /// A collapsed download stage materializes its detail rows only when expanded.
    @Test
    void downloadStageDetailsAreMaterializedOnlyWhenExpanded() throws Exception {
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);

        Task<?> task = Task.runAsync(() -> {
                    running.countDown();
                    release.await(10, TimeUnit.SECONDS);
                })
                .setSignificance(Task.Significance.MAJOR)
                .withStage(InstallStage.LIBRARIES);
        task.addTaskListener(new TaskListener() {
            /// Signals when the root execution completed.
            @Override
            public void onExecutionFinished(Task<?> root, boolean success) {
                finished.countDown();
            }
        });

        TaskListPane pane = onFxThread(() -> {
            TaskListPane view = new TaskListPane();
            view.setTask(task);
            return view;
        });

        assertTrue(task.start());
        try {
            assertTrue(running.await(10, TimeUnit.SECONDS));
            drainFxQueue();

            assertEquals(1, itemCount(pane));
            @Nullable Object stage = stageNode(pane, InstallStage.LIBRARIES);
            assertNotNull(stage);

            onFxThread(() -> {
                invokeToggleStage(pane, stage);
                return null;
            });
            assertEquals(2, itemCount(pane));

            onFxThread(() -> {
                invokeToggleStage(pane, stage);
                return null;
            });
            assertEquals(1, itemCount(pane));
        } finally {
            release.countDown();
            assertTrue(finished.await(10, TimeUnit.SECONDS));
            drainFxQueue();
        }

        assertEquals(1, itemCount(pane));
    }

    /// A failure in a collapsed stage is retained and materialized when the stage expands.
    @Test
    void failedTaskRowIsMaterializedWhenCollapsedStageExpands() throws Exception {
        Task<?> task = Task.runAsync(() -> {
                    throw new IOException("boom");
                })
                .setSignificance(Task.Significance.MAJOR)
                .withStage(InstallStage.LIBRARIES);

        TaskListPane pane = onFxThread(() -> {
            TaskListPane view = new TaskListPane();
            view.setTask(task);
            return view;
        });

        assertFalse(task.test());
        drainFxQueue();
        assertEquals(1, itemCount(pane));

        @Nullable Object stage = stageNode(pane, InstallStage.LIBRARIES);
        assertNotNull(stage);
        onFxThread(() -> {
            invokeToggleStage(pane, stage);
            return null;
        });
        assertEquals(2, itemCount(pane));
    }

    /// Returns the number of rows currently attached to the task list.
    private static int itemCount(TaskListPane pane) throws Exception {
        Field field = TaskListPane.class.getDeclaredField("listView");
        field.setAccessible(true);
        ListView<?> listView = (ListView<?>) field.get(pane);
        return listView.getItems().size();
    }

    /// Returns the stage node registered under the supplied stage.
    private static @Nullable Object stageNode(TaskListPane pane, TaskStage stage) throws Exception {
        Field field = TaskListPane.class.getDeclaredField("stageNodes");
        field.setAccessible(true);
        Map<?, ?> stageNodes = (Map<?, ?>) field.get(pane);
        return stageNodes.get(stage);
    }

    /// Invokes the pane's stage toggle without requiring a rendered list cell.
    private static void invokeToggleStage(TaskListPane pane, Object stageNode) throws Exception {
        Method method = TaskListPane.class.getDeclaredMethod("toggleStage", stageNode.getClass());
        method.setAccessible(true);
        method.invoke(pane, stageNode);
    }

    /// Waits for all JavaFX updates queued before this call to complete.
    private static void drainFxQueue() throws Exception {
        onFxThread(() -> null);
    }

    /// Waits for the requested action and any earlier progress updates on the JavaFX thread.
    private static <T> T onFxThread(Callable<T> action) throws Exception {
        FutureTask<T> result = new FutureTask<>(action);
        Platform.runLater(result);
        return result.get(30, TimeUnit.SECONDS);
    }
}
