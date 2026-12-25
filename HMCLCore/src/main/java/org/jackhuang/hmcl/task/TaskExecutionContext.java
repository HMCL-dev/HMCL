// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executor;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Runs children in the current task's execution tree. Children inherit the current stage
/// unless they declare one. Use this context on the task body's thread during its invocation.
/// Workers contributing to the task may also check cancellation until its body returns.
///
/// A waiting worker can run descendant work scheduled on the same executor instance
/// or on a [SingleThreadExecutor] bound to its thread.
/// Synchronous child calls confined to a single worker share its call stack.
/// On constrained executors, avoid wait cycles between independent branches and release
/// resources that children need before waiting for them.
@NotNullByDefault
public sealed interface TaskExecutionContext permits TaskExecution.Context {
    /// Returns true if cancellation has been requested for this task tree or the calling thread
    /// is interrupted. This method preserves the thread's interrupted status.
    boolean isCancelled();

    /// Throws [CancellationException] if [#isCancelled()] is true.
    default void checkCancellation() {
        if (isCancelled())
            throw new CancellationException("Cancelled by user");
    }

    /// Returns the current task's progress reporter. Obtain it on the task's thread
    /// before sharing it with workers contributing to this task.
    TaskProgress progress();

    /// Adds `count` items to the total for the task's declared or inherited stage.
    /// A count of zero or a report outside a stage has no effect.
    ///
    /// @throws IllegalArgumentException if `count` is negative, even outside a stage
    void addStageItems(int count);

    /// Reports one completed item in the task's declared or inherited stage.
    /// Has no effect outside a stage.
    void completeStageItem();

    /// Runs a new child or reuses its completed outcome without repeating lifecycle events.
    /// Returns the value to the caller and preserves this task's choice of continuation executor.
    /// Checks cancellation first, leaving an unsubmitted child available for later use.
    ///
    /// @throws Exception if the child fails or execution is cancelled or interrupted
    /// @throws IllegalStateException if the child is already submitted or reserved as a root and has not completed
    <T extends @Nullable Object> T run(Task<T> task) throws Exception;

    /// Runs one child to completion. A reported failure, including an error or independent
    /// child cancellation, is logged.
    ///
    /// @return true if the child succeeded
    /// @throws CancellationException if this task tree is cancelled or the calling thread is interrupted
    default boolean tryRun(Task<?> task) {
        Objects.requireNonNull(task);
        try {
            run(task);
        } catch (Throwable failure) {
            return childExecutionSucceeded(task, failure);
        }
        return childExecutionSucceeded(task, null);
    }

    /// Runs independent children concurrently where their executors allow, reusing completed
    /// outcomes as in [#run(Task)]. A duplicate task instance or a child failure fails the
    /// batch. Other children can still run. The first observed failure is reported, with errors
    /// taking precedence.
    ///
    /// Cancellation or interruption stops admission. The batch waits for all admitted children
    /// and preserves the caller's interrupt status. Unsubmitted children remain available for reuse.
    ///
    /// @return a mutable list of successful results in the input's iteration order
    /// @throws InterruptedException if the calling thread is interrupted during admission or while waiting
    /// @throws Exception if a child fails or the task tree is cancelled
    <T extends @Nullable Object> List<T> runAll(Collection<? extends Task<? extends T>> tasks) throws Exception;

    /// Runs independent children with at most `maxConcurrency` unfinished branches admitted at once.
    /// A slot is refilled when any admitted branch finishes.
    /// Children must be able to finish without waiting for a sibling that has yet to be admitted.
    /// Result order and failure handling follow [#runAll(Collection)].
    ///
    /// @throws IllegalArgumentException if `maxConcurrency` is not positive
    <T extends @Nullable Object> List<T> runAll(Collection<? extends Task<? extends T>> tasks, int maxConcurrency) throws Exception;

    /// Runs the children as a batch and waits for all of them, even if one fails.
    /// A reported failure is logged as in [#tryRun(Task)].
    ///
    /// @return true if all children succeeded or none were supplied, false if execution reported a failure
    /// @throws CancellationException if this task tree is cancelled or the calling thread is interrupted
    default boolean tryRunAll(Collection<? extends Task<?>> tasks) {
        @Unmodifiable List<? extends Task<?>> children = List.copyOf(tasks);
        try {
            runAll(children);
        } catch (Throwable failure) {
            return childExecutionSucceeded(children, failure);
        }
        return childExecutionSucceeded(children, null);
    }

    /// Reports a child or batch failure and propagates cancellation or JVM errors before the caller continues.
    private boolean childExecutionSucceeded(Object children, @Nullable Throwable failure) {
        if (failure != null) {
            if (failure instanceof VirtualMachineError error)
                throw error;
            if (failure instanceof CancellationException cancelled && isCancelled())
                throw cancelled;
            LOG.warning("Child task failed: " + children, failure);
        }
        if (isCancelled())
            throw new CancellationException("Cancelled while waiting for child tasks");
        return failure == null;
    }

    /// Executes an action on the specified executor and returns its result without creating
    /// a task or sending lifecycle notifications. A `null` executor runs the action directly
    /// on the calling thread. An action targeting the current executor may also run inline.
    /// An already running task may call this method after cancellation to perform cleanup.
    ///
    /// @throws Exception if the action fails or the wait is interrupted
    <T extends @Nullable Object> T call(@Nullable Executor executor, Callable<T> action) throws Exception;
}
