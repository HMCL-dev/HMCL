// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.wizard;

import javafx.beans.property.StringProperty;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskListener;
import org.jackhuang.hmcl.ui.Controllers;
import org.jackhuang.hmcl.ui.construct.DialogCloseEvent;
import org.jackhuang.hmcl.ui.construct.MessageDialogPane.MessageType;
import org.jackhuang.hmcl.ui.construct.TaskDialogPane;
import org.jackhuang.hmcl.util.Lang;
import org.jackhuang.hmcl.util.SettingsMap;
import org.jackhuang.hmcl.util.StringUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.Queue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.jackhuang.hmcl.ui.FXUtils.runInFX;
import static org.jackhuang.hmcl.util.i18n.I18n.i18n;

/// Displays a wizard's root task and releases its optional resources after execution stops.
@NotNullByDefault
public abstract class TaskDialogWizardDisplayer extends AbstractWizardDisplayer {

    /// Tracks tasks and threads cancelled when this wizard closes.
    public TaskDialogWizardDisplayer(Queue<Object> cancelQueue) {
        super(cancelQueue);
    }

    /// Displays a task and releases its optional resources after execution stops.
    @Override
    public void handleTask(SettingsMap settings, Task<?> task) {
        WizardProvider.@Nullable TaskCleanup cleanup = settings.remove(WizardProvider.TaskCleanup.KEY);
        TaskDialogPane pane = new TaskDialogPane(it -> {
            if (cleanup != null) {
                // Keep the installation modal until cleanup has released its repository draft.
                it.setCancel(null);
                return;
            }
            it.fireEvent(new DialogCloseEvent());
            onEnd();
        });
        pane.setOnBackground(this::onEnd);

        pane.setTitle(i18n("message.doing"));
        if (settings.containsKey("title")) {
            @Nullable Object title = settings.get("title");
            if (title instanceof StringProperty titleProperty)
                pane.titleProperty().bind(titleProperty);
            else if (title instanceof String titleMessage)
                pane.setTitle(titleMessage);
        }

        runInFX(() -> {
            AtomicBoolean cleanedUp = new AtomicBoolean();
            AtomicReference<@Nullable Throwable> cleanupFailureRef = new AtomicReference<>();
            Runnable runCleanup = () -> {
                if (cleanup != null && cleanedUp.compareAndSet(false, true)) {
                    try {
                        cleanup.cleanup();
                    } catch (Throwable failure) {
                        cleanupFailureRef.set(failure);
                    }
                }
            };
            if (cleanup != null) {
                task.addTaskListener(new TaskListener() {
                    /// Releases task-owned resources before dialog dismissal and queue handoff.
                    @Override
                    public void onExecutionFinished(Task<?> finishedTask, boolean success) {
                        runCleanup.run();
                    }
                });
            }
            pane.setTask(task);
            Controllers.dialog(pane);
            pane.startTask().whenComplete((success, rejected) -> {
                boolean succeeded = Boolean.TRUE.equals(success);
                @Nullable Throwable failure = succeeded
                        ? null
                        : (rejected != null ? Lang.resolveException(rejected) : task.exceptionNowOrNull());
                if (cleanup != null && !cleanedUp.get()) {
                    Schedulers.io().execute(() -> {
                        runCleanup.run();
                        @Nullable Throwable completedFailure = mergeCleanupFailure(failure, cleanupFailureRef.get());
                        runInFX(() -> showResult(settings, succeeded && completedFailure == null, completedFailure));
                    });
                    return;
                }
                @Nullable Throwable completedFailure = mergeCleanupFailure(failure, cleanupFailureRef.get());
                runInFX(() -> showResult(settings, succeeded && completedFailure == null, completedFailure));
            });
        });
    }

    /// Combines a task failure with an optional cleanup failure, preserving non-cancellation causes.
    private static @Nullable Throwable mergeCleanupFailure(@Nullable Throwable failure, @Nullable Throwable cleanupFailure) {
        if (cleanupFailure == null)
            return failure;
        if (failure == null || failure instanceof CancellationException)
            return cleanupFailure;
        if (failure != cleanupFailure)
            failure.addSuppressed(cleanupFailure);
        return failure;
    }

    /// Reports the outcome after the progress dialog closes, including rejection before execution.
    private void showResult(SettingsMap settings, boolean success, @Nullable Throwable failure) {
        if (success) {
            if (settings.get("success_message") instanceof String message)
                Controllers.dialog(message, null, MessageType.SUCCESS, this::onEnd);
            else if (!settings.containsKey("forbid_success_message"))
                Controllers.dialog(i18n("message.success"), null, MessageType.SUCCESS, this::onEnd);
            return;
        }

        if (failure == null || failure instanceof CancellationException) {
            onEnd();
            return;
        }

        @Nullable Throwable cause = failure instanceof OutOfMemoryError ? failure : failure.getCause();
        if (cause instanceof OutOfMemoryError error) {
            try {
                Controllers.dialog(StringUtils.getStackTrace(error), null, MessageType.ERROR, this::onEnd);
            } catch (OutOfMemoryError ignored) {
                onEnd();
            }
            return;
        }

        WizardProvider.@Nullable FailureCallback callback = settings.get(WizardProvider.FailureCallback.KEY);
        if (callback != null && failure instanceof Exception exception)
            callback.onFail(settings, exception, this::onEnd);
        else if (settings.get("failure_message") instanceof String message)
            Controllers.dialog(StringUtils.getStackTrace(failure), message, MessageType.ERROR, this::onEnd);
        else if (!settings.containsKey("forbid_failure_message"))
            Controllers.dialog(StringUtils.getStackTrace(failure), i18n("wizard.failed"), MessageType.ERROR, this::onEnd);
    }
}
