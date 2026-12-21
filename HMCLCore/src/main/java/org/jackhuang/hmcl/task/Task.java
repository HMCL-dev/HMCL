// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.jackhuang.hmcl.event.EventManager;
import org.jackhuang.hmcl.util.Lang;
import org.jackhuang.hmcl.util.Pair;
import org.jackhuang.hmcl.util.Result;
import org.jackhuang.hmcl.util.function.ExceptionalBiConsumer;
import org.jackhuang.hmcl.util.function.ExceptionalBiFunction;
import org.jackhuang.hmcl.util.function.ExceptionalConsumer;
import org.jackhuang.hmcl.util.function.ExceptionalFunction;
import org.jackhuang.hmcl.util.function.ExceptionalRunnable;
import org.jackhuang.hmcl.util.function.ExceptionalSupplier;
import org.jetbrains.annotations.Contract;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// A unit of work that runs at most once. A completed task's outcome can be reused
/// as a root or child. Adding a listener or requesting cancellation before submission
/// reserves the task as a root.
///
/// Continuations are lazy. Callbacks follow the executor that produced the preceding
/// result or failure, falling back to the continuation's executor for a reused outcome
/// or rejected dispatch. An `Async` overload uses the supplied executor, follows the
/// same rule for `null`, and uses the task scheduler if the executor argument is omitted.
@NotNullByDefault
public abstract class Task<T extends @Nullable Object> {

    /// Atomically transitions a root from [State#NEW] to [State#READY].
    ///
    /// @see #state
    private static final VarHandle STATE_HANDLE;

    /// Atomically installs the task's execution binding.
    ///
    /// @see #executionBinding
    private static final VarHandle EXECUTION_BINDING;

    static {
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            STATE_HANDLE = lookup.findVarHandle(Task.class, "state", State.class);
            EXECUTION_BINDING = lookup.findVarHandle(Task.class, "executionBinding", Binding.class);
        } catch (NoSuchFieldException | IllegalAccessException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /// Optional name used for logging and display.
    private @Nullable TaskName name;

    /// Controls execution logging and visibility in the task list.
    private Task.Significance significance = Task.Significance.MAJOR;

    /// Reserves a root execution or marks this task as a child.
    ///
    /// @see #EXECUTION_BINDING
    private volatile @Nullable Binding executionBinding;

    /// Most recent execution state, initially [State#NEW].
    private volatile State state = State.NEW;

    /// Holds the return value in [State#SUCCEEDED] or the exception in [State#FAILED] or [State#CANCELLED].
    /// The volatile transition to the terminal state publishes this field.
    private @Nullable Object outcome;

    /// Creates an unsubmitted task.
    public Task() {
    }

    /// Returns the display name, or `null` if this task has no name.
    public @Nullable TaskName getName() {
        return name;
    }

    /// Sets the display name and returns this task. Passing `null` clears the name.
    @Contract("_ -> this")
    public Task<T> setName(@Nullable TaskName name) {
        this.name = name;
        return this;
    }

    /// Sets the display name and returns this task. Passing `null` clears the name.
    @Contract("_ -> this")
    public Task<T> setName(@Nullable String name) {
        this.name = name != null ? new TaskName.Simple(name) : null;
        return this;
    }

    /// Returns the class name followed by the display name in brackets, or the
    /// [Object#toString()] representation if this task has no name.
    @Override
    public String toString() {
        @Nullable TaskName name = getName();
        if (name == null) {
            return super.toString();
        }
        String className = getClass().getName();
        return className + "[" + name.text() + "]";
    }

    /// Returns the task name for logs and diagnostics, falling back to the task's string representation.
    final String displayName() {
        @Nullable TaskName name = getName();
        return name == null ? toString() : name.text();
    }

    /// Returns the logging and display policy for this task.
    public final Task.Significance getSignificance() {
        return significance;
    }

    /// Sets the logging and display policy and returns this task.
    @Contract("_ -> this")
    public final Task<T> setSignificance(Task.Significance significance) {
        this.significance = significance;
        return this;
    }

    /// Returns the executor requested for [#execute(TaskExecutionContext)], or `null` to
    /// inherit the executor running the parent task's body. A root task returning `null`
    /// runs on the task scheduler. The scheduler queries this method once per dispatch.
    ///
    /// @implSpec The default implementation returns `null`.
    @Nullable
    protected Executor getExecutor() {
        return null;
    }

    /// Computes the result. Use [TaskExecutionContext#run(Task)] to run a child with its own lifecycle.
    /// Acquire resources in the body and release them before returning or throwing. Cancellation
    /// or dispatch failure may prevent the body from running. Cancellation may also be observed
    /// after the body returns, so check it before committing irreversible changes.
    ///
    /// @implSpec Until all subclasses use the context API, the default implementation
    /// runs the legacy hooks and their child batches in this execution tree.
    public T execute(TaskExecutionContext context) throws Exception {
        legacyContext = context;
        try {
            if (doPreExecute())
                preExecute();

            childFailure = runLegacyChildren(context, getDependents());
            dependentsSucceeded = childFailure == null;
            if (childFailure != null && isRelyingOnDependents())
                throw childFailure;

            context.checkCancellation();
            execute();

            // Cleanup and rollback hooks need the batch outcome even on failure.
            childFailure = runLegacyChildren(context, getDependencies());
            dependenciesSucceeded = childFailure == null;
            if (doPostExecute())
                postExecute();
            if (childFailure != null && isRelyingOnDependencies())
                throw childFailure;

            // Legacy tasks with no explicit result return null.
            //noinspection DataFlowIssue
            return legacyResult;
        } finally {
            legacyContext = null;
            childFailure = null;
            // Legacy setters already forwarded each provisional value.
            resultConsumer = null;
        }
    }

    /// Runs one legacy batch, leaving its failure policy to the enclosing task.
    private static @Nullable Exception runLegacyChildren(TaskExecutionContext context, Collection<? extends Task<?>> children) {
        try {
            if (children.isEmpty())
                context.checkCancellation();
            else
                context.runAll(children);
            return null;
        } catch (Exception failure) {
            return failure;
        }
    }

    /// Execution shared with workers that report progress through legacy hooks.
    private volatile @Nullable TaskExecutionContext legacyContext;

    /// Value supplied by a legacy hook or one of its children.
    private @Nullable T legacyResult;

    /// Failure visible to a legacy hook that handles a child batch.
    private @Nullable Exception childFailure;

    /// Whether all children scheduled before the body succeeded.
    private boolean dependentsSucceeded;

    /// Whether all children scheduled after the body succeeded.
    private boolean dependenciesSucceeded;

    /// Receives results forwarded by legacy task chains.
    private @Nullable Consumer<? super @Nullable T> resultConsumer;

    /// Completion handlers registered on this individual task, including when it runs as a child.
    private volatile @Nullable EventManager<TaskEvent> onDone;

    /// Returns whether to invoke [#preExecute()] before reading [#getDependents()].
    public boolean doPreExecute() {
        return false;
    }

    /// Prepares the first child batch.
    public void preExecute() throws Exception {
    }

    /// Returns the children to run before [#execute()].
    public Collection<? extends Task<?>> getDependents() {
        return List.of();
    }

    /// Returns whether failure of the first batch prevents the body from running.
    public boolean isRelyingOnDependents() {
        return true;
    }

    /// Returns whether the first batch completed successfully.
    public boolean isDependentsSucceeded() {
        return dependentsSucceeded;
    }

    /// Runs the legacy body. New tasks should override [#execute(TaskExecutionContext)].
    public void execute() throws Exception {
        throw new UnsupportedOperationException("Task must implement an execute method");
    }

    /// Returns the children to run after [#execute()] succeeds.
    public Collection<? extends Task<?>> getDependencies() {
        return List.of();
    }

    /// Returns whether a failed second batch fails this task after [#postExecute()].
    public boolean isRelyingOnDependencies() {
        return true;
    }

    /// Returns whether the second batch completed successfully.
    public boolean isDependenciesSucceeded() {
        return dependenciesSucceeded;
    }

    /// Returns whether to invoke [#postExecute()] after the second batch.
    public boolean doPostExecute() {
        return false;
    }

    /// Finishes the legacy body, including cleanup after a failed second batch.
    public void postExecute() throws Exception {
    }

    /// Returns the pending legacy result or the published result of a successful task.
    public @Nullable T getResult() {
        return state == State.SUCCEEDED ? successfulResult() : legacyResult;
    }

    /// Sets the provisional result, which later hooks may replace.
    protected void setResult(@Nullable T result) {
        legacyResult = result;
        forwardResult(result);
    }

    /// Forwards the current value and subsequent legacy writes or the result of a context-based body.
    @Contract("_ -> this")
    public Task<T> storeTo(Consumer<? super @Nullable T> action) {
        resultConsumer = action;
        action.accept(getResult());
        return this;
    }

    /// Forwards a body result before publication so a failing consumer fails its source.
    final void forwardResult(@Nullable T result) {
        @Nullable Consumer<? super @Nullable T> consumer = resultConsumer;
        if (consumer != null)
            consumer.accept(result);
    }

    /// Returns the current child failure or the published failure in the legacy exception format.
    public final @Nullable Exception getException() {
        @Nullable Throwable failure = exceptionNowOrNull();
        if (failure == null)
            return childFailure;
        return failure instanceof Exception e ? e : new Exception(failure);
    }

    /// Observes cancellation from a running legacy body, including cancellation of an ancestor.
    protected final boolean isExecutionCancelled() {
        @Nullable TaskExecutionContext context = legacyContext;
        return context != null ? context.isCancelled() : Thread.currentThread().isInterrupted();
    }

    /// Returns this legacy task's reporter while its hooks are running.
    protected final TaskProgress progress() {
        return Objects.requireNonNull(legacyContext).progress();
    }

    /// Reports the number of completed units from a legacy hook.
    protected final void updateProgress(long count, long total) {
        progress().update(count, total);
    }

    /// Reports the fraction completed from a legacy hook.
    protected final void updateProgress(double fraction) {
        progress().update(fraction);
    }

    /// Adds items to the declared or inherited stage.
    protected final void addStageItems(int count) {
        Objects.requireNonNull(legacyContext).addStageItems(count);
    }

    /// Registers cleanup for this task without reserving it as a root.
    public synchronized EventManager<TaskEvent> onDone() {
        if (onDone == null)
            onDone = new EventManager<>();
        return onDone;
    }

    /// Runs the given tasks in order and returns the last result, or null for an empty sequence.
    public static Task<?> runSequentially(Task<?>... tasks) {
        return new Task<@Nullable Object>() {
            /// {@inheritDoc}
            @Override
            public @Nullable Object execute(TaskExecutionContext context) throws Exception {
                @Nullable Object result = null;
                for (Task<?> task : tasks)
                    result = context.run(task);
                return result;
            }
        }.setSignificance(Significance.MODERATE);
    }

    /// Runs this task as a root or reuses its completed outcome. An interrupted caller
    /// waits for its own submission to finish before reporting the interruption.
    /// A [SingleThreadExecutor] thread can service callbacks while waiting. Other callers
    /// running directly on a custom executor must leave a worker available if needed.
    /// Use [TaskExecutionContext#run(Task)] for children that need a waiting parent's worker.
    ///
    /// @throws Exception if execution fails, is cancelled, or the wait is interrupted
    /// @throws IllegalStateException if the task is already submitted and has not completed
    public final T run() throws Exception {
        @Nullable TaskExecution execution = submitOrReuse();
        return execution != null ? execution.run(this) : completedOutcome();
    }

    /// Starts this task asynchronously as a root if it has not been submitted.
    ///
    /// @return `true` if this call submitted the task, or `false` if it was already submitted
    public final boolean start() {
        @Nullable TaskExecution execution = tryRootSubmission();
        if (execution == null)
            return false;
        execution.start(this);
        return true;
    }

    /// Runs this task as a root or reuses its completed outcome and returns whether it succeeded.
    /// An interrupted caller waits for its own submission to finish and retains its interrupt status.
    ///
    /// @throws IllegalStateException if the task is already submitted and has not completed
    public final boolean test() {
        @Nullable TaskExecution execution = submitOrReuse();
        return execution != null ? execution.test(this) : state == State.SUCCEEDED;
    }

    /// Requests cooperative cancellation of this root and its children, including before submission.
    ///
    /// @throws IllegalStateException if this task was submitted as a child
    public final void cancel() {
        reserveRootIfUnbound().requireRootExecution().cancel();
    }

    /// Returns true as soon as [#cancel()] requests cancellation on this root, even before submission.
    /// An unreserved task returns false.
    ///
    /// @throws IllegalStateException if this task was submitted as a child
    /// @see #isCancelled()
    public final boolean isCancellationRequested() {
        @Nullable Binding binding = executionBinding;
        return binding != null && binding.requireRootExecution().isCancellationRequested();
    }

    /// Registers a listener for subsequent events in this root's execution tree and returns this task.
    /// Register before submitting the root to observe the entire execution.
    ///
    /// @throws IllegalStateException if this task was submitted as a child
    public final Task<T> addTaskListener(TaskListener listener) {
        Objects.requireNonNull(listener);
        reserveRootIfUnbound().requireRootExecution().addTaskListener(listener);
        return this;
    }

    /// Removes the first matching listener registration from this root's execution.
    ///
    /// @throws IllegalStateException if this task was submitted as a child
    public final void removeTaskListener(TaskListener listener) {
        @Nullable Binding binding = executionBinding;
        if (binding != null)
            binding.requireRootExecution().removeTaskListener(listener);
    }

    /// Sets the handler for unexpected runtime exceptions reported by [#start()] and [#test()].
    /// Pass null to clear the handler.
    public static void setUncaughtExceptionHandler(Thread.@Nullable UncaughtExceptionHandler handler) {
        TaskExecution.setUncaughtExceptionHandler(handler);
    }

    /// Returns the current execution state.
    public final State getState() {
        return state;
    }

    /// Returns true once this task, whether root or child, has completed with a [CancellationException].
    public final boolean isCancelled() {
        return state == State.CANCELLED;
    }

    /// Returns the successful result without waiting. A task with a nullable result type may return `null`.
    ///
    /// @throws IllegalStateException if the task is not in [State#SUCCEEDED]
    public final T resultNow() {
        State currentState = state;
        if (currentState != State.SUCCEEDED)
            throw new IllegalStateException("Task has not completed successfully: " + currentState);
        return successfulResult();
    }

    /// Returns the result without waiting, or `null` if the task has not succeeded or returned `null`.
    public final @Nullable T resultNowOrNull() {
        return state == State.SUCCEEDED ? successfulResult() : null;
    }

    /// Returns the recorded failure without waiting. Cancellation is recorded as a [CancellationException].
    ///
    /// @throws IllegalStateException unless the task is in [State#FAILED] or [State#CANCELLED]
    public final Throwable exceptionNow() {
        State currentState = state;
        if (!currentState.hasFailure())
            throw new IllegalStateException("Task has not failed: " + currentState);
        return (Throwable) Objects.requireNonNull(outcome);
    }

    /// Returns the recorded exception in [State#FAILED] or [State#CANCELLED], or `null` in any other state.
    public final @Nullable Throwable exceptionNowOrNull() {
        return state.hasFailure() ? (Throwable) outcome : null;
    }

    /// Applies `fn` to this task's successful result.
    public <U extends @Nullable Object> Task<U> thenApply(ExceptionalFunction<T, U, ?> fn) {
        return thenApplyAsync(null, fn);
    }

    /// Applies `fn` to the successful result on the task scheduler.
    public <U extends @Nullable Object> Task<U> thenApplyAsync(ExceptionalFunction<T, U, ?> fn) {
        return thenApplyAsync(Schedulers.defaultScheduler(), fn);
    }

    /// Applies `fn` to the successful result on the selected executor.
    public <U extends @Nullable Object> Task<U> thenApplyAsync(@Nullable Executor executor, ExceptionalFunction<T, U, ?> fn) {
        return mapSuccess(executor, fn);
    }

    /// Passes this task's successful result to `action`.
    public Task<@Nullable Void> thenAccept(ExceptionalConsumer<T, ?> action) {
        return thenAcceptAsync(null, action);
    }

    /// Passes the successful result to `action` on the task scheduler.
    public Task<@Nullable Void> thenAcceptAsync(ExceptionalConsumer<T, ?> action) {
        return thenAcceptAsync(Schedulers.defaultScheduler(), action);
    }

    /// Passes the successful result to `action` on the selected executor.
    public Task<@Nullable Void> thenAcceptAsync(@Nullable Executor executor, ExceptionalConsumer<T, ?> action) {
        return mapSuccess(executor, value -> {
            action.accept(value);
            return null;
        });
    }

    /// Runs `action` after this task succeeds.
    public Task<@Nullable Void> thenRun(ExceptionalRunnable<?> action) {
        return thenRunAsync(null, action);
    }

    /// Runs `action` on the task scheduler after success.
    public Task<@Nullable Void> thenRunAsync(ExceptionalRunnable<?> action) {
        return thenRunAsync(Schedulers.defaultScheduler(), action);
    }

    /// Runs `action` on the selected executor after success.
    public Task<@Nullable Void> thenRunAsync(@Nullable Executor executor, ExceptionalRunnable<?> action) {
        return mapSuccess(executor, ignored -> {
            action.run();
            return null;
        });
    }

    /// Supplies a new result after this task succeeds.
    public final <U extends @Nullable Object> Task<U> thenSupply(Callable<U> fn) {
        return thenSupplyAsync(null, fn);
    }

    /// Calls `fn` on the task scheduler after success.
    public final <U extends @Nullable Object> Task<U> thenSupplyAsync(Callable<U> fn) {
        return thenSupplyAsync(Schedulers.defaultScheduler(), fn);
    }

    /// Calls `fn` on the selected executor after success.
    public final <U extends @Nullable Object> Task<U> thenSupplyAsync(@Nullable Executor executor, Callable<U> fn) {
        Objects.requireNonNull(fn);
        return mapSuccess(executor, ignored -> fn.call());
    }

    /// Creates a task that transforms this task's successful result.
    private <U extends @Nullable Object> Task<U> mapSuccess(@Nullable Executor executor, ExceptionalFunction<T, U, ?> fn) {
        return new Task<U>() {
            /// {@inheritDoc}
            @Override
            public U execute(TaskExecutionContext context) throws Exception {
                return TaskExecution.runAfter(context, Task.this, executor, fn);
            }
        }.setName(getCaller()).setSignificance(Task.Significance.MODERATE);
    }

    /// Returns a task that runs `other` after this task succeeds and returns its result.
    ///
    /// @throws NullPointerException if `other` is null
    public final <U extends @Nullable Object> Task<U> thenCompose(Task<U> other) {
        Objects.requireNonNull(other);
        return new Task<U>() {
            /// {@inheritDoc}
            @Override
            public U execute(TaskExecutionContext context) throws Exception {
                TaskExecution.delegateTo(context, Task.this);
                return TaskExecution.delegateTo(context, other);
            }
        }.setName(getCaller()).setSignificance(Task.Significance.MODERATE);
    }

    /// Runs the task supplied by `fn` after this task succeeds.
    /// If `fn` returns `null`, the composed task fails with [NullPointerException].
    public final <U extends @Nullable Object> Task<U> thenCompose(ExceptionalSupplier<@NotNull Task<U>, ?> fn) {
        return thenComposeAsync(null, fn);
    }

    /// Like [#thenCompose(ExceptionalSupplier)], but calls `fn` on the task scheduler.
    public final <U extends @Nullable Object> Task<U> thenComposeAsync(ExceptionalSupplier<@NotNull Task<U>, ?> fn) {
        return thenComposeAsync(Schedulers.defaultScheduler(), fn);
    }

    /// Like [#thenCompose(ExceptionalSupplier)], but a non-null `executor` selects where `fn` runs.
    public final <U extends @Nullable Object> Task<U> thenComposeAsync(@Nullable Executor executor, ExceptionalSupplier<@NotNull Task<U>, ?> fn) {
        Objects.requireNonNull(fn);
        return composeAfterSuccess(executor, ignored -> fn.get()).setName(getCaller());
    }

    /// Maps the successful result to a child and runs it.
    /// If `fn` returns `null`, the composed task fails with [NullPointerException].
    /// Use [#thenComposeOptional(ExceptionalFunction)] if `fn` can return a null child.
    public <U extends @Nullable Object> Task<U> thenCompose(ExceptionalFunction<T, @NotNull Task<U>, ?> fn) {
        return thenComposeAsync(null, fn);
    }

    /// Like [#thenCompose(ExceptionalFunction)], but calls `fn` on the task scheduler.
    public <U extends @Nullable Object> Task<U> thenComposeAsync(ExceptionalFunction<T, @NotNull Task<U>, ?> fn) {
        return thenComposeAsync(Schedulers.defaultScheduler(), fn);
    }

    /// Like [#thenCompose(ExceptionalFunction)], but a non-null `executor` selects where `fn` runs.
    public <U extends @Nullable Object> Task<U> thenComposeAsync(@Nullable Executor executor, ExceptionalFunction<T, @NotNull Task<U>, ?> fn) {
        Objects.requireNonNull(fn);
        return composeAfterSuccess(executor, fn).setName(getCaller());
    }

    /// Runs the child selected by the callback and forwards its outcome.
    private <U extends @Nullable Object> Task<U> composeAfterSuccess(@Nullable Executor executor, ExceptionalFunction<T, @NotNull Task<U>, ?> fn) {
        return new Task<U>() {
            /// {@inheritDoc}
            @Override
            public U execute(TaskExecutionContext context) throws Exception {
                Task<U> next = TaskExecution.runAfter(context, Task.this, executor, fn);
                return TaskExecution.delegateTo(context, Objects.requireNonNull(next, "Task function returned null"));
            }
        }.setSignificance(Task.Significance.MODERATE);
    }

    /// Runs the selected child after success, or returns `null` if `fn` supplies no child.
    public <U extends @Nullable Object> Task<@Nullable U> thenComposeOptional(ExceptionalFunction<T, @Nullable Task<U>, ?> fn) {
        return thenComposeOptionalAsync(null, fn);
    }

    /// Selects an optional child on the task scheduler. A missing child yields `null`.
    public <U extends @Nullable Object> Task<@Nullable U> thenComposeOptionalAsync(ExceptionalFunction<T, @Nullable Task<U>, ?> fn) {
        return thenComposeOptionalAsync(Schedulers.defaultScheduler(), fn);
    }

    /// Selects an optional child on the callback executor. A missing child yields `null`.
    public <U extends @Nullable Object> Task<@Nullable U> thenComposeOptionalAsync(@Nullable Executor executor, ExceptionalFunction<T, @Nullable Task<U>, ?> fn) {
        Objects.requireNonNull(fn);
        return new Task<@Nullable U>() {
            /// {@inheritDoc}
            @Override
            public @Nullable U execute(TaskExecutionContext context) throws Exception {
                @Nullable Task<U> next = TaskExecution.runAfter(context, Task.this, executor, fn);
                return next == null ? null : TaskExecution.delegateTo(context, next);
            }
        }.setName(getCaller()).setSignificance(Task.Significance.MODERATE);
    }

    /// Observes this task's result or failure as in [#whenCompleteAsync(Executor, ExceptionalBiConsumer)].
    public final Task<T> whenComplete(ExceptionalBiConsumer<? super @Nullable T, ? super @Nullable Throwable, ?> action) {
        return whenCompleteAsync(null, action);
    }

    /// Observes this task's result or failure on the task scheduler.
    public final Task<T> whenCompleteAsync(ExceptionalBiConsumer<? super @Nullable T, ? super @Nullable Throwable, ?> action) {
        return whenCompleteAsync(Schedulers.defaultScheduler(), action);
    }

    /// Calls `action` with `(result, null)` or `(null, failure)`, including errors and cancellation.
    /// Forwards the source outcome on success. If the observer fails, its exception propagates
    /// on source success and is suppressed on a distinct source failure.
    /// Cancelling the continuation before it starts skips the observer.
    public Task<T> whenCompleteAsync(@Nullable Executor executor, ExceptionalBiConsumer<? super @Nullable T, ? super @Nullable Throwable, ?> action) {
        Objects.requireNonNull(action);
        return new Task<T>() {
            /// {@inheritDoc}
            @Override
            public T execute(TaskExecutionContext context) throws Exception {
                T value;
                try {
                    value = TaskExecution.delegateTo(context, Task.this);
                } catch (Throwable failure) {
                    try {
                        TaskExecution.delegateTo(context, executor, () -> {
                            action.accept(null, failure);
                            return null;
                        });
                    } catch (Throwable callbackFailure) {
                        if (callbackFailure != failure)
                            failure.addSuppressed(callbackFailure);
                    }
                    throw failure;
                }
                return TaskExecution.delegateTo(context, executor, () -> {
                    action.accept(value, null);
                    return value;
                });
            }
        }.setName(getCaller()).setSignificance(Task.Significance.MODERATE);
    }

    /// Maps this task's result or failure as in [#handleAsync(Executor, ExceptionalBiFunction)].
    public <U extends @Nullable Object> Task<U> handle(ExceptionalBiFunction<? super @Nullable T, ? super @Nullable Throwable, ? extends U, ?> fn) {
        return handleAsync(null, fn);
    }

    /// Maps this task's result or failure on the task scheduler.
    public <U extends @Nullable Object> Task<U> handleAsync(ExceptionalBiFunction<? super @Nullable T, ? super @Nullable Throwable, ? extends U, ?> fn) {
        return handleAsync(Schedulers.defaultScheduler(), fn);
    }

    /// Calls `fn` with `(result, null)` or `(null, failure)`, including errors and cancellation.
    /// The handler supplies the new result or failure. Cancelling the continuation before it starts
    /// skips the handler, and tree cancellation takes precedence over its returned value.
    public <U extends @Nullable Object> Task<U> handleAsync(@Nullable Executor executor, ExceptionalBiFunction<? super @Nullable T, ? super @Nullable Throwable, ? extends U, ?> fn) {
        Objects.requireNonNull(fn);
        return new Task<U>() {
            /// {@inheritDoc}
            @Override
            public U execute(TaskExecutionContext context) throws Exception {
                T value;
                try {
                    value = TaskExecution.delegateTo(context, Task.this);
                } catch (Throwable failure) {
                    return TaskExecution.delegateTo(context, executor, () -> fn.apply(null, failure));
                }
                return TaskExecution.delegateTo(context, executor, () -> fn.apply(value, null));
            }
        }.setName(getCaller()).setSignificance(Task.Significance.MODERATE);
    }

    /// Represents the result or any source failure as a [Result], including errors and child cancellation.
    /// Cancelling the root still prevents publication of the result.
    public Task<Result<T>> wrapResult() {
        //noinspection NullableProblems
        return handle((value, failure) -> failure == null ? Result.success(value) : Result.failure(failure));
    }

    /// Returns the stage this task declares when dispatched, or `null` to
    /// inherit its parent's stage. A root task returning `null` runs outside any stage.
    /// The stage covers this task and is inherited by children until they declare their own.
    /// The stage succeeds if this task succeeds, even if it recovers from a child failure.
    ///
    /// @implSpec The default implementation returns `null`.
    public @Nullable TaskStage getStage() {
        return null;
    }

    /// Returns a wrapper that declares `stage` around this task. Stages opened by
    /// this task during execution are nested inside `stage`.
    public Task<T> withStage(TaskStage stage) {
        Objects.requireNonNull(stage);
        return new Decorator<>(this, Task.Significance.MODERATE) {
            /// Returns the stage enclosing the wrapped task.
            @Override
            public TaskStage getStage() {
                return stage;
            }
        };
    }

    /// Returns the progress rows declared by this task in presentation order.
    public @Unmodifiable List<TaskStage.Hint> getStageHints() {
        return List.of();
    }

    /// Declares a separate progress row for each supplied stage.
    public Task<T> withStageHints(TaskStage... stages) {
        return withStageHints(Arrays.stream(stages).map(TaskStage.Hint::new).toList());
    }

    /// Declares the supplied progress rows in order.
    public Task<T> withStageHints(TaskStage.Hint... hints) {
        return withStageHints(List.of(hints));
    }

    /// Wraps this task with an immutable snapshot of the supplied progress rows.
    public Task<T> withStageHints(List<TaskStage.Hint> hints) {
        @Unmodifiable List<TaskStage.Hint> rows = List.copyOf(hints);
        return new Decorator<>(this, Task.Significance.MODERATE) {
            /// Returns the stage rows supplied to the wrapper.
            @Override
            public @Unmodifiable List<TaskStage.Hint> getStageHints() {
                return rows;
            }
        };
    }

    /// Returns a wrapper that reports one completed item in its inherited stage
    /// after obtaining this task's successful result.
    public Task<T> withCounter() {
        return new Decorator<>(this, Task.Significance.MINOR) {
            /// Reports the item after the source publishes its result.
            @Override
            void onSourceSuccess(TaskExecutionContext context) {
                context.completeStageItem();
            }
        };
    }

    /// Runs this task and reports estimated progress while waiting for `done`.
    /// The wrapper returns the original result once `done` is true.
    ///
    /// @param name display name for the wrapper, or `null` to leave it unnamed
    /// @param scale positive finite scale controlling the rate at which the estimate approaches its upper bound
    public Task<T> withFakeProgress(@Nullable TaskName name, BooleanSupplier done, double scale) {
        return new FakeProgressTask<>(this, done, scale).setName(name);
    }

    /// Creates a task that returns `value` when run.
    public static <V extends @Nullable Object> Task<V> completed(V value) {
        return new Task<V>() {
            /// {@inheritDoc}
            @Override
            public V execute(TaskExecutionContext context) {
                return value;
            }
        }.setSignificance(Task.Significance.MINOR);
    }

    /// Creates a task that throws `failure` when its body runs.
    ///
    /// @throws NullPointerException if `failure` is null
    public static <V extends @Nullable Object> Task<V> failed(Throwable failure) {
        Objects.requireNonNull(failure);
        return new Task<V>() {
            /// {@inheritDoc}
            @Override
            public V execute(TaskExecutionContext context) {
                throw rethrow(failure);
            }
        }.setSignificance(Task.Significance.MINOR);
    }

    /// Creates a task with no executor preference that runs `closure` and returns `null`.
    public static Task<@Nullable Void> runAsync(ExceptionalRunnable<?> closure) {
        return runAsync(null, closure);
    }

    /// Creates a task that runs `closure` and returns `null`, with an optional executor preference.
    public static Task<@Nullable Void> runAsync(@Nullable Executor executor, ExceptionalRunnable<?> closure) {
        return supplyAsync(executor, closure.toCallable());
    }

    /// Creates a task with no executor preference that returns the value of `callable`.
    public static <V extends @Nullable Object> Task<V> supplyAsync(Callable<V> callable) {
        return supplyAsync(null, callable);
    }

    /// Creates a task that returns the value of `callable`, with an optional executor preference.
    public static <V extends @Nullable Object> Task<V> supplyAsync(@Nullable Executor executor, Callable<V> callable) {
        return new Task<V>() {
            /// {@inheritDoc}
            @Override
            protected @Nullable Executor getExecutor() {
                return executor;
            }

            /// {@inheritDoc}
            @Override
            public V execute(TaskExecutionContext context) throws Exception {
                return callable.call();
            }
        }.setName(getCaller()).setSignificance(Task.Significance.MODERATE);
    }

    /// Creates a task that calls `fn` on its own thread and returns the supplied child's result.
    /// If `fn` returns `null`, the composed task fails with [NullPointerException].
    /// Use [#composeOptionalAsync(ExceptionalSupplier)] if `fn` can return a null child.
    public static <T extends @Nullable Object> Task<T> composeAsync(ExceptionalSupplier<@NotNull Task<T>, ?> fn) {
        return composeAsync(null, fn);
    }

    /// Like [#composeAsync(ExceptionalSupplier)], but a non-null `executor` selects where `fn` runs.
    public static <T extends @Nullable Object> Task<T> composeAsync(@Nullable Executor executor, ExceptionalSupplier<@NotNull Task<T>, ?> fn) {
        return new Task<T>() {
            /// {@inheritDoc}
            @Override
            public T execute(TaskExecutionContext context) throws Exception {
                Task<T> child = TaskExecution.delegateTo(context, executor, () -> {
                    context.checkCancellation();
                    return Objects.requireNonNull(fn.get(), "Task supplier returned null");
                });
                return TaskExecution.delegateTo(context, child);
            }
        }.setName(getCaller()).setSignificance(Task.Significance.MODERATE);
    }

    /// Calls `fn` on the composed task's thread and returns the supplied child's result.
    /// If `fn` returns `null`, the task succeeds with `null` without dispatching a child.
    public static <T extends @Nullable Object> Task<@Nullable T> composeOptionalAsync(ExceptionalSupplier<@Nullable Task<T>, ?> fn) {
        return new Task<@Nullable T>() {
            /// {@inheritDoc}
            @Override
            public @Nullable T execute(TaskExecutionContext context) throws Exception {
                @Nullable Task<T> next = fn.get();
                return next == null ? null : TaskExecution.delegateTo(context, next);
            }
        }.setName(getCaller()).setSignificance(Task.Significance.MODERATE);
    }

    /// Creates a task that waits for `future` and returns its result. Cancelling the root
    /// does not cancel the future or interrupt a running wait. Future cancellation propagates
    /// the original [CancellationException].
    public static <T extends @Nullable Object> Task<T> fromCompletableFuture(CompletableFuture<T> future) {
        Objects.requireNonNull(future);
        return new Task<T>() {
            /// {@inheritDoc}
            @Override
            public T execute(TaskExecutionContext context) throws Exception {
                try {
                    // Relay cancellation as a failure so get() preserves the original exception as its cause.
                    return future.copy().get();
                } catch (ExecutionException e) {
                    throw rethrow(Lang.resolveException(e));
                }
            }
        }.setSignificance(Task.Significance.MINOR);
    }

    /// Returns a task that runs all supplied children and collects successful results in array order.
    /// See [#allOf(Collection)]. The array is retained until execution.
    @SafeVarargs
    public static <T extends @Nullable Object> Task<List<T>> allOf(Task<? extends T>... tasks) {
        //noinspection NullableProblems
        return allOf(Arrays.asList(tasks));
    }

    /// Returns a task that runs the supplied children, waits for them all, and collects their results
    /// in iteration order. The returned list is mutable and is empty when there are no children.
    /// A child failure prevents publication of the result list and leaves successful siblings' results
    /// available through [#resultNow()]. Children may execute concurrently.
    ///
    /// The returned task retains the collection and snapshots its elements when execution starts.
    public static <T extends @Nullable Object> Task<List<T>> allOf(Collection<? extends Task<? extends T>> tasks) {
        //noinspection NullableProblems
        return new Task<List<T>>() {
            /// {@inheritDoc}
            @Override
            public List<T> execute(TaskExecutionContext context) throws Exception {
                return context.runAll(tasks);
            }
        }.setSignificance(Task.Significance.MINOR);
    }

    /// Returns a batch task that admits at most `maxConcurrency` independent branches at a time.
    /// The collection is snapshotted when execution starts. See [TaskExecutionContext#runAll(Collection, int)].
    ///
    /// @throws IllegalArgumentException if `maxConcurrency` is not positive
    public static <T extends @Nullable Object> Task<List<T>> allOf(Collection<? extends Task<? extends T>> tasks, int maxConcurrency) {
        if (maxConcurrency <= 0)
            throw new IllegalArgumentException("maxConcurrency must be positive");
        //noinspection NullableProblems
        return new Task<List<T>>() {
            /// {@inheritDoc}
            @Override
            public List<T> execute(TaskExecutionContext context) throws Exception {
                return context.runAll(tasks, maxConcurrency);
            }
        }.setSignificance(Task.Significance.MINOR);
    }

    /// Returns a task that waits for both children and pairs their results in argument order.
    /// The children may run concurrently. Failure of either child fails the combined task.
    public static <T extends @Nullable Object, U extends @Nullable Object> Task<Pair<T, U>> combine(Task<? extends T> task1, Task<? extends U> task2) {
        return new Task<Pair<T, U>>() {
            /// {@inheritDoc}
            @Override
            public Pair<T, U> execute(TaskExecutionContext context) throws Exception {
                //noinspection NullableProblems
                context.runAll(List.of(task1, task2));
                return Pair.pair(task1.resultNow(), task2.resultNow());
            }
        }.setSignificance(Task.Significance.MINOR);
    }

    /// A root's execution or the shared marker for tasks admitted as children.
    @NotNullByDefault
    private record Binding(@Nullable TaskExecution execution) {
        /// Children cannot be configured or submitted as roots.
        private static final Binding CHILD = new Binding(null);

        /// Returns the execution for a root-only operation.
        private TaskExecution requireRootExecution() {
            if (execution == null)
                throw new IllegalStateException("Task has been submitted as a child");
            return execution;
        }
    }

    /// Reserves an unbound task as a root or returns the existing binding.
    private Binding reserveRootIfUnbound() {
        @Nullable Binding current = executionBinding;
        if (current != null)
            return current;
        Binding root = new Binding(new TaskExecution());
        current = (@Nullable Binding) EXECUTION_BINDING.compareAndExchange(this, null, root);
        return current == null ? root : current;
    }

    /// Returns the execution to its first submitter, or null if another caller owns submission.
    private @Nullable TaskExecution tryRootSubmission() {
        if (state != State.NEW)
            return null;
        Binding binding = reserveRootIfUnbound();
        return binding != Binding.CHILD && STATE_HANDLE.compareAndSet(this, State.NEW, State.READY)
                ? binding.execution() : null;
    }

    /// Claims a root submission or returns null for an already published outcome.
    private @Nullable TaskExecution submitOrReuse() {
        @Nullable TaskExecution execution = tryRootSubmission();
        if (execution == null && !isDone())
            throw new IllegalStateException("Task is already submitted");
        return execution;
    }

    /// Returns whether this task was admitted as a child.
    final boolean isChild() {
        return executionBinding == Binding.CHILD;
    }

    /// Returns whether the execution has published its outcome.
    private boolean isDone() {
        State current = state;
        return current == State.SUCCEEDED || current.hasFailure();
    }

    /// Reserves a new child, or returns false if its published outcome can be reused.
    ///
    /// @throws IllegalStateException if the task is reserved or already executing
    final boolean tryMarkReadyAsChild() {
        if (EXECUTION_BINDING.compareAndSet(this, null, Binding.CHILD)) {
            state = State.READY;
            return true;
        }
        if (isDone())
            return false;
        throw new IllegalStateException("Task is reserved as a root or has already been submitted: " + displayName());
    }

    /// Returns the published result of a completed task or rethrows its recorded failure.
    final T completedOutcome() throws Exception {
        if (state == State.SUCCEEDED)
            return successfulResult();
        throw rethrow(exceptionNow());
    }

    /// Marks the task as running before start listeners are notified.
    final void markRunning() {
        state = State.RUNNING;
    }

    /// Reads the return value after the caller has observed [State#SUCCEEDED].
    @SuppressWarnings("unchecked")
    private T successfulResult() {
        //noinspection DataFlowIssue
        return (T) outcome;
    }

    /// Publishes the outcome with the terminal state.
    /// A null failure denotes success, including when the result is null.
    final void finish(@Nullable T result, @Nullable Throwable failure) {
        resultConsumer = null;
        legacyResult = null;
        if (failure == null) {
            outcome = result;
            state = State.SUCCEEDED;
        } else {
            outcome = failure;
            state = failure instanceof CancellationException ? State.CANCELLED : State.FAILED;
        }
        @Nullable EventManager<TaskEvent> handlers = onDone;
        if (handlers != null) {
            try {
                handlers.fireEvent(new TaskEvent(this, this, failure != null));
            } catch (Throwable e) {
                LOG.warning("Task completion handler failed", e);
            }
        }
    }

    /// Rethrows the original failure across task APIs that declare checked exceptions as [Exception].
    @SuppressWarnings("unchecked")
    static <E extends Throwable> RuntimeException rethrow(Throwable failure) throws E {
        throw (E) failure;
    }

    /// Controls execution logging and visibility in the task list.
    @NotNullByDefault
    public enum Significance {
        /// Logged and displayed as a task.
        MAJOR,
        /// Logged and hidden from the task list by default.
        MODERATE,
        /// Hidden from normal task logging and display.
        MINOR;

        /// Returns whether the executor should log task execution.
        public boolean shouldLog() {
            return this != Task.Significance.MINOR;
        }

        /// Returns whether the task should be displayed as a separate item.
        public boolean shouldShow() {
            return this == Task.Significance.MAJOR;
        }
    }

    /// Execution state published by the task executor.
    public enum State {
        /// The task has not been submitted.
        NEW,
        /// The task has been submitted and its body has not started.
        READY,
        /// Execution has started and the final outcome has yet to be published.
        RUNNING,
        /// The executor has published the successful result.
        SUCCEEDED,
        /// The executor has recorded a failure other than cancellation.
        FAILED,
        /// The executor has recorded a [CancellationException].
        CANCELLED;

        /// Returns whether a failure has been published for this state.
        private boolean hasFailure() {
            return this == FAILED || this == CANCELLED;
        }
    }

    /// Package skipped when locating the external task factory caller.
    private static final String PACKAGE_PREFIX = Task.class.getPackageName() + ".";

    /// Captures the first caller outside the task package for use as a task name.
    private static TaskName getCaller() {
        return StackWalker.getInstance().walk(stream -> {
            Iterator<StackWalker.StackFrame> it = stream.iterator();
            while (it.hasNext()) {
                StackWalker.StackFrame frame = it.next();
                if (!frame.getClassName().startsWith(PACKAGE_PREFIX)) {
                    return new TaskName.CallSite(frame.toStackTraceElement());
                }
            }
            return new TaskName.Simple("Unknown");
        });
    }

    /// A stage decorator that shares its source's executor when both run together.
    abstract static class Decorator<T extends @Nullable Object> extends Task<T> {
        /// The child whose executor and result this decorator shares.
        final Task<T> source;

        /// Wraps the source with the given logging and display policy.
        private Decorator(Task<T> source, Task.Significance significance) {
            this.source = source;
            setSignificance(significance);
        }

        /// Runs the source as a child in this decorator's stage.
        @Override
        public final T execute(TaskExecutionContext context) throws Exception {
            T result = context.run(source);
            onSourceSuccess(context);
            return result;
        }

        /// Called after the source succeeds and before this decorator returns its result.
        void onSourceSuccess(TaskExecutionContext context) {
        }
    }
}
