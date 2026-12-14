// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import com.google.gson.JsonParseException;
import org.jackhuang.hmcl.util.Lang;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.Collections;
import java.util.concurrent.*;

import static org.jackhuang.hmcl.util.Lang.*;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/**
 *
 * @author huangyuhui
 */
public final class AsyncTaskExecutor extends TaskExecutor {

    private CompletableFuture<Boolean> future;

    public AsyncTaskExecutor(Task<?> task) {
        super(task);
    }

    /// Starts execution and notifies stop listeners once with the root task's final outcome.
    @Override
    public TaskExecutor start() {
        taskListeners.forEach(TaskListener::onStart);
        future = executeTasksExceptionally(null, Collections.singleton(firstTask))
                .handleAsync((unused, throwable) -> {
                    @Nullable Throwable failure = resolveException(throwable);
                    // A handler may have recovered a child failure.
                    exception = failure == null ? null : asException(failure);
                    boolean success = failure == null;
                    for (TaskListener listener : taskListeners)
                        failure = notifyListener(failure, () -> listener.onStop(success, this));

                    if (failure == null)
                        return true;
                    if (success || !(failure instanceof Exception e)) {
                        // A listener failure after success does not change the task result.
                        reportUncaughtFailure(failure);
                    } else if (e instanceof CancellationException) {
                        if (e.getSuppressed().length > 0)
                            LOG.warning("Additional failures occurred during task cancellation", e);
                    } else {
                        LOG.warning("An exception occurred in task execution", e);
                        if (e instanceof RuntimeException &&
                                !(e instanceof JsonParseException) &&
                                !(e instanceof RejectedExecutionException) &&
                                uncaughtExceptionHandler != null) {
                            uncaughtExceptionHandler.uncaughtException(Thread.currentThread(), e);
                        }
                    }
                    return success;
                })
                .exceptionally(e -> {
                    Lang.handleUncaughtException(resolveException(e));
                    return false;
                });
        return this;
    }

    @Override
    public boolean test() {
        start();
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException ignore) {
            // We have dealt with ExecutionException in exception handling and uncaught exception handler.
        } catch (CancellationException e) {
            LOG.info("Task " + firstTask + " has been cancelled.", e);
        }
        return false;
    }

    /// Requests cancellation, including before execution starts. Cancellation before start prevents
    /// task bodies from executing, but the executor must still be started to deliver stop notifications.
    /// Already running task bodies may finish before execution observes the request.
    @Override
    public synchronized void cancel() {
        cancelled = true;
    }

    /// Runs the group concurrently and propagates any failure through the returned future.
    private CompletableFuture<?> executeTasksExceptionally(@Nullable Task<?> parentTask, @Nullable Collection<? extends Task<?>> tasks) {
        if (tasks == null || tasks.isEmpty())
            return CompletableFuture.completedFuture(null);

        return CompletableFuture.completedFuture(null)
                .thenComposeAsync(unused -> {
                    if (isCancelled()) {
                        for (Task<?> task : tasks) task.setException(new CancellationException());
                        return CompletableFuture.runAsync(this::checkCancellation);
                    }

                    return CompletableFuture.allOf(tasks.stream()
                            .map(task -> CompletableFuture.completedFuture(null)
                                    .thenComposeAsync(unused2 -> executeTask(parentTask, task))
                            ).toArray(CompletableFuture<?>[]::new));
                });
    }

    private CompletableFuture<Exception> executeTasks(Task<?> parentTask, Collection<? extends Task<?>> tasks) {
        return executeTasksExceptionally(parentTask, tasks)
                .thenApplyAsync(unused -> (Exception) null)
                .exceptionally(throwable -> {
                    Throwable resolved = resolveException(throwable);
                    if (resolved instanceof Exception) {
                        return (Exception) resolved;
                    } else {
                        // If an error occurred, we just rethrow it.
                        throw new CompletionException(throwable);
                    }
                });
    }

    /// Tracks a future-backed task and its nested executions.
    private <T> CompletableFuture<T> executeCompletableFutureTask(@Nullable Task<?> parentTask, CompletableFutureTask<T> task) {
        return CompletableFuture.completedFuture(null)
                .thenComposeAsync(unused -> {
                    checkCancellation();

                    task.setCancelled(this::isCancelled);
                    task.setState(Task.TaskState.READY);
                    if (task.getStage() != null) {
                        task.setInheritedStage(task.getStage());
                    } else if (parentTask != null) {
                        task.setInheritedStage(parentTask.getInheritedStage());
                    }

                    if (task.getSignificance().shouldLog())
                        LOG.trace("Executing task: " + task.displayName());

                    taskListeners.forEach(it -> it.onReady(task));

                    return task.getFuture(new TaskCompletableFuture() {
                        @Override
                        public <T2> CompletableFuture<T2> one(Task<T2> subtask) {
                            return executeTask(task, subtask);
                        }

                        @Override
                        public CompletableFuture<?> all(Collection<Task<?>> tasks) {
                            return executeTasksExceptionally(task, tasks);
                        }
                    });
                })
                .thenApplyAsync(result -> {
                    checkCancellation();

                    task.setResult(result);
                    return result;
                });
    }

    /// Runs the task body between its dependents and dependencies.
    private <T> CompletableFuture<T> executeNormalTask(@Nullable Task<?> parentTask, Task<T> task) {
        return CompletableFuture.completedFuture(null)
                .thenComposeAsync(unused -> {
                    checkCancellation();

                    task.setCancelled(this::isCancelled);
                    task.setState(Task.TaskState.READY);
                    if (task.getStage() != null) {
                        task.setInheritedStage(task.getStage());
                    } else if (parentTask != null) {
                        task.setInheritedStage(parentTask.getInheritedStage());
                    }
                    task.setNotifyPropertiesChanged(() -> taskListeners.forEach(it -> it.onPropertiesUpdate(task)));

                    if (task.getSignificance().shouldLog())
                        LOG.trace("Executing task: " + task.displayName());

                    taskListeners.forEach(it -> it.onReady(task));

                    if (task.doPreExecute()) {
                        return CompletableFuture.runAsync(wrap(task::preExecute), task.getExecutor());
                    } else {
                        return CompletableFuture.completedFuture(null);
                    }
                })
                .thenComposeAsync(unused -> executeTasks(task, task.getDependents()))
                .thenComposeAsync(dependentsException -> {
                    boolean isDependentsSucceeded = dependentsException == null;

                    if (isDependentsSucceeded) {
                        task.setDependentsSucceeded();
                    } else {
                        task.setException(dependentsException);

                        if (task.isRelyingOnDependents()) {
                            rethrow(dependentsException);
                        }
                    }

                    return CompletableFuture.runAsync(wrap(() -> {
                        // Cancellation may arrive while waiting for predecessors or the executor.
                        if (isDependentsSucceeded)
                            checkCancellation();
                        task.setState(Task.TaskState.RUNNING);
                        taskListeners.forEach(it -> it.onRunning(task));
                        task.execute();
                    }), task.getExecutor()).whenComplete((unused, throwable) -> {
                        task.setState(Task.TaskState.EXECUTED);
                        rethrow(throwable);
                    });
                })
                .thenComposeAsync(unused -> executeTasks(task, task.getDependencies()))
                .thenComposeAsync(dependenciesException -> {
                    boolean isDependenciesSucceeded = dependenciesException == null;

                    if (isDependenciesSucceeded)
                        task.setDependenciesSucceeded();

                    if (task.doPostExecute()) {
                        return CompletableFuture.runAsync(wrap(task::postExecute), task.getExecutor())
                                .thenApply(unused -> dependenciesException);
                    } else {
                        return CompletableFuture.completedFuture(dependenciesException);
                    }
                })
                .thenApplyAsync(dependenciesException -> {
                    boolean isDependenciesSucceeded = dependenciesException == null;

                    if (!isDependenciesSucceeded) {
                        LOG.error("Subtasks failed for " + task.displayName());
                        task.setException(dependenciesException);
                        if (task.isRelyingOnDependencies()) {
                            rethrow(dependenciesException);
                        }
                    }

                    checkCancellation();
                    return task.getResult();
                });
    }

    /// Delivers one completion notification per task, treating interruption as cancellation.
    private <T> CompletableFuture<T> executeTask(@Nullable Task<?> parentTask, Task<T> task) {
        CompletableFuture<T> future = task instanceof CompletableFutureTask<T> futureTask
                ? executeCompletableFutureTask(parentTask, futureTask)
                : executeNormalTask(parentTask, task);
        return future.handle((result, throwable) -> {
            if (throwable == null) {
                handleSuccess(task);
                return result;
            }

            Throwable failure = resolveException(throwable);
            if (failure instanceof InterruptedException interrupted) {
                CancellationException cancellation = new CancellationException(interrupted.getMessage());
                cancellation.initCause(interrupted);
                failure = cancellation;
            }
            handleFailure(task, failure);
            throw new CompletionException(failure);
        });
    }

    /// Retains the original cause when storing a failure in the exception-based task API.
    private static Exception asException(Throwable failure) {
        return failure instanceof Exception e ? e : new Exception(failure);
    }

    /// Reports listener failures separately from the completed task's result.
    private void handleSuccess(Task<?> task) {
        if (task.getSignificance().shouldLog())
            LOG.trace("Task finished: " + task.displayName());

        @Nullable Throwable failure;
        try {
            failure = notifyListener(null, () -> task.fireDoneEvent(this, false));
            for (TaskListener listener : taskListeners)
                failure = notifyListener(failure, () -> listener.onFinished(task));
        } finally {
            task.setState(Task.TaskState.SUCCEEDED);
        }
        if (failure != null)
            reportUncaughtFailure(failure);
    }

    /// Keeps failures in the uncaught exception handler from changing a completed task's outcome.
    private static void reportUncaughtFailure(Throwable failure) {
        try {
            Lang.handleUncaughtException(failure);
        } catch (Throwable handlerFailure) {
            if (handlerFailure != failure)
                failure.addSuppressed(handlerFailure);
            LOG.warning("Uncaught exception handler failed", failure);
        }
    }

    /// Records a failed task and notifies listeners before its parent resumes.
    private void handleFailure(Task<?> task, Throwable failure) {
        Exception stored = asException(failure);
        task.setException(stored);
        exception = stored;

        if (task.getSignificance().shouldLog() && failure instanceof Exception) {
            if (failure instanceof CancellationException)
                LOG.trace("Task aborted: " + task.displayName());
            else
                LOG.trace("Task failed: " + task.displayName(), failure);
        }
        try {
            notifyListener(failure, () -> task.fireDoneEvent(this, true));
            for (TaskListener listener : taskListeners)
                notifyListener(failure, () -> listener.onFailed(task, failure));
        } finally {
            task.setState(Task.TaskState.FAILED);
        }
    }

    /// Returns the first failure and attaches subsequent listener failures to it.
    private static @Nullable Throwable notifyListener(@Nullable Throwable failure, Runnable notification) {
        try {
            notification.run();
        } catch (Throwable listenerFailure) {
            if (failure == null)
                return listenerFailure;
            if (listenerFailure != failure)
                failure.addSuppressed(listenerFailure);
        }
        return failure;
    }

    private void checkCancellation() {
        if (isCancelled()) {
            throw new CancellationException("Cancelled by user");
        }
    }

    private static Thread.UncaughtExceptionHandler uncaughtExceptionHandler = null;

    public static void setUncaughtExceptionHandler(Thread.UncaughtExceptionHandler uncaughtExceptionHandler) {
        AsyncTaskExecutor.uncaughtExceptionHandler = uncaughtExceptionHandler;
    }
}
