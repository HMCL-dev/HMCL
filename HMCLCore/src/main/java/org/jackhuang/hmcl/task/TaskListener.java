// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import java.util.EventListener;

/**
 *
 * @author huangyuhui
 */
public abstract class TaskListener implements EventListener {

    /**
     * Executed when a Task execution chain starts.
     */
    public void onStart() {
    }

    /**
     * Executed before the task's pre-execution and dependents execution.
     *
     * TaskState of this task is READY.
     *
     * @param task the task that gets ready.
     */
    public void onReady(Task<?> task) {
    }

    /**
     * Executed when the task's execution starts.
     *
     * TaskState of this task is RUNNING.
     *
     * @param task the task which is being run.
     */
    public void onRunning(Task<?> task) {
    }

    /**
     * Executed after the task's dependencies and post-execution finished.
     *
     * TaskState of the task is EXECUTED.
     *
     * @param task the task which finishes its work.
     */
    public void onFinished(Task<?> task) {
    }

    /**
     * Executed when an exception occurred during the task's execution.
     *
     * @param task the task which finishes its work.
     */
    public void onFailed(Task<?> task, Throwable throwable) {
        onFinished(task);
    }

    /**
     * Executed when the task execution chain stopped.
     *
     * @param success true if no error occurred during task execution.
     * @param executor the task executor with responsibility to the task execution.
     */
    public void onStop(boolean success, TaskExecutor executor) {
    }

    /// Receives each progress report on the reporting thread. Multiple workers may report
    /// concurrently for the same task. A retry may reduce the fraction.
    ///
    /// @param task the task reporting progress
    /// @param fraction the reported fraction between zero and one, inclusive
    public void onTaskProgress(Task<?> task, double fraction) {
    }

    /// Receives increments to the counts of a task's declared or inherited stage.
    /// Workers may report concurrently for the same stage. Each increment must be applied once.
    ///
    /// @param stage the nearest stage declared by the reporting task or its ancestors
    /// @param completedDelta the number of additional completed items
    /// @param totalDelta the number of additional items in the total
    public void onStageProgress(TaskStage stage, int completedDelta, int totalDelta) {
    }
}
