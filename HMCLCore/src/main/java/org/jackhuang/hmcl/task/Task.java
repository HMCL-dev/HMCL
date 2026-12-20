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

import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.function.*;
import java.util.stream.Collectors;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/**
 * Disposable task.
 *
 * @author huangyuhui
 */
public abstract class Task<T> {

    /// Controls execution logging and task list visibility.
    private Task.Significance significance = Task.Significance.MAJOR;

    /// Returns this task's significance, which defaults to [Task.Significance#MAJOR].
    public final Task.Significance getSignificance() {
        return significance;
    }

    /// Sets the significance and returns this task for chaining.
    public final Task<T> setSignificance(Task.Significance significance) {
        this.significance = significance;
        return this;
    }

    // cancel
    private BooleanSupplier cancelled;

    final void setCancelled(BooleanSupplier cancelled) {
        this.cancelled = cancelled;
    }

    protected final boolean isCancelled() {
        if (Thread.interrupted()) {
            Thread.currentThread().interrupt();
            return true;
        }

        return cancelled != null && cancelled.getAsBoolean();
    }

    /// The effective stage assigned by the executor, or null outside a stage.
    private @Nullable TaskStage inheritedStage;

    /// Returns the stage declared by this task, or null to inherit its parent's stage.
    public @Nullable TaskStage getStage() {
        return null;
    }

    /// Returns the nearest stage declared by this task or its ancestors during execution.
    public @Nullable TaskStage getInheritedStage() {
        return inheritedStage;
    }

    /// Resolves the effective stage before listeners are notified.
    final void inheritStage(@Nullable Task<?> parent) {
        @Nullable TaskStage declared = getStage();
        inheritedStage = declared != null || parent == null ? declared : parent.getInheritedStage();
    }

    /// Adds items to the total of the nearest declared stage. Zero and unstaged reports have no effect.
    ///
    /// @throws IllegalArgumentException if `count` is negative
    protected final void addStageItems(int count) {
        if (count < 0)
            throw new IllegalArgumentException("Negative stage item count: " + count);
        if (count > 0)
            reportStageProgress(0, count);
    }

    /// Credits one completed item to the nearest declared stage. Has no effect outside a stage.
    protected final void completeStageItem() {
        reportStageProgress(1, 0);
    }

    /// Sends both increments to the executor on the reporting thread.
    private void reportStageProgress(int completedDelta, int totalDelta) {
        @Nullable TaskListener listener = progressListener;
        @Nullable TaskStage stage = getInheritedStage();
        if (listener != null && stage != null)
            listener.onStageProgress(stage, completedDelta, totalDelta);
    }

    // state
    private TaskState state = TaskState.READY;

    public final TaskState getState() {
        return state;
    }

    final void setState(TaskState state) {
        this.state = state;
    }

    // last exception
    private Exception exception;

    /// Returns the recorded failure, or null if none was recorded.
    /// Asynchronous cancellation is recorded as a [java.util.concurrent.CancellationException].
    @Nullable
    public final Exception getException() {
        return exception;
    }

    final void setException(Exception e) {
        exception = e;
    }

    /// The executor selected when this task was created.
    private final Executor executor;

    /// Creates a task that uses the default scheduler unless [#getExecutor()] is overridden.
    protected Task() {
        this(Schedulers.defaultScheduler());
    }

    /// Creates a task with the executor supplied to a factory or continuation.
    private Task(Executor executor) {
        this.executor = Objects.requireNonNull(executor);
    }

    /// Returns the executor for asynchronous calls to [#preExecute()], [#execute()],
    /// and [#postExecute()]. [#run()] ignores this choice.
    ///
    /// @implSpec The default implementation returns the executor selected at construction.
    protected Executor getExecutor() {
        return executor;
    }

    // dependents succeeded
    private boolean dependentsSucceeded = false;

    public boolean isDependentsSucceeded() {
        return dependentsSucceeded;
    }

    void setDependentsSucceeded() {
        dependentsSucceeded = true;
    }

    // dependencies succeeded
    private boolean dependenciesSucceeded = false;

    public boolean isDependenciesSucceeded() {
        return dependenciesSucceeded;
    }

    void setDependenciesSucceeded() {
        dependenciesSucceeded = true;
    }

    /**
     * True if requires all {@link #getDependents} finishing successfully.
     * <p>
     * **Note** if this field is set false, you are not supposed to invoke [run]
     */
    public boolean isRelyingOnDependents() {
        return true;
    }

    /**
     * True if requires all {@link #getDependencies} finishing successfully.
     * <p>
     * **Note** if this field is set false, you are not supposed to invoke [run]
     */
    public boolean isRelyingOnDependencies() {
        return true;
    }

    /// Optional name used for logging and display.
    private @Nullable TaskName name;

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

    // result
    private T result;
    private Consumer<T> resultConsumer;

    /**
     * Returns the result of this task.
     * <p>
     * The result will be generated only if the execution is completed.
     */
    public T getResult() {
        return result;
    }

    protected void setResult(T result) {
        this.result = result;
        if (resultConsumer != null)
            resultConsumer.accept(result);
    }

    /**
     * Sync the result of this task by given action.
     *
     * @param action the action to perform when result of this task changed
     * @return this Task
     */
    public Task<T> storeTo(Consumer<T> action) {
        this.resultConsumer = action;
        action.accept(getResult());
        return this;
    }

    // execution
    public boolean doPreExecute() {
        return false;
    }

    /**
     * @throws InterruptedException if current thread is interrupted
     * @see Thread#isInterrupted()
     */
    public void preExecute() throws Exception {
    }

    /**
     * @throws InterruptedException if current thread is interrupted
     * @see Thread#isInterrupted()
     */
    public abstract void execute() throws Exception;

    public boolean doPostExecute() {
        return false;
    }

    /**
     * This method will be called after dependency tasks terminated all together.
     * <p>
     * You can check whether dependencies succeed in this method by calling
     * {@link Task#isDependenciesSucceeded()} no matter when
     * {@link Task#isRelyingOnDependencies()} returns true or false.
     *
     * @throws InterruptedException if current thread is interrupted
     * @see Thread#isInterrupted()
     * @see Task#isDependenciesSucceeded()
     */
    public void postExecute() throws Exception {
    }

    /**
     * The collection of sub-tasks that should execute **before** this task running.
     */
    public Collection<? extends Task<?>> getDependents() {
        return Collections.emptySet();
    }

    /**
     * The collection of sub-tasks that should execute **after** this task running.
     * Will not be executed if execution fails.
     */
    public Collection<? extends Task<?>> getDependencies() {
        return Collections.emptySet();
    }

    private volatile EventManager<TaskEvent> onDone;

    public EventManager<TaskEvent> onDone() {
        EventManager<TaskEvent> onDone = this.onDone;
        if (onDone == null) {
            synchronized (this) {
                onDone = this.onDone;
                if (onDone == null) {
                    this.onDone = onDone = new EventManager<>();
                }
            }
        }

        return onDone;
    }

    void fireDoneEvent(Object source, boolean failed) {
        EventManager<TaskEvent> onDone = this.onDone;
        if (onDone != null)
            onDone.fireEvent(new TaskEvent(source, this, failed));
    }

    /// Receives progress reports while this task is attached to an executor.
    private volatile @Nullable TaskListener progressListener;

    /// Connects the executor's progress callbacks, or disconnects them on completion.
    final void setProgressListener(@Nullable TaskListener listener) {
        progressListener = listener;
    }

    /// Returns a reporter that workers may use while executing this task.
    protected final TaskProgress progress() {
        return this::updateProgress;
    }

    /// Reports completed units as in [TaskProgress#update(long, long)].
    protected final void updateProgress(long count, long total) {
        progress().update(count, total);
    }

    /// Reports the fraction synchronously on the calling thread, including repeated values and retries.
    ///
    /// @throws IllegalArgumentException if the fraction is outside [0, 1] or is NaN
    protected final void updateProgress(double fraction) {
        if (!(fraction >= 0 && fraction <= 1))
            throw new IllegalArgumentException("Invalid progress: " + fraction);

        @Nullable TaskListener listener = progressListener;
        if (listener != null)
            listener.onTaskProgress(this, fraction);
    }

    /// Runs this task and its subtasks synchronously on the caller, ignoring their configured executors.
    public final T run() throws Exception {
        if (getSignificance().shouldLog())
            LOG.trace("Executing task: " + displayName());

        for (Task<?> task : getDependents())
            task.run();
        execute();
        for (Task<?> task : getDependencies())
            task.run();
        fireDoneEvent(this, false);

        return getResult();
    }

    public final TaskExecutor executor() {
        return new AsyncTaskExecutor(this);
    }

    public final TaskExecutor executor(boolean start) {
        TaskExecutor executor = new AsyncTaskExecutor(this);
        if (start)
            executor.start();
        return executor;
    }

    public final TaskExecutor executor(TaskListener taskListener) {
        TaskExecutor executor = new AsyncTaskExecutor(this);
        executor.addTaskListener(taskListener);
        return executor;
    }

    public final void start() {
        executor().start();
    }

    public final boolean test() {
        return executor().test();
    }

    /// Executes a continuation directly on the thread processing its predecessor's completion.
    private static final Executor DIRECT = Runnable::run;

    /// Maps a successful result without scheduling the function separately.
    public <U extends @Nullable Object> Task<U> thenApply(ExceptionalFunction<T, U, ?> fn) {
        return thenApplyAsync(DIRECT, fn);
    }

    /**
     * Returns a new Task that, when this task completes
     * normally, is executed using the default Executor, with this
     * task's result as the argument to the supplied function.
     *
     * @param fn  the function to use to compute the value of the returned Task
     * @param <U> the function's return type
     * @return the new Task
     */
    public <U, E extends Exception> Task<U> thenApplyAsync(ExceptionalFunction<T, U, E> fn) {
        return thenApplyAsync(Schedulers.defaultScheduler(), fn);
    }

    /// Maps this task's successful result using the supplied executor.
    public <U extends @Nullable Object, E extends Exception> Task<U> thenApplyAsync(Executor executor, ExceptionalFunction<T, U, E> fn) {
        return new UniApply<>(executor, fn).setName(getCaller()).setSignificance(Task.Significance.MODERATE);
    }

    /// Consumes a successful result without scheduling the action separately.
    public Task<@Nullable Void> thenAccept(ExceptionalConsumer<T, ?> action) {
        return thenAcceptAsync(DIRECT, action);
    }

    /**
     * Returns a new Task that, when this task completes
     * normally, is executed using the default Executor, with this
     * task's result as the argument to the supplied action.
     *
     * @param action the action to perform before completing the
     *               returned Task
     * @return the new Task
     */
    public <E extends Exception> Task<Void> thenAcceptAsync(ExceptionalConsumer<T, E> action) {
        return thenAcceptAsync(Schedulers.defaultScheduler(), action);
    }

    /// Consumes this task's successful result using the supplied executor.
    public <E extends Exception> Task<@Nullable Void> thenAcceptAsync(Executor executor, ExceptionalConsumer<T, E> action) {
        return thenApplyAsync(executor, result -> {
            action.accept(result);
            return null;
        });
    }

    /// Runs the action on success without scheduling it separately.
    public Task<@Nullable Void> thenRun(ExceptionalRunnable<?> action) {
        return thenRunAsync(DIRECT, action);
    }

    /**
     * Returns a new Task that, when this task completes
     * normally, executes the given action using the default Executor.
     *
     * @param action the action to perform before completing the
     *               returned Task
     * @return the new Task
     */
    public <E extends Exception> Task<Void> thenRunAsync(ExceptionalRunnable<E> action) {
        return thenRunAsync(Schedulers.defaultScheduler(), action);
    }

    /// Runs the action using the supplied executor after this task succeeds.
    public <E extends Exception> Task<@Nullable Void> thenRunAsync(Executor executor, ExceptionalRunnable<E> action) {
        return thenApplyAsync(executor, ignored -> {
            action.run();
            return null;
        });
    }

    /// Computes a replacement result on success without scheduling the supplier separately.
    public final <U extends @Nullable Object> Task<U> thenSupply(Callable<U> fn) {
        return thenSupplyAsync(DIRECT, fn);
    }

    /// Computes a replacement result on the default scheduler after this task succeeds.
    public final <U extends @Nullable Object> Task<U> thenSupplyAsync(Callable<U> fn) {
        return thenSupplyAsync(Schedulers.defaultScheduler(), fn);
    }

    /// Computes a replacement result on the supplied executor after this task succeeds.
    public final <U extends @Nullable Object> Task<U> thenSupplyAsync(Executor executor, Callable<U> fn) {
        Objects.requireNonNull(fn);
        return thenApplyAsync(executor, ignored -> fn.call());
    }

    /// Runs the supplied task after this task succeeds, retaining its own executor.
    public final <U extends @Nullable Object> Task<U> thenCompose(Task<U> other) {
        Objects.requireNonNull(other);
        return thenCompose(() -> other);
    }

    /// Selects the next task on success without scheduling the supplier separately.
    /// If `fn` returns `null`, the composed task fails with [NullPointerException].
    public final <U extends @Nullable Object> Task<U> thenCompose(ExceptionalSupplier<@NotNull Task<U>, ?> fn) {
        return thenComposeAsync(DIRECT, fn);
    }

    /// Like [#thenCompose(ExceptionalSupplier)], but calls the supplier on the default scheduler.
    public final <U extends @Nullable Object> Task<U> thenComposeAsync(ExceptionalSupplier<@NotNull Task<U>, ?> fn) {
        return thenComposeAsync(Schedulers.defaultScheduler(), fn);
    }

    /// Like [#thenCompose(ExceptionalSupplier)], but calls the supplier on the supplied executor.
    public final <U extends @Nullable Object> Task<U> thenComposeAsync(Executor executor, ExceptionalSupplier<@NotNull Task<U>, ?> fn) {
        Objects.requireNonNull(fn);
        return thenComposeAsync(executor, ignored -> fn.get());
    }

    /// Selects the next task from the successful result without scheduling the function separately.
    /// If `fn` returns `null`, the composed task fails with [NullPointerException].
    /// Use [#thenComposeOptional(ExceptionalFunction)] to allow a missing child.
    public <U extends @Nullable Object> Task<U> thenCompose(ExceptionalFunction<T, @NotNull Task<U>, ?> fn) {
        return thenComposeAsync(DIRECT, fn);
    }

    /// Like [#thenCompose(ExceptionalFunction)], but calls the function on the default scheduler.
    public <U extends @Nullable Object> Task<U> thenComposeAsync(ExceptionalFunction<T, @NotNull Task<U>, ?> fn) {
        return thenComposeAsync(Schedulers.defaultScheduler(), fn);
    }

    /// Like [#thenCompose(ExceptionalFunction)], but calls the function on the supplied executor.
    public <U extends @Nullable Object> Task<U> thenComposeAsync(Executor executor, ExceptionalFunction<T, @NotNull Task<U>, ?> fn) {
        return new UniCompose<>(executor, fn, false);
    }

    /// Selects a child from the successful result without scheduling the function separately.
    /// The composed task forwards the child's outcome or succeeds with `null` if `fn` returns `null`.
    public <U extends @Nullable Object> Task<@Nullable U> thenComposeOptional(ExceptionalFunction<T, @Nullable Task<U>, ?> fn) {
        return thenComposeOptionalAsync(DIRECT, fn);
    }

    /// Like [#thenComposeOptional(ExceptionalFunction)], but calls the function on the default scheduler.
    public <U extends @Nullable Object> Task<@Nullable U> thenComposeOptionalAsync(ExceptionalFunction<T, @Nullable Task<U>, ?> fn) {
        return thenComposeOptionalAsync(Schedulers.defaultScheduler(), fn);
    }

    /// Like [#thenComposeOptional(ExceptionalFunction)], but calls the function on the supplied executor.
    public <U extends @Nullable Object> Task<@Nullable U> thenComposeOptionalAsync(Executor executor, ExceptionalFunction<T, @Nullable Task<U>, ?> fn) {
        return new UniCompose<>(executor, fn, true);
    }

    /// Observes either outcome without scheduling the callback separately and forwards the original result or failure.
    public final Task<T> whenComplete(ExceptionalBiConsumer<? super @Nullable T, ? super @Nullable Throwable, ?> action) {
        return whenCompleteAsync(DIRECT, action);
    }

    /// Observes either outcome on the default scheduler and forwards the original result or failure.
    public final Task<T> whenCompleteAsync(ExceptionalBiConsumer<? super @Nullable T, ? super @Nullable Throwable, ?> action) {
        return whenCompleteAsync(Schedulers.defaultScheduler(), action);
    }

    /// Invokes the observer with the result or failure and forwards the original outcome.
    /// An observer failure replaces a success but is suppressed on an existing failure.
    public Task<T> whenCompleteAsync(Executor executor, ExceptionalBiConsumer<? super @Nullable T, ? super @Nullable Throwable, ?> action) {
        Objects.requireNonNull(action);
        return handleAsync(executor, (value, failure) -> {
            if (failure == null) {
                action.accept(value, null);
                return value;
            }
            try {
                action.accept(null, failure);
            } catch (Throwable observerFailure) {
                if (observerFailure != failure)
                    failure.addSuppressed(observerFailure);
            }
            throw propagateFailure(failure);
        });
    }

    /// Maps either outcome without scheduling the function separately.
    public <U extends @Nullable Object> Task<U> handle(ExceptionalBiFunction<? super @Nullable T, ? super @Nullable Throwable, ? extends U, ?> fn) {
        return handleAsync(DIRECT, fn);
    }

    /// Maps either outcome on the default scheduler.
    public <U extends @Nullable Object> Task<U> handleAsync(ExceptionalBiFunction<? super @Nullable T, ? super @Nullable Throwable, ? extends U, ?> fn) {
        return handleAsync(Schedulers.defaultScheduler(), fn);
    }

    /// Invokes the function on the supplied executor with (result, null) or (null, failure).
    /// Its return value becomes the new result, even when this task failed.
    public <U extends @Nullable Object> Task<U> handleAsync(Executor executor, ExceptionalBiFunction<? super @Nullable T, ? super @Nullable Throwable, ? extends U, ?> fn) {
        Objects.requireNonNull(executor);
        Objects.requireNonNull(fn);
        return new CompletableFutureTask<U>() {
            /// Runs the source and callback directly for synchronous callers of [Task#run()].
            @Override
            public void execute() throws Exception {
                T value;
                try {
                    value = Task.this.run();
                } catch (Throwable failure) {
                    setResult(fn.apply(null, Lang.resolveException(failure)));
                    return;
                }
                setResult(fn.apply(value, null));
            }

            /// Observes the source future so the callback also sees cancellation and errors.
            @Override
            public CompletableFuture<U> getFuture(TaskCompletableFuture tasks) {
                return tasks.one(Task.this).handleAsync((value, failure) -> {
                    try {
                        return fn.apply(value, Lang.resolveException(failure));
                    } catch (Exception e) {
                        throw new CompletionException(e);
                    }
                }, executor);
            }
        }.setName(getCaller()).setSignificance(Significance.MODERATE);
    }

    /// Preserves exceptions, rethrows errors, and wraps other throwables for the checked task API.
    private static Exception propagateFailure(Throwable failure) {
        if (failure instanceof Exception exception)
            return exception;
        if (failure instanceof Error error)
            throw error;
        return new CompletionException(failure);
    }

    /// Captures either outcome as a successful result.
    public Task<Result<T>> wrapResult() {
        return handle((value, failure) -> failure == null ? Result.success(value) : Result.failure(failure));
    }

    /// Wraps this task in a stage inherited by children without their own stage.
    public Task<T> withStage(TaskStage stage) {
        Objects.requireNonNull(stage);
        return new StageTask() {
            /// {@inheritDoc}
            @Override
            public TaskStage getStage() {
                return stage;
            }
        };
    }

    /// Returns a named task that runs this task and then reports estimated progress while waiting for `done`.
    /// The wrapper returns the original result once `done` is true.
    ///
    /// @param k the positive time scale in seconds, with larger values producing slower progress
    public Task<T> withFakeProgress(@Nullable TaskName name, BooleanSupplier done, double k) {
        return new FakeProgressTask(done, k).setName(name).setSignificance(Task.Significance.MAJOR);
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
        return new StageTask() {
            /// {@inheritDoc}
            @Override
            public @Unmodifiable List<TaskStage.Hint> getStageHints() {
                return rows;
            }
        };
    }

    /// Reports one completed item on success. Outside a stage the item has no display row.
    public Task<T> withCounter() {
        return new StageTask() {
            /// Forwards the successful result and credits the wrapper's stage.
            @Override
            public void execute() {
                super.execute();
                completeStageItem();
            }
        }.setSignificance(Significance.MINOR);
    }

    /// Creates a task that runs the action on the default scheduler and returns `null`.
    public static Task<@Nullable Void> runAsync(ExceptionalRunnable<?> closure) {
        return runAsync(Schedulers.defaultScheduler(), closure);
    }

    /// Creates a task that runs the action on the supplied executor and returns `null`.
    public static Task<@Nullable Void> runAsync(Executor executor, ExceptionalRunnable<?> closure) {
        return supplyAsync(executor, closure.toCallable());
    }

    /// Evaluates the supplier on the default scheduler and forwards the child's outcome.
    /// If `fn` returns `null`, the composed task fails with [NullPointerException].
    /// Use [#composeOptionalAsync(ExceptionalSupplier)] to allow a missing child.
    public static <T extends @Nullable Object> Task<T> composeAsync(ExceptionalSupplier<@NotNull Task<T>, ?> fn) {
        return composeAsync(Schedulers.defaultScheduler(), fn);
    }

    /// Like [#composeAsync(ExceptionalSupplier)], but evaluates the supplier on the supplied executor.
    public static <T extends @Nullable Object> Task<T> composeAsync(Executor executor, ExceptionalSupplier<@NotNull Task<T>, ?> fn) {
        return compose(executor, fn, false);
    }

    /// Evaluates the supplier on the default scheduler and forwards the child's outcome.
    /// If `fn` returns `null`, the composed task succeeds with `null` without running a child.
    public static <T extends @Nullable Object> Task<@Nullable T> composeOptionalAsync(ExceptionalSupplier<@Nullable Task<T>, ?> fn) {
        return compose(Schedulers.defaultScheduler(), fn, true);
    }

    /// Creates a task that accepts a missing child only when `optional` is true.
    private static <T extends @Nullable Object> Task<T> compose(Executor executor, ExceptionalSupplier<@Nullable Task<T>, ?> fn, boolean optional) {
        return new Task<T>(executor) {
            /// The selected child, or `null` if the supplier selected no task.
            private @Nullable Task<T> then;

            /// Selects the child and arranges to forward its result.
            @Override
            public void execute() throws Exception {
                then = fn.get();
                if (then != null)
                    then.storeTo(this::setResult);
                else if (!optional)
                    throw new NullPointerException("Task supplier returned null");
            }

            /// Returns the child to run, or an empty collection if none was selected.
            @Override
            public @Unmodifiable Collection<Task<?>> getDependencies() {
                return then == null ? Collections.emptySet() : Collections.singleton(then);
            }
        }.setName(getCaller()).setSignificance(Task.Significance.MODERATE);
    }

    /// Creates a task that computes its result on the default scheduler.
    public static <V extends @Nullable Object> Task<V> supplyAsync(Callable<V> callable) {
        return supplyAsync(Schedulers.defaultScheduler(), callable);
    }

    /// Creates a task that computes its result on the supplied executor.
    public static <V extends @Nullable Object> Task<V> supplyAsync(Executor executor, Callable<V> callable) {
        return new SimpleTask<>(executor, callable).setName(getCaller()).setSignificance(Task.Significance.MODERATE);
    }

    /// Returns a task that succeeds with the supplied value.
    public static <V extends @Nullable Object> Task<V> completed(V value) {
        return fromCompletableFuture(CompletableFuture.completedFuture(value));
    }

    /// Returns a task that fails with the supplied throwable when run.
    public static <V extends @Nullable Object> Task<V> failed(Throwable failure) {
        return fromCompletableFuture(CompletableFuture.failedFuture(failure));
    }

    /**
     * Returns a new Task that is completed when all of the given Tasks
     * complete.  If any of the given Tasks complete exceptionally,
     * then the returned Task also does so.  Otherwise, the results, if
     * any, of the given Tasks are not reflected in the returned Task,
     * but may be obtained by inspecting them individually. If no Tasks
     * are provided, returns a Task completed with the value {@code null}.
     *
     * @param tasks the Tasks
     * @return a new Task that is completed when all of the given Tasks complete
     */
    @SafeVarargs
    public static <T> Task<List<T>> allOf(Task<? extends T>... tasks) {
        return allOf(Arrays.asList(tasks));
    }

    /**
     * Returns a new Task that is completed when all of the given Tasks
     * complete.  If any of the given Tasks complete exceptionally,
     * then the returned Task also does so.  Otherwise, the results, if
     * any, of the given Tasks are not reflected in the returned Task,
     * but may be obtained by inspecting them individually. If no Tasks
     * are provided, returns a Task completed with the value {@code null}.
     *
     * @param tasks the Tasks
     * @return a new Task that is completed when all of the given Tasks complete
     */
    public static <T> Task<List<T>> allOf(Collection<? extends Task<? extends T>> tasks) {
        return new Task<>() {
            {
                setSignificance(Task.Significance.MINOR);
            }

            @Override
            public void execute() {
                setResult(tasks.stream().map(Task::getResult).collect(Collectors.toList()));
            }

            @Override
            public Collection<? extends Task<?>> getDependents() {
                return tasks;
            }
        };
    }

    public static <T, U> Task<Pair<T, U>> combine(Task<? extends T> task1, Task<? extends U> task2) {
        return new Task<>() {
            {
                setSignificance(Task.Significance.MINOR);
            }

            @Override
            public void execute() {
                setResult(Pair.pair(task1.getResult(), task2.getResult()));
            }

            @Override
            public Collection<? extends Task<?>> getDependents() {
                return List.of(task1, task2);
            }
        };
    }

    /**
     * Returns a new task that runs the given tasks sequentially
     * and returns the result of the last task.
     *
     * @param tasks tasks to run sequentially
     * @return the combination of these tasks
     */
    public static Task<?> runSequentially(Task<?>... tasks) {
        if (tasks.length == 0) {
            return new SimpleTask<>(Schedulers.defaultScheduler(), () -> null);
        }

        Task<?> task = tasks[0];
        for (int i = 1; i < tasks.length; i++) {
            task = task.thenCompose(tasks[i]);
        }
        return task;
    }

    /// Adapts a future, preserving its result or failure under both execution modes.
    public static <T extends @Nullable Object> Task<T> fromCompletableFuture(CompletableFuture<T> future) {
        Objects.requireNonNull(future);
        return new CompletableFutureTask<T>() {
            /// Waits for the source future when invoked directly through [Task#run()].
            @Override
            public void execute() throws Exception {
                try {
                    // Relay cancellation as a failure so get() preserves the original exception as its cause.
                    setResult(future.copy().get());
                } catch (ExecutionException failure) {
                    throw propagateFailure(Objects.requireNonNullElse(failure.getCause(), failure));
                }
            }

            /// {@inheritDoc}
            @Override
            public CompletableFuture<T> getFuture(TaskCompletableFuture executor) {
                return future;
            }
        };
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

    public enum TaskState {
        READY,
        RUNNING,
        EXECUTED,
        SUCCEEDED,
        FAILED
    }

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

    /// Computes a result without requiring a predecessor.
    private static final class SimpleTask<T extends @Nullable Object> extends Task<T> {
        /// Computes the result when the task runs.
        private final Callable<T> callable;

        /// Creates a task that uses the supplied executor when run asynchronously.
        SimpleTask(Executor executor, Callable<T> callable) {
            super(executor);
            this.callable = callable;
        }

        /// Publishes the value returned by the callable.
        @Override
        public void execute() throws Exception {
            setResult(callable.call());
        }
    }

    /// Maps the successful result of the enclosing task.
    private class UniApply<R extends @Nullable Object> extends Task<R> {
        /// Transforms the predecessor's result.
        private final ExceptionalFunction<T, R, ?> callable;

        /// Selects the executor for the mapping function.
        UniApply(Executor executor, ExceptionalFunction<T, R, ?> callable) {
            super(executor);
            this.callable = callable;
        }

        /// Requires the enclosing task to run first.
        @Override
        public @Unmodifiable Collection<Task<?>> getDependents() {
            return Collections.singleton(Task.this);
        }

        /// Publishes the transformed result.
        @Override
        public void execute() throws Exception {
            setResult(callable.apply(Task.this.getResult()));
        }
    }

    /**
     * A task that combines two tasks and make sure [pred] runs before succ.
     *
     * @author huangyuhui
     */
    /// Forwards the outcome of the child selected after a successful predecessor.
    private final class UniCompose<U extends @Nullable Object> extends Task<U> {
        /// The next task, or null if the function selected no further work.
        private @Nullable Task<U> succ;

        /// Selects the next task from the predecessor's result.
        private final ExceptionalFunction<T, @Nullable Task<U>, ?> fn;

        /// Whether a missing child completes this task successfully with a null result.
        private final boolean optional;

        /// Selects a task using the predecessor's result.
        UniCompose(Executor executor, ExceptionalFunction<T, @Nullable Task<U>, ?> fn, boolean optional) {
            super(executor);
            this.fn = Objects.requireNonNull(fn);
            this.optional = optional;
            setSignificance(Significance.MODERATE);
            setName(fn.toString());
        }

        /// {@inheritDoc}
        @Override
        public void execute() throws Exception {
            succ = fn.apply(Task.this.getResult());
            if (succ != null)
                succ.storeTo(this::setResult);
            else if (!optional)
                throw new NullPointerException("Task function returned null");
        }

        /// {@inheritDoc}
        @Override
        public Collection<Task<?>> getDependents() {
            return Collections.singleton(Task.this);
        }

        /// {@inheritDoc}
        @Override
        public Collection<Task<?>> getDependencies() {
            return succ == null ? Collections.emptySet() : Collections.singleton(succ);
        }
    }

    /// Forwards a result while declaring a stage, supplying display hints or counting an item.
    private abstract class StageTask extends Task<T> {
        /// Keeps the wrapper out of the individual task list.
        private StageTask() {
            setSignificance(Significance.MODERATE);
        }

        /// {@inheritDoc}
        @Override
        public @Unmodifiable Collection<Task<?>> getDependents() {
            return List.of(Task.this);
        }

        /// {@inheritDoc}
        @Override
        public void execute() {
            setResult(Task.this.getResult());
        }
    }

    /// Reports estimated progress until the completion condition is met.
    private final class FakeProgressTask extends Task<T> {
        /// Upper bound on estimates while waiting.
        private static final double MAX_VALUE = 0.98D;

        /// Signals when the wrapped result can be returned.
        private final BooleanSupplier done;

        /// Seconds required to reach half of the upper bound.
        private final double halfTime;

        /// Creates a wrapper with the given completion condition and time scale.
        private FakeProgressTask(BooleanSupplier done, double k) {
            this.done = done;
            this.halfTime = k / MAX_VALUE;
        }

        /// Runs the original task before waiting for completion.
        @Override
        public @Unmodifiable Collection<Task<?>> getDependents() {
            return Collections.singleton(Task.this);
        }

        /// Reports completion and forwards the original result once the wait ends.
        ///
        /// @throws InterruptedException if interrupted while sleeping between estimates
        @Override
        public void execute() throws InterruptedException {
            if (!done.getAsBoolean()) {
                updateProgress(0.0D);

                final long start = System.nanoTime();
                while (!done.getAsBoolean()) {
                    double seconds = (System.nanoTime() - start) / 1_000_000_000D;
                    // Avoid subtracting nearly equal values when the wait has just begun.
                    updateProgress(MAX_VALUE * (seconds / (seconds + halfTime)));

                    Thread.sleep(1000);
                }
            }

            updateProgress(1.0D);
            setResult(Task.this.getResult());
        }
    }
}
