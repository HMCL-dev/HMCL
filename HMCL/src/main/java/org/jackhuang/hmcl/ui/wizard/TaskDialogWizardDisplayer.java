// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.wizard;

import javafx.beans.property.StringProperty;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskListener;
import org.jackhuang.hmcl.ui.Controllers;
import org.jackhuang.hmcl.ui.construct.DialogCloseEvent;
import org.jackhuang.hmcl.ui.construct.MessageDialogPane.MessageType;
import org.jackhuang.hmcl.ui.construct.TaskDialogPane;
import org.jackhuang.hmcl.util.SettingsMap;
import org.jackhuang.hmcl.util.StringUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.Queue;
import java.util.concurrent.CancellationException;

import static org.jackhuang.hmcl.ui.FXUtils.runInFX;
import static org.jackhuang.hmcl.util.i18n.I18n.i18n;

/// Displays a wizard's task in a progress dialog and reports its outcome.
@NotNullByDefault
public abstract class TaskDialogWizardDisplayer extends AbstractWizardDisplayer {

    /// Creates a displayer with the queue drained by [#onCancel()].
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
            task.addTaskListener(new TaskListener() {
                @Override
                public void onExecutionFinished(Task<?> finishedTask, boolean success) {
                    @Nullable Throwable failure = success ? null : finishedTask.exceptionNowOrNull();
                    if (cleanup != null) {
                        try {
                            cleanup.cleanup();
                        } catch (Throwable cleanupFailure) {
                            if (failure == null || failure instanceof CancellationException) {
                                failure = cleanupFailure;
                            } else if (failure != cleanupFailure) {
                                failure.addSuppressed(cleanupFailure);
                            }
                        }
                    }
                    @Nullable Throwable completedFailure = failure;
                    runInFX(() -> {
                        if (success && completedFailure == null) {
                            if (settings.get("success_message") instanceof String successMessage)
                                Controllers.dialog(successMessage, null, MessageType.SUCCESS, () -> onEnd());
                            else if (!settings.containsKey("forbid_success_message"))
                                Controllers.dialog(i18n("message.success"), null, MessageType.SUCCESS, () -> onEnd());
                        } else {
                            if (completedFailure == null) {
                                onEnd();
                                return;
                            }

                            if (completedFailure instanceof CancellationException) {
                                onEnd();
                                return;
                            }

                            @Nullable Throwable oom = completedFailure instanceof OutOfMemoryError
                                    ? completedFailure
                                    : completedFailure.getCause();
                            if (oom instanceof OutOfMemoryError outOfMemoryError) {
                                try {
                                    Controllers.dialog(StringUtils.getStackTrace(outOfMemoryError), null, MessageType.ERROR, () -> onEnd());
                                } catch (OutOfMemoryError ignored) {
                                    onEnd();
                                }
                                return;
                            }

                            String appendix = StringUtils.getStackTrace(completedFailure);
                            WizardProvider.@Nullable FailureCallback failureCallback = settings.get(WizardProvider.FailureCallback.KEY);
                            if (failureCallback != null && completedFailure instanceof Exception exception)
                                failureCallback.onFail(settings, exception, () -> onEnd());
                            else if (settings.get("failure_message") instanceof String failureMessage)
                                Controllers.dialog(appendix, failureMessage, MessageType.ERROR, () -> onEnd());
                            else if (!settings.containsKey("forbid_failure_message"))
                                Controllers.dialog(appendix, i18n("wizard.failed"), MessageType.ERROR, () -> onEnd());
                        }

                    });
                }
            });
            pane.setTask(task);
            Controllers.dialog(pane);
            pane.startTask();
        });
    }
}
