// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.construct;

import com.jfoenix.controls.JFXDialog;
import com.jfoenix.controls.JFXSpinner;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.ButtonBase;
import javafx.scene.control.Label;
import javafx.scene.effect.DropShadow;
import javafx.scene.effect.Shadow;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.shape.SVGPath;
import org.jackhuang.hmcl.setting.LauncherSettings;
import org.jackhuang.hmcl.setting.SettingsManager;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutor;
import org.jackhuang.hmcl.task.TaskListener;
import org.jackhuang.hmcl.ui.Controllers;
import org.jackhuang.hmcl.ui.DialogUtils;
import org.jackhuang.hmcl.ui.SVG;
import org.jackhuang.hmcl.ui.TaskManagerPage;
import org.jackhuang.hmcl.ui.decorator.Decorator;
import org.jackhuang.hmcl.util.TaskCancellationAction;
import org.jackhuang.hmcl.util.TaskManager;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.jackhuang.hmcl.util.i18n.I18n.i18n;

/// Verifies background task lifetimes and reuse of progress dialogs.
@NotNullByDefault
@EnabledIf("org.jackhuang.hmcl.JavaFXLauncher#isStarted")
final class TaskDialogPaneTest {

    /// Settings replaced temporarily to initialize dialog animation preferences.
    private static @Nullable Object previousSettings;

    /// Installs in-memory settings with synchronous dialog transitions for lifecycle assertions.
    @BeforeAll
    static void prepareSettings() throws Exception {
        Field field = SettingsManager.class.getDeclaredField("launcherSettings");
        field.setAccessible(true);
        previousSettings = field.get(null);
        LauncherSettings settings = new LauncherSettings();
        // The default depends on runtime graphics capabilities and can defer onDialogShown to an animation pulse.
        settings.animationDisabledProperty().set(true);
        field.set(null, settings);
    }

    /// Restores the settings that were present before these tests.
    @AfterAll
    static void restoreSettings() throws Exception {
        Field field = SettingsManager.class.getDeclaredField("launcherSettings");
        field.setAccessible(true);
        field.set(null, previousSettings);
    }

    /// Only the background casts a cached task shadow, even after another dialog covers it.
    @Test
    void isolatesTaskShadowAcrossStackChanges() throws Exception {
        onFxThread(() -> {
            StackPane root = new StackPane();
            new Scene(root, 800, 500);
            JFXDialogPane stack = new JFXDialogPane();
            JFXDialog dialog = new JFXDialog(root, stack, JFXDialog.DialogTransition.NONE, false);
            TaskDialogPane task = new TaskDialogPane(null);
            task.setStyle("-fx-background-color: white; -fx-background-radius: 4;");
            stack.push(task);
            dialog.show();
            root.applyCss();
            root.layout();

            assertNull(stack.getParent().getEffect());
            assertNull(stack.getEffect());
            Region shadow = assertInstanceOf(Region.class, stack.getChildren().get(0));
            assertInstanceOf(Shadow.class, shadow.getEffect());
            assertTrue(shadow.isCache());
            assertFalse(shadow.isManaged());
            assertTrue(shadow.isMouseTransparent());
            assertNotNull(task.getBackground());
            assertSame(task.getBackground(), shadow.getBackground());
            assertEquals(task.getLayoutBounds(), shadow.getLayoutBounds());
            assertEquals(task.getLayoutX(), shadow.getLayoutX());
            assertEquals(task.getLayoutY(), shadow.getLayoutY());

            StackPane other = new StackPane();
            stack.push(other);
            assertInstanceOf(DropShadow.class, stack.getEffect());
            assertFalse(shadow.backgroundProperty().isBound());
            assertNull(shadow.getParent());
            stack.pop(other);
            assertNull(stack.getEffect());
            assertSame(task, stack.peek().orElseThrow());
            assertInstanceOf(Shadow.class, stack.getChildren().get(0).getEffect());
            stack.pop(task);
            assertTrue(stack.getChildren().isEmpty());
            dialog.close();
            return true;
        });
    }

    /// Verifies dialog reuse and the task button's idle, running, and pending presentations.
    @Test
    void restoresThroughMainWindow() throws Exception {
        Field field = Controllers.class.getDeclaredField("decorator");
        field.setAccessible(true);
        AtomicReference<@Nullable Object> previous = new AtomicReference<>();
        AtomicReference<@Nullable ButtonBase> tasksButtonRef = new AtomicReference<>();
        AtomicReference<@Nullable Node> iconRef = new AtomicReference<>();
        AtomicReference<@Nullable Node> spinnerRef = new AtomicReference<>();
        AtomicReference<@Nullable TaskDialogPane> paneRef = new AtomicReference<>();
        AtomicReference<@Nullable TaskDialogPane> secondRef = new AtomicReference<>();
        ControlledTask firstTask = new ControlledTask();
        ControlledTask secondTask = new ControlledTask();
        try {
            onFxThread(() -> {
                previous.set(field.get(null));
                Decorator decorator = new Decorator(new StackPane(), stage -> { });
                new Scene(decorator.getRoot());
                field.set(null, decorator);
                TaskDialogPane pane = new TaskDialogPane(TaskCancellationAction.NORMAL);
                TaskDialogPane second = new TaskDialogPane(TaskCancellationAction.NORMAL);
                paneRef.set(pane);
                secondRef.set(second);
                ButtonBase tasksButton = decorator.getRoot().lookupAll(".jfx-decorator-button").stream()
                        .filter(node -> i18n("task.list").equals(node.getAccessibleText()))
                        .map(ButtonBase.class::cast).findFirst().orElseThrow();
                tasksButtonRef.set(tasksButton);
                iconRef.set(Objects.requireNonNull(tasksButton.getGraphic()));
                pane.setExecutor(firstTask.executor, false);
                return true;
            });
            firstTask.startAndAwait();
            onFxThread(() -> {
                TaskDialogPane pane = Objects.requireNonNull(paneRef.get());
                TaskDialogPane second = Objects.requireNonNull(secondRef.get());
                ButtonBase tasksButton = Objects.requireNonNull(tasksButtonRef.get());
                Node icon = Objects.requireNonNull(iconRef.get());

                Controllers.dialog(pane);
                assertEquals(TaskManager.Status.IDLE, TaskManager.getInstance().statusProperty().get());
                assertSame(icon, tasksButton.getGraphic());
                Node progress = pane.getCenter();
                pane.runInBackground();
                assertEquals(TaskManager.Status.RUNNING, TaskManager.getInstance().statusProperty().get());
                Node spinner = Objects.requireNonNull(tasksButton.getGraphic());
                assertInstanceOf(JFXSpinner.class, spinner);
                spinnerRef.set(spinner);
                pane.restore();
                pane.restore();
                assertEquals(TaskManager.Status.IDLE, TaskManager.getInstance().statusProperty().get());
                assertSame(icon, tasksButton.getGraphic());
                assertTrue(DialogUtils.isShowing(pane));
                assertSame(progress, pane.getCenter());
                @Nullable JFXDialogPane stack = (JFXDialogPane) pane.getProperties()
                        .get(DialogUtils.PROPERTY_PARENT_PANE_REF);
                assertNotNull(stack);
                assertEquals(1, stack.size());
                assertSame(pane, stack.peek().orElseThrow());
                assertEquals(1, firstTask.starts.get());

                second.setExecutor(secondTask.executor, false);
                return true;
            });
            secondTask.startAndAwait();
            onFxThread(() -> {
                TaskDialogPane pane = Objects.requireNonNull(paneRef.get());
                TaskDialogPane second = Objects.requireNonNull(secondRef.get());
                ButtonBase tasksButton = Objects.requireNonNull(tasksButtonRef.get());
                Node icon = Objects.requireNonNull(iconRef.get());
                Node spinner = Objects.requireNonNull(spinnerRef.get());

                Controllers.dialog(second);
                second.runInBackground();
                Node nextSpinner = Objects.requireNonNull(tasksButton.getGraphic());
                assertInstanceOf(JFXSpinner.class, nextSpinner);
                assertNotSame(spinner, nextSpinner);
                pane.runInBackground();
                pane.restore();
                assertEquals(TaskManager.Status.RUNNING, TaskManager.getInstance().statusProperty().get());
                assertSame(nextSpinner, tasksButton.getGraphic());

                AtomicInteger actions = new AtomicInteger();
                pane.runInBackground();
                assertFalse(pane.runOrDeferCompletionAction("Install", "Ready to install", actions::incrementAndGet));
                assertEquals(TaskManager.Status.RUNNING, TaskManager.getInstance().statusProperty().get());
                assertSame(nextSpinner, tasksButton.getGraphic());
                second.restore();
                assertEquals(TaskManager.Status.PENDING, TaskManager.getInstance().statusProperty().get());
                SVGPath pendingIcon = assertInstanceOf(SVGPath.class, tasksButton.getGraphic());
                assertEquals(SVG.PENDING.getPath(), pendingIcon.getContent());
                second.runInBackground();
                assertEquals(TaskManager.Status.RUNNING, TaskManager.getInstance().statusProperty().get());
                Node resumedSpinner = assertInstanceOf(JFXSpinner.class, tasksButton.getGraphic());
                assertNotSame(nextSpinner, resumedSpinner);
                pane.runPendingAction();
                assertEquals(1, actions.get());
                assertEquals(TaskManager.Status.RUNNING, TaskManager.getInstance().statusProperty().get());
                assertSame(resumedSpinner, tasksButton.getGraphic());

                assertFalse(second.runOrDeferCompletionAction("Install", "Ready to install", actions::incrementAndGet));
                assertEquals(TaskManager.Status.PENDING, TaskManager.getInstance().statusProperty().get());
                assertEquals(SVG.PENDING.getPath(), assertInstanceOf(SVGPath.class, tasksButton.getGraphic()).getContent());
                second.setExecutor(null);
                assertEquals(TaskManager.Status.IDLE, TaskManager.getInstance().statusProperty().get());
                assertSame(icon, tasksButton.getGraphic());
                return true;
            });
        } finally {
            firstTask.releaseUnchecked();
            secondTask.releaseUnchecked();
            onFxThread(() -> {
                @Nullable TaskDialogPane pane = paneRef.get();
                if (pane != null) {
                    DialogUtils.close(pane);
                    pane.setExecutor(null);
                }
                @Nullable TaskDialogPane second = secondRef.get();
                if (second != null) {
                    DialogUtils.close(second);
                    second.setExecutor(null);
                }
                field.set(null, previous.get());
                return true;
            });
        }
    }

    /// Verifies disabled cancellation remains disabled and an enabled action runs only once.
    @Test
    void cancellationHonorsActionAndWaitsForCompletion() throws Exception {
        ControlledTask task = new ControlledTask();
        TaskDialogPane pane = onFxThread(() -> {
            TaskDialogPane dialog = new TaskDialogPane(TaskCancellationAction.NO_CANCEL);
            dialog.setExecutor(task.executor, false);
            return dialog;
        });
        try {
            task.startAndAwait();
            onFxThread(() -> {
                @Nullable ButtonBase cancel = (ButtonBase) pane.lookup(".dialog-cancel");
                assertNotNull(cancel);
                assertTrue(cancel.isDisabled());
                cancel.fire();
                assertFalse(task.executor.isCancelled());
                pane.setCancel(null);
                assertTrue(cancel.isDisabled());
                AtomicInteger cancellations = new AtomicInteger();
                pane.setCancel(ignored -> cancellations.incrementAndGet());
                assertFalse(cancel.isDisabled());
                cancel.fire();
                cancel.fire();
                assertTrue(task.executor.isCancelled());
                assertEquals(1, cancellations.get());
                assertTrue(TaskManager.getInstance().getTasks().contains(pane));
                return true;
            });
            task.finish(false);
            onFxThread(() -> {
                assertFalse(TaskManager.getInstance().getTasks().contains(pane));
                return true;
            });
        } finally {
            task.releaseUnchecked();
        }
    }

    /// Verifies hidden work continues and its completion removes only its own dialog entry.
    @Test
    void backgroundTaskContinuesUntilCompletion() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch stopped = new CountDownLatch(1);
        AtomicInteger executions = new AtomicInteger();
        TaskExecutor executor = Task.runAsync(() -> {
            executions.incrementAndGet();
            entered.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
        }).executor();
        TaskDialogPane pane = onFxThread(() -> {
            TaskDialogPane dialog = new TaskDialogPane(TaskCancellationAction.NORMAL);
            dialog.setExecutor(executor);
            executor.addTaskListener(new TaskListener() {
                /// Signals after the pane's completion callback has been queued.
                @Override
                public void onStop(boolean success, TaskExecutor completed) {
                    stopped.countDown();
                }
            });
            StackPane container = new StackPane();
            new Scene(container);
            DialogUtils.show(container, dialog);
            executor.start();
            return dialog;
        });
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            onFxThread(() -> {
                AtomicInteger backgroundCalls = new AtomicInteger();
                pane.setOnBackground(backgroundCalls::incrementAndGet);
                Node progress = pane.getCenter();
                StackPane container = new StackPane();
                new Scene(container);
                for (int i = 0; i < 3; i++) {
                    pane.runInBackground();
                    pane.runInBackground();
                    assertEquals(TaskManager.Status.RUNNING, TaskManager.getInstance().statusProperty().get());
                    assertFalse(DialogUtils.isShowing(pane));
                    assertFalse(executor.isCancelled());
                    assertTrue(TaskManager.getInstance().getTasks().contains(pane));
                    // Reuse the same pane through the dialog stack used by Controllers.dialog.
                    DialogUtils.show(container, pane);
                    DialogUtils.show(container, pane);
                    assertEquals(TaskManager.Status.IDLE, TaskManager.getInstance().statusProperty().get());
                    pane.restore();
                    assertSame(progress, pane.getCenter());
                    @Nullable JFXDialogPane stack = (JFXDialogPane) pane.getProperties()
                            .get(DialogUtils.PROPERTY_PARENT_PANE_REF);
                    assertNotNull(stack);
                    assertEquals(1, stack.size());
                }
                assertEquals(1, backgroundCalls.get());
                pane.runInBackground();
                Label other = new Label("Another dialog");
                DialogUtils.show(container, other);
                return true;
            });
        } finally {
            release.countDown();
        }
        assertTrue(stopped.await(10, TimeUnit.SECONDS));
        onFxThread(() -> {
            assertFalse(TaskManager.getInstance().getTasks().contains(pane));
            assertFalse(DialogUtils.isShowing(pane));
            assertEquals(TaskManager.Status.IDLE, TaskManager.getInstance().statusProperty().get());
            pane.restore();
            assertFalse(DialogUtils.isShowing(pane));
            return true;
        });
        assertEquals(1, executions.get());
        assertNull(executor.getException());
    }

    /// Verifies hiding or restoring a queued dialog cannot start it ahead of background work.
    @Test
    void queuedDialogCanBeHiddenAndRestored() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger executions = new AtomicInteger();
        List<CompletableFuture<Boolean>> completions = new ArrayList<>();
        try {
            onFxThread(() -> {
                Field field = Controllers.class.getDeclaredField("decorator");
                field.setAccessible(true);
                @Nullable Object previous = field.get(null);
                Decorator decorator = new Decorator(new StackPane(), stage -> { });
                new Scene(decorator.getRoot());
                field.set(null, decorator);
                TaskDialogPane first = new TaskDialogPane(TaskCancellationAction.NORMAL);
                TaskDialogPane second = new TaskDialogPane(TaskCancellationAction.NORMAL);
                try {
                    first.setExecutor(Task.runAsync(() -> assertTrue(release.await(10, TimeUnit.SECONDS))).executor());
                    Controllers.dialog(first);
                    completions.add(first.startExecutor());
                    first.runInBackground();
                    second.setExecutor(Task.runAsync(executions::incrementAndGet).executor());
                    Controllers.dialog(second);
                    completions.add(second.startExecutor());
                    assertTrue(second.queuedProperty().get());
                    assertEquals(TaskManager.Status.RUNNING, TaskManager.getInstance().statusProperty().get());
                    second.runInBackground();
                    assertEquals(TaskManager.Status.RUNNING, TaskManager.getInstance().statusProperty().get());
                    assertFalse(DialogUtils.isShowing(second));
                    second.restore();
                    second.restore();
                    assertTrue(DialogUtils.isShowing(second));
                    assertTrue(second.queuedProperty().get());
                    assertEquals(0, executions.get());
                    second.runInBackground();
                    first.setExecutor(null);
                    assertEquals(TaskManager.Status.PENDING, TaskManager.getInstance().statusProperty().get());
                } finally {
                    DialogUtils.close(first);
                    DialogUtils.close(second);
                    first.setExecutor(null);
                    second.setExecutor(null);
                    field.set(null, previous);
                }
                return true;
            });
        } finally {
            release.countDown();
        }
        for (CompletableFuture<Boolean> completion : completions)
            assertTrue(completion.get(10, TimeUnit.SECONDS));
        assertEquals(1, executions.get());
    }

    /// Verifies both successful and failed completion remove hidden tasks from the list.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void completionRemovesHiddenTask(boolean success) throws Exception {
        ControlledTask task = new ControlledTask();
        TaskDialogPane pane = onFxThread(() -> {
            TaskDialogPane dialog = new TaskDialogPane(TaskCancellationAction.NO_CANCEL);
            dialog.setExecutor(task.executor, false);
            return dialog;
        });
        try {
            task.startAndAwait();
            onFxThread(() -> {
                assertTrue(TaskManager.getInstance().getTasks().contains(pane));
                StackPane container = new StackPane();
                new Scene(container);
                DialogUtils.show(container, pane);
                pane.runInBackground();
                assertEquals(TaskManager.Status.RUNNING, TaskManager.getInstance().statusProperty().get());
                assertThrows(UnsupportedOperationException.class,
                        () -> TaskManager.getInstance().getTasks().clear());
                return true;
            });
            task.finish(success);
            onFxThread(() -> {
                assertFalse(TaskManager.getInstance().getTasks().contains(pane));
                assertEquals(TaskManager.Status.IDLE, TaskManager.getInstance().statusProperty().get());
                return true;
            });
        } finally {
            task.releaseUnchecked();
        }
    }

    /// Verifies a visible task list switches from progress to a retained, single-use install action.
    @Test
    void backgroundCompletionWaitsForInstallAction() throws Exception {
        AtomicInteger installations = new AtomicInteger();
        ControlledTask task = new ControlledTask();
        TaskManagerPage page = onFxThread(() -> {
            TaskManagerPage result = new TaskManagerPage();
            new Scene(result, 600, 400);
            return result;
        });
        TaskDialogPane pane = onFxThread(() -> {
            TaskDialogPane dialog = new TaskDialogPane(TaskCancellationAction.NORMAL);
            dialog.setTitle("Example modpack");
            dialog.setExecutor(task.executor);
            StackPane container = new StackPane();
            new Scene(container);
            DialogUtils.show(container, dialog);
            return dialog;
        });
        try {
            task.startAndAwait();
            onFxThread(() -> {
                pane.runInBackground();
                page.applyCss();
                page.layout();
                assertFalse(page.lookupAll(".jfx-spinner").isEmpty());
                assertFalse(pane.runOrDeferCompletionAction(i18n("button.install"), i18n("modpack.install.ready"),
                        installations::incrementAndGet));
                return true;
            });
            task.finish(true);
            onFxThread(() -> {
                try {
                    assertEquals(0, installations.get());
                    assertFalse(DialogUtils.isShowing(pane));
                    assertTrue(TaskManager.getInstance().getTasks().contains(pane));
                    assertEquals(TaskManager.Status.PENDING, TaskManager.getInstance().statusProperty().get());
                    page.applyCss();
                    page.layout();
                    ButtonBase install = page.lookupAll(".jfx-button").stream()
                            .filter(ButtonBase.class::isInstance)
                            .map(ButtonBase.class::cast)
                            .filter(button -> i18n("button.install").equals(button.getText()))
                            .findFirst().orElseThrow();
                    assertTrue(page.lookupAll(".label").stream().anyMatch(node -> node instanceof Label label
                            && i18n("modpack.install.ready").equals(label.getText())));
                    assertTrue(page.lookupAll(".jfx-spinner").isEmpty());
                    install.fire();
                    pane.runPendingAction();
                    assertEquals(1, installations.get());
                    assertNull(pane.pendingActionProperty().get());
                    assertFalse(TaskManager.getInstance().getTasks().contains(pane));
                } finally {
                    pane.setExecutor(null);
                }
                return true;
            });
        } finally {
            task.releaseUnchecked();
        }
    }

    /// Verifies foreground completion, including a restored dialog, continues immediately.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void foregroundCompletionRunsImmediately(boolean restore) throws Exception {
        ControlledTask task = new ControlledTask();
        AtomicReference<@Nullable StackPane> containerRef = new AtomicReference<>();
        TaskDialogPane pane = onFxThread(() -> {
            TaskDialogPane dialog = new TaskDialogPane(TaskCancellationAction.NORMAL);
            dialog.setExecutor(task.executor);
            StackPane container = new StackPane();
            new Scene(container);
            containerRef.set(container);
            DialogUtils.show(container, dialog);
            return dialog;
        });
        try {
            task.startAndAwait();
            onFxThread(() -> {
                if (restore) {
                    pane.runInBackground();
                    DialogUtils.show(Objects.requireNonNull(containerRef.get()), pane);
                }
                AtomicInteger installations = new AtomicInteger();
                assertTrue(pane.runOrDeferCompletionAction("Install", "Ready to install", installations::incrementAndGet));
                assertEquals(1, installations.get());
                assertNull(pane.pendingActionProperty().get());
                return true;
            });
            task.finish(true);
            onFxThread(() -> {
                assertFalse(TaskManager.getInstance().getTasks().contains(pane));
                assertFalse(DialogUtils.isShowing(pane));
                return true;
            });
        } finally {
            task.releaseUnchecked();
        }
    }

    /// Verifies failed completion and detachment discard a deferred action without invoking it.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void unsuccessfulCompletionDiscardsPendingAction(boolean detach) throws Exception {
        AtomicInteger installations = new AtomicInteger();
        ControlledTask task = new ControlledTask();
        TaskDialogPane pane = onFxThread(() -> {
            TaskDialogPane dialog = new TaskDialogPane(TaskCancellationAction.NORMAL);
            dialog.setExecutor(task.executor);
            StackPane container = new StackPane();
            new Scene(container);
            DialogUtils.show(container, dialog);
            return dialog;
        });
        try {
            task.startAndAwait();
            onFxThread(() -> {
                pane.runInBackground();
                assertFalse(pane.runOrDeferCompletionAction("Install", "Ready to install", installations::incrementAndGet));
                if (detach)
                    pane.setExecutor(null);
                return true;
            });
            task.finish(false);
            onFxThread(() -> {
                assertNull(pane.pendingActionProperty().get());
                pane.runPendingAction();
                assertEquals(0, installations.get());
                assertFalse(TaskManager.getInstance().getTasks().contains(pane));
                assertEquals(TaskManager.Status.IDLE, TaskManager.getInstance().statusProperty().get());
                return true;
            });
        } finally {
            task.releaseUnchecked();
        }
    }

    /// Verifies late completion from a detached task cannot remove its replacement.
    @Test
    void staleCompletionDoesNotRemoveReplacement() throws Exception {
        ControlledTask previous = new ControlledTask();
        ControlledTask replacement = new ControlledTask();
        TaskDialogPane pane = onFxThread(() -> {
            TaskDialogPane dialog = new TaskDialogPane(null);
            dialog.setExecutor(previous.executor, false);
            return dialog;
        });
        try {
            previous.startAndAwait();
            onFxThread(() -> {
                // Register the replacement synchronously before the queued stop callback can run.
                previous.finish(true);
                pane.setExecutor(replacement.executor, false);
                replacement.startExecution();
                assertTrue(TaskManager.getInstance().getTasks().contains(pane));
                pane.setExecutor(replacement.executor, false);
                return true;
            });
            onFxThread(() -> {
                assertEquals(1, TaskManager.getInstance().getTasks().stream().filter(it -> it == pane).count());
                pane.setExecutor(null);
                assertFalse(TaskManager.getInstance().getTasks().contains(pane));
                return true;
            });
        } finally {
            previous.releaseUnchecked();
            replacement.releaseUnchecked();
        }
    }

    /// Verifies closing detached content cannot close an unrelated dialog or run its callback twice.
    @Test
    void closingHiddenDialogIsIdempotent() throws Exception {
        onFxThread(() -> {
            StackPane container = new StackPane();
            new Scene(container);
            Label first = new Label("First");
            Label second = new Label("Second");
            DialogUtils.show(container, first);
            DialogUtils.close(first);
            DialogUtils.show(container, second);
            DialogUtils.close(first);
            assertTrue(DialogUtils.isShowing(second));
            assertFalse(DialogUtils.isShowing(first));
            assertNull(first.getProperties().get(DialogUtils.PROPERTY_PARENT_PANE_REF));
            DialogUtils.close(second);
            return true;
        });
    }

    /// Executes an operation on the JavaFX thread and waits for its result.
    private static <T> T onFxThread(Callable<T> action) throws Exception {
        FutureTask<T> future = new FutureTask<>(action);
        Platform.runLater(future);
        return future.get(30, TimeUnit.SECONDS);
    }

    /// Runs under test control so each lifecycle phase can be observed deterministically.
    @NotNullByDefault
    private static final class ControlledTask extends Task<@Nullable Void> {

        /// The execution shared by the dialog and the test's lifecycle controls.
        private final TaskExecutor executor = executor();
        /// The number of start notifications delivered by the executor.
        private final AtomicInteger starts = new AtomicInteger();
        /// Signaled once the task body has entered after start listeners ran.
        private final CountDownLatch entered = new CountDownLatch(1);
        /// Keeps the task body active until released by the test.
        private final CountDownLatch release = new CountDownLatch(1);
        /// Signaled after completion listeners installed before start have run.
        private final CountDownLatch finished = new CountDownLatch(1);
        /// Whether the task should fail when released.
        private volatile boolean fail;

        /// Waits for release even if interrupted, restoring the interrupt status before exiting.
        @Override
        public void execute() throws Exception {
            entered.countDown();
            boolean interrupted = false;
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (true) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0)
                        fail("Timed out waiting for ControlledTask release");
                    try {
                        if (release.await(remaining, TimeUnit.NANOSECONDS))
                            break;
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
            } finally {
                if (interrupted)
                    Thread.currentThread().interrupt();
            }
            if (fail)
                throw new IOException("Expected failure");
        }

        /// Starts the attached executor after installing the test listener last.
        private void startExecution() {
            executor.addTaskListener(new TaskListener() {
                /// Counts starts synchronously, even if the worker has not yet entered the task body.
                @Override
                public void onStart() {
                    starts.incrementAndGet();
                }

                /// Signals after previously registered completion listeners have queued their FX callbacks.
                @Override
                public void onStop(boolean success, TaskExecutor completed) {
                    finished.countDown();
                }
            });
            executor.start();
        }

        /// Starts execution and waits for the task body to enter.
        private void startAndAwait() throws Exception {
            startExecution();
            assertTrue(entered.await(10, TimeUnit.SECONDS));
        }

        /// Releases the body with the requested outcome and waits until completion callbacks are queued.
        private void finish(boolean success) throws Exception {
            fail = !success;
            release.countDown();
            assertTrue(finished.await(10, TimeUnit.SECONDS));
        }

        /// Unblocks the task without waiting, for cleanup in finally blocks.
        private void releaseUnchecked() {
            release.countDown();
        }
    }
}
