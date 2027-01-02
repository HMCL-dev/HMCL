// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import com.google.gson.JsonParseException;
import org.jackhuang.hmcl.util.Lang;
import org.jackhuang.hmcl.util.function.ExceptionalFunction;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Runs a task tree with shared cancellation, stage inheritance, and lifecycle notifications.
@NotNullByDefault
final class TaskExecution {
    /// The framework submission currently using this thread.
    private static final ThreadLocal<@Nullable Work<?>> CURRENT_WORK = new ThreadLocal<>();

    /// Maximum number of nested task bodies on a worker before dispatching another submission.
    private static final int MAX_INLINE_DEPTH = 32;

    /// Handler for unexpected runtime exceptions from a root task.
    private static volatile Thread.@Nullable UncaughtExceptionHandler uncaughtExceptionHandler;

    /// Guards queued work and batch windows within this tree. Untimed condition waits
    /// participate in [ForkJoinPool] compensation.
    private final ReentrantLock waitLock = new ReentrantLock();

    /// Shared snapshot for executions with no registered listeners.
    private static final TaskListener @Unmodifiable [] NO_LISTENERS = {};

    /// Terminal snapshot that blocks further listener registration.
    private static final TaskListener @Unmodifiable [] FINISHED = {};

    /// Atomically replaces [#taskListeners] when a registration changes.
    private static final VarHandle TASK_LISTENERS;

    static {
        try {
            TASK_LISTENERS = MethodHandles.lookup().findVarHandle(TaskExecution.class, "taskListeners", TaskListener[].class);
        } catch (NoSuchFieldException | IllegalAccessException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /// Current listeners in registration order. Each notification reads one snapshot.
    private volatile TaskListener @Unmodifiable [] taskListeners = NO_LISTENERS;

    /// Whether cancellation has been requested.
    private volatile boolean cancellationRequested;

    /// Queued task bodies eligible for cancellation before their pool starts them.
    /// Guarded by the wait lock. Callbacks are excluded because they may perform cleanup.
    private @Nullable Set<Work<?>> queuedBodies;

    /// Registers a listener for subsequent notifications. Register before starting to observe the entire execution.
    void addTaskListener(TaskListener taskListener) {
        while (true) {
            TaskListener @Unmodifiable [] current = taskListeners;
            if (current == FINISHED)
                return;
            TaskListener[] updated = Arrays.copyOf(current, current.length + 1);
            updated[current.length] = taskListener;
            if (TASK_LISTENERS.compareAndSet(this, current, updated))
                return;
        }
    }

    /// Removes the first matching registration from subsequent notifications.
    void removeTaskListener(TaskListener taskListener) {
        while (true) {
            TaskListener @Unmodifiable [] current = taskListeners;
            int index = 0;
            while (index < current.length && current[index] != taskListener)
                index++;
            if (index == current.length)
                return;
            TaskListener[] updated = NO_LISTENERS;
            if (current.length > 1) {
                updated = new TaskListener[current.length - 1];
                System.arraycopy(current, 0, updated, 0, index);
                System.arraycopy(current, index + 1, updated, index, updated.length - index);
            }
            if (TASK_LISTENERS.compareAndSet(this, current, updated))
                return;
        }
    }

    /// Notifies a snapshot in registration order and reports each listener's failure independently.
    private void notifyListeners(Consumer<TaskListener> notification) {
        notifyListeners(taskListeners, notification);
    }

    /// Delivers one event to the registrations in its snapshot.
    private static void notifyListeners(TaskListener @Unmodifiable [] listeners, Consumer<TaskListener> notification) {
        for (TaskListener listener : listeners) {
            try {
                notification.accept(listener);
            } catch (Throwable e) {
                LOG.warning("Task listener failed", e);
            }
        }
    }

    /// Starts a ready root asynchronously and reports submission failures to the caller.
    void start(Task<?> root) {
        notifyExecutionStarted(root);
        try {
            Executor scheduler = Schedulers.defaultScheduler();
            Work<Boolean> work = new Work<>(scheduler, () -> runToCompletion(root));
            work.submit();
        } catch (Throwable failure) {
            if (root.getState() == Task.State.READY) {
                finishTask(root, null, null, failure);
                notifyExecutionFinished(root);
            }
            throw Task.rethrow(failure);
        }
    }

    /// Runs a ready root and returns its outcome, preserving the waiting thread's interrupt status.
    boolean test(Task<?> root) {
        notifyExecutionStarted(root);
        return runToCompletion(root);
    }

    /// Runs a ready root synchronously and propagates its failure to the caller.
    <T extends @Nullable Object> T run(Task<T> root) throws Exception {
        notifyExecutionStarted(root);
        try {
            return runRoot(root, true);
        } finally {
            notifyExecutionFinished(root);
        }
    }

    /// Delivers the start event before dispatch.
    private void notifyExecutionStarted(Task<?> root) {
        notifyListeners(listener -> listener.onExecutionStarted(root));
    }

    /// Reports uncaught failures after completion notifications and returns whether the root succeeded.
    private boolean runToCompletion(Task<?> root) {
        @Nullable Throwable uncaught = null;
        try {
            runRoot(root, false);
        } catch (Throwable failure) {
            uncaught = failure;
        } finally {
            notifyExecutionFinished(root);
        }
        if (uncaught instanceof CancellationException cancellation) {
            if (cancellation.getSuppressed().length > 0)
                LOG.warning("Additional failures occurred during task cancellation", cancellation);
        } else if (uncaught instanceof Exception e) {
            LOG.warning("An exception occurred in task execution", e);
            Thread.@Nullable UncaughtExceptionHandler handler = uncaughtExceptionHandler;
            if (handler != null && e instanceof RuntimeException
                    && !(e instanceof JsonParseException) && !(e instanceof RejectedExecutionException)) {
                handler.uncaughtException(Thread.currentThread(), e);
            }
        } else if (uncaught != null) {
            Lang.handleUncaughtException(uncaught);
        }
        return root.getState() == Task.State.SUCCEEDED;
    }

    /// Publishes a root failure even if its executor could not be reached.
    private <T extends @Nullable Object> T runRoot(Task<T> root, boolean propagateWaitInterruption) throws Exception {
        @Nullable Context<T> context = null;
        try {
            context = prepare(root, Schedulers.defaultScheduler(), null);
            context.runReady(propagateWaitInterruption);
            return root.completedOutcome();
        } catch (Throwable failure) {
            if (root.getState() == Task.State.READY) {
                if (context != null)
                    context.fail(failure);
                else
                    finishTask(root, null, null, failure);
            }
            throw Task.rethrow(failure);
        }
    }

    /// Reports the root's published outcome and releases references to its listeners.
    private void notifyExecutionFinished(Task<?> root) {
        boolean success = root.getState() == Task.State.SUCCEEDED;
        var listeners = (TaskListener @Unmodifiable []) TASK_LISTENERS.getAndSet(this, FINISHED);
        notifyListeners(listeners, listener -> listener.onExecutionFinished(root, success));
    }

    /// Requests cancellation of this execution. Queued pool tasks are dispatched
    /// independently because a finish listener may wait for another branch.
    void cancel() {
        @Nullable Set<Work<?>> queued;
        waitLock.lock();
        try {
            cancellationRequested = true;
            queued = queuedBodies;
            queuedBodies = null;
        } finally {
            waitLock.unlock();
        }
        if (queued != null)
            queued.forEach(Work::scheduleCancellation);
    }

    /// Returns whether cancellation was requested for this execution.
    boolean isCancellationRequested() {
        return cancellationRequested;
    }

    /// Returns the innermost task executor, or `null` for an external caller.
    private static @Nullable Executor currentExecutor() {
        @Nullable Work<?> current = CURRENT_WORK.get();
        return current != null ? current.activeExecutor : null;
    }

    /// Runs a synchronous callback in the caller's task tree, preserving interruption.
    /// Returns false only if the executor rejects dispatch with an [IllegalStateException].
    static boolean tryRunAndWait(SingleThreadExecutor executor, Runnable action) {
        @Nullable Work<?> current = CURRENT_WORK.get();
        TaskExecution execution = current == null ? new TaskExecution() : current.owner();
        Work<@Nullable Void> work = execution.new Work<>(executor, Executors.callable(action, null));
        try {
            work.submit();
        } catch (IllegalStateException unavailable) {
            return false;
        }
        try {
            work.await(false);
        } catch (Exception failure) {
            throw Task.rethrow(failure);
        }
        return true;
    }

    /// Tests whether this thread can run work inline, including through a nested direct executor.
    private static boolean isCurrentExecutor(Executor executor) {
        for (@Nullable Work<?> work = CURRENT_WORK.get(); work != null; work = work.previousOnThread) {
            if (work.activeExecutor == executor)
                return true;
        }
        return executor instanceof SingleThreadExecutor single && single.isCurrentThread();
    }

    /// Temporary state held for one layer while iteratively preparing a decorator chain.
    @NotNullByDefault
    private static final class PreparedFrame<T extends @Nullable Object> {
        /// The task prepared at this layer.
        private final Task<T> task;
        /// Effective stage scope for this task.
        private TaskStage.@Nullable Scope scope;

        /// Records a frame entered during preparation.
        private PreparedFrame(Task<T> task, TaskStage.@Nullable Scope scope) {
            this.task = task;
            this.scope = scope;
        }
    }

    /// Runs `child` in `context` and selects its outcome's executor for subsequent continuations.
    static <T extends @Nullable Object> T delegateTo(TaskExecutionContext context, Task<T> child) throws Exception {
        return ((Context<?>) context).delegateTo(child);
    }

    /// Runs `action` on `executor` in `context` and selects that executor for subsequent continuations.
    static <T extends @Nullable Object> T delegateTo(TaskExecutionContext context, @Nullable Executor executor, Callable<T> action) throws Exception {
        return ((Context<?>) context).delegateTo(executor, action);
    }

    /// Runs `source` in `context`, then applies `fn` to its successful result on `executor`
    /// (or on the source's result executor when `executor` is `null`).
    static <S extends @Nullable Object, T extends @Nullable Object> T runAfter(
            TaskExecutionContext context, Task<S> source, @Nullable Executor executor,
            ExceptionalFunction<? super S, ? extends T, ?> fn) throws Exception {
        Context<?> internal = (Context<?>) context;
        S value = internal.delegateTo(source);
        internal.checkCancellation();
        return internal.delegateTo(executor, () -> {
            internal.checkCancellation();
            return fn.apply(value);
        });
    }

    /// Announces stage hints and opens any stage declared by `task`, returning its effective scope.
    private TaskStage.@Nullable Scope openStage(Task<?> task, TaskStage.@Nullable Scope parentScope) {
        @Unmodifiable List<TaskStage.Hint> hints = task.getStageHints();
        @Nullable TaskStage stage = task.getStage();
        if (!hints.isEmpty())
            notifyListeners(listener -> listener.onStagesDeclared(hints));
        if (stage != null) {
            TaskStage.Scope declared = new TaskStage.Scope(stage, task, parentScope);
            notifyListeners(listener -> listener.onStageStarted(declared));
            return declared;
        }
        return parentScope;
    }

    /// Opens stages from the outermost decorator inward and resolves the source executor once.
    private <T extends @Nullable Object> Context<T> prepare(Task<T> task, Executor inheritedExecutor,
                                                             TaskStage.@Nullable Scope scope) {
        if (!(task instanceof Task.Decorator<T>))
            return prepareLeaf(task, inheritedExecutor, scope);
        var frames = new ArrayList<PreparedFrame<T>>();
        Task<T> current = task;
        TaskStage.@Nullable Scope currentScope = scope;
        @Nullable Executor resolvedExecutor = null;
        try {
            while (true) {
                PreparedFrame<T> frame = new PreparedFrame<>(current, currentScope);
                frames.add(frame);
                currentScope = openStage(current, currentScope);
                frame.scope = currentScope;
                if (current instanceof Task.Decorator<T> decorator) {
                    if (isCancelledOrInterrupted())
                        throw new CancellationException("Cancelled by user");
                    if (!decorator.source.tryMarkReadyAsChild()) {
                        resolvedExecutor = inheritedExecutor;
                        break;
                    }
                    current = decorator.source;
                } else {
                    @Nullable Executor executor = current.getExecutor();
                    resolvedExecutor = executor != null ? executor : inheritedExecutor;
                    break;
                }
            }
            @Nullable Context<T> prepared = null;
            for (int i = frames.size() - 1; i >= 0; i--) {
                PreparedFrame<T> frame = frames.get(i);
                prepared = new Context<>(frame.task, resolvedExecutor, frame.scope, prepared);
            }
            return Objects.requireNonNull(prepared);
        } catch (Throwable failure) {
            for (int i = frames.size() - 1; i >= 0; i--) {
                PreparedFrame<T> frame = frames.get(i);
                finishTask(frame.task, frame.scope, null, failure);
            }
            throw Task.rethrow(failure);
        }
    }

    /// Prepares a single non-decorator task without allocating a frame list.
    private <T extends @Nullable Object> Context<T> prepareLeaf(Task<T> task, Executor inheritedExecutor,
                                                                 TaskStage.@Nullable Scope scope) {
        try {
            scope = openStage(task, scope);
            @Nullable Executor executor = task.getExecutor();
            return new Context<>(task, executor != null ? executor : inheritedExecutor, scope, null);
        } catch (Throwable failure) {
            finishTask(task, scope, null, failure);
            throw Task.rethrow(failure);
        }
    }

    /// Publishes the outcome, notifies listeners, then closes the task's stage.
    private <T extends @Nullable Object> void finishTask(Task<T> task, TaskStage.@Nullable Scope scope,
                                                         @Nullable T result, @Nullable Throwable failure) {
        boolean isolateInterrupt = task.isChild();
        boolean interruptedBefore = isolateInterrupt && Thread.interrupted();
        try {
            task.finish(result, failure);
            notifyListeners(listener -> listener.onTaskFinished(task, scope, failure));
            if (scope != null && scope.task() == task)
                notifyListeners(listener -> listener.onStageFinished(scope, failure));
        } finally {
            if (isolateInterrupt) {
                if (interruptedBefore)
                    Thread.currentThread().interrupt();
                else
                    Thread.interrupted();
            }
        }
    }

    /// Retains the first batch failure, giving errors precedence over ordinary exceptions.
    private static Throwable batchFailure(@Nullable Throwable previous, Throwable next) {
        return previous == null || next instanceof Error && !(previous instanceof Error) ? next : previous;
    }

    /// Reports why batch admission stopped, preserving the caller's interrupt status.
    private static Exception batchCancellation() {
        return Thread.currentThread().isInterrupted()
                ? new InterruptedException()
                : new CancellationException("Cancelled by user");
    }

    /// Returns whether this task tree was cancelled or the calling thread is interrupted.
    private boolean isCancelledOrInterrupted() {
        return isCancellationRequested() || Thread.currentThread().isInterrupted();
    }

    /// A prepared task with its executor, stage and child execution context.
    @NotNullByDefault
    final class Context<R extends @Nullable Object> implements TaskExecutionContext, TaskProgress {
        /// The task executed in this context.
        private final Task<R> task;

        /// Executor inherited by children that have no executor preference.
        private final Executor executor;

        /// Executor inherited by callbacks that consume this task's outcome.
        private Executor resultExecutor;

        /// Stage scope opened by the running task or inherited from its parent.
        private final TaskStage.@Nullable Scope stageScope;

        /// Inline context for a decorator's newly admitted source. A completed source has no context.
        private final @Nullable Context<R> preparedSource;

        /// Binds the task to its effective executor, stage and any source in the same submission.
        Context(Task<R> task, Executor executor, TaskStage.@Nullable Scope stageScope, @Nullable Context<R> preparedSource) {
            this.task = task;
            this.executor = executor;
            this.resultExecutor = executor;
            this.stageScope = stageScope;
            this.preparedSource = preparedSource;
        }

        /// Runs on the current worker when possible, otherwise submits and waits.
        private void runReady(boolean propagateWaitInterruption) throws Exception {
            if (!isCurrentExecutor(executor)) {
                submit(null, true).await(propagateWaitInterruption);
                return;
            }
            @Nullable Work<?> current = CURRENT_WORK.get();
            if (current == null || current.owner() != TaskExecution.this) {
                // A root entered directly on its executor starts its own work stack.
                Work<?> inline = newWork(null, true);
                inline.runInContext(false, null);
                inline.completedOutcome();
            } else if (current.inlineDepth >= MAX_INLINE_DEPTH
                    && (executor instanceof UnboundedExecutorService || executor == Schedulers.defaultScheduler())) {
                submit(null, false).await(propagateWaitInterruption);
            } else {
                current.inlineDepth++;
                try {
                    execute();
                } finally {
                    current.inlineDepth--;
                }
            }
        }

        /// Creates a submission that publishes its outcome on the task.
        private Work<@Nullable Void> newWork(@Nullable BatchWindow window, boolean allowHelping) {
            return new Work<>(executor, () -> {
                // A cancellation worker may publish the outcome before the requested pool starts the task.
                resultExecutor = Objects.requireNonNull(currentExecutor());
                execute();
                return null;
            }, window, allowHelping);
        }

        /// Submits the prepared task and publishes any rejection to the caller.
        private Work<?> submit(@Nullable BatchWindow window, boolean allowHelping) {
            Work<?> work = newWork(window, allowHelping);
            try {
                checkCancellation();
                work.submit(true);
            } catch (Throwable failure) {
                if (task.getState() == Task.State.READY) {
                    fail(failure);
                    work.reject(failure);
                }
            }
            return work;
        }

        /// Runs a task and its prepared sources without growing the stack for each decorator.
        private void execute() {
            try {
                @Nullable ArrayDeque<Context<R>> decorators = null;
                Context<R> current = this;
                @Nullable Throwable failure;
                while (true) {
                    try {
                        current.startBody();
                    } catch (Throwable cause) {
                        failure = normalizeFailure(cause);
                        current.fail(failure);
                        break;
                    }
                    if (current.preparedSource == null) {
                        failure = completeBody(current);
                        break;
                    }
                    if (decorators == null)
                        decorators = new ArrayDeque<>();
                    decorators.push(current);
                    current = current.preparedSource;
                }

                while (decorators != null && !decorators.isEmpty()) {
                    Context<R> outer = decorators.pop();
                    outer.resultExecutor = current.resultExecutor;
                    if (failure == null)
                        failure = completeBody(outer);
                    else
                        finishTask(outer.task, outer.stageScope, null, failure);
                    current = outer;
                }
            } finally {
                if (task.isChild())
                    Thread.interrupted();
            }
        }

        /// Isolates interruption for a child dispatch. Inline sources share the outer task's dispatch.
        private Throwable normalizeFailure(Throwable failure) {
            Throwable cause = Lang.resolveException(failure);
            if (task.isChild())
                Thread.interrupted();
            if (cause instanceof InterruptedException)
                cause = new CancellationException(cause.getMessage()).initCause(cause);
            return cause;
        }

        /// Logs successful completion for significant tasks.
        private void logTaskFinished() {
            if (task.getSignificance().shouldLog())
                LOG.trace("Task finished: " + task.displayName());
        }

        /// Marks the task running and notifies start listeners, checking cancellation around each step.
        private void startBody() {
            checkCancellation();
            if (task.getSignificance().shouldLog())
                LOG.trace("Executing task: " + task.displayName());
            task.markRunning();
            notifyListeners(listener -> listener.onTaskStarted(task, stageScope));
            checkCancellation();
        }

        /// Invokes a started task or its decorator callback, returning any published failure.
        private @Nullable Throwable completeBody(Context<R> body) {
            R result;
            try {
                if (body.task instanceof Task.Decorator<R> decorator) {
                    result = decorator.source.completedOutcome();
                    decorator.onSourceSuccess(body);
                } else {
                    result = body.task.execute(body);
                }
                body.checkCancellation();
            } catch (Throwable cause) {
                Throwable failure = normalizeFailure(cause);
                finishTask(body.task, body.stageScope, null, failure);
                return failure;
            }
            finishTask(body.task, body.stageScope, result, null);
            body.logTaskFinished();
            return null;
        }

        /// Closes any prepared sources whose bodies were skipped before reporting this task's failure.
        private void fail(Throwable cause) {
            @Nullable ArrayDeque<Context<R>> readySources = null;
            for (@Nullable Context<R> source = preparedSource;
                 source != null && source.task.getState() == Task.State.READY;
                 source = source.preparedSource) {
                if (readySources == null)
                    readySources = new ArrayDeque<>();
                readySources.push(source);
            }
            if (readySources != null) {
                while (!readySources.isEmpty()) {
                    Context<R> source = readySources.pop();
                    finishTask(source.task, source.stageScope, null, cause);
                }
            }
            finishTask(task, stageScope, null, cause);
        }

        /// {@inheritDoc}
        @Override
        public boolean isCancelled() {
            return isCancelledOrInterrupted();
        }

        /// {@inheritDoc}
        @Override
        public TaskProgress progress() {
            return this;
        }

        /// {@inheritDoc}
        @Override
        public void update(double fraction) {
            if (!(fraction >= 0 && fraction <= 1))
                throw new IllegalArgumentException("Invalid progress: " + fraction);
            notifyListeners(listener -> listener.onTaskProgress(task, fraction));
        }

        /// {@inheritDoc}
        @Override
        public void addStageItems(int count) {
            if (count < 0)
                throw new IllegalArgumentException("Negative stage item count: " + count);
            if (count > 0 && stageScope != null)
                notifyListeners(listener -> listener.onStageProgress(stageScope, 0, count));
        }

        /// {@inheritDoc}
        @Override
        public void completeStageItem() {
            if (stageScope != null)
                notifyListeners(listener -> listener.onStageProgress(stageScope, 1, 0));
        }

        /// {@inheritDoc}
        @Override
        public <T extends @Nullable Object> T run(Task<T> child) throws Exception {
            runChild(child);
            return child.completedOutcome();
        }

        /// Runs `child` and selects its outcome's executor for this task's continuations.
        /// A cached outcome, failed dispatch, or interrupted wait selects this task's body executor.
        private <T extends @Nullable Object> T delegateTo(Task<T> child) throws Exception {
            // A failed dispatch or interrupted wait produces its failure on the calling worker.
            resultExecutor = executor;
            @Nullable Context<?> prepared = runChild(child);
            if (prepared != null)
                resultExecutor = prepared.resultExecutor;
            return child.completedOutcome();
        }

        /// Returns the newly executed child's context, or null when reusing its published result.
        private @Nullable Context<?> runChild(Task<?> child) throws Exception {
            checkCancellation();
            if (!child.tryMarkReadyAsChild())
                return null;
            Context<?> prepared = prepare(child, executor, stageScope);
            prepared.runReady(true);
            return prepared;
        }

        /// {@inheritDoc}
        @Override
        public <T extends @Nullable Object> List<T> runAll(Collection<? extends Task<? extends T>> tasks) throws Exception {
            return runAll(tasks, Integer.MAX_VALUE);
        }

        /// {@inheritDoc}
        @Override
        public <T extends @Nullable Object> List<T> runAll(Collection<? extends Task<? extends T>> tasks, int maxConcurrency) throws Exception {
            if (maxConcurrency <= 0)
                throw new IllegalArgumentException("maxConcurrency must be positive");
            if (isCancelled())
                throw batchCancellation();
            @Unmodifiable List<? extends Task<? extends T>> batch = List.copyOf(tasks);
            boolean bounded = batch.size() > maxConcurrency;
            boolean helpSiblings = batch.size() > 1 && !(executor instanceof UnboundedExecutorService);
            @Nullable BatchWindow window = bounded || helpSiblings ? new BatchWindow(maxConcurrency) : null;
            // Every encountered instance gets one entry. Only newly scheduled children have work to await.
            Map<Task<? extends T>, @Nullable Work<?>> submissions = new IdentityHashMap<>(batch.size());
            List<Task<? extends T>> admitted = new ArrayList<>(batch.size());
            @Nullable Throwable failure = null;
            for (Task<? extends T> child : batch) {
                try {
                    if (bounded && window != null)
                        window.awaitSlot();
                    if (isCancelled()) {
                        failure = batchFailure(failure, batchCancellation());
                        break;
                    }
                    if (submissions.containsKey(child))
                        throw new IllegalStateException("Duplicate task in batch");
                    submissions.put(child, null);
                    if (child.tryMarkReadyAsChild()) {
                        Work<?> submitted = prepare(child, executor, stageScope).submit(window, true);
                        submissions.put(child, submitted);
                    }
                    admitted.add(child);
                } catch (Throwable e) {
                    failure = batchFailure(failure, e);
                }
            }
            return awaitBatch(admitted, submissions, failure);
        }

        /// Drains admitted tasks in input order, including after a submission or a wait fails.
        private <T extends @Nullable Object> List<T> awaitBatch(
                List<Task<? extends T>> admitted, Map<Task<? extends T>, @Nullable Work<?>> submissions,
                @Nullable Throwable failure) throws Exception {
            List<T> results = new ArrayList<>(admitted.size());
            // Defer interruption while servicing callbacks needed by admitted children.
            boolean interrupted = Thread.interrupted();
            if (interrupted && failure == null)
                failure = new InterruptedException();
            try {
                for (Task<? extends T> child : admitted) {
                    @Nullable Throwable childFailure = null;
                    try {
                        @Nullable Work<?> work = submissions.get(child);
                        if (work != null)
                            work.await(false);
                        results.add(child.completedOutcome());
                    } catch (Throwable e) {
                        childFailure = e;
                    }
                    if (Thread.interrupted() && !interrupted) {
                        interrupted = true;
                        failure = batchFailure(failure, new InterruptedException());
                    }
                    if (childFailure != null)
                        failure = batchFailure(failure, childFailure);
                }
            } finally {
                if (interrupted)
                    Thread.currentThread().interrupt();
            }
            if (failure != null)
                throw Task.rethrow(failure);
            if (isCancelled())
                throw batchCancellation();
            return results;
        }

        /// {@inheritDoc}
        @Override
        public <T extends @Nullable Object> T call(@Nullable Executor executor, Callable<T> action) throws Exception {
            if (executor == null || isCurrentExecutor(executor))
                return action.call();
            return submitCallback(executor, action).await(true);
        }

        /// Runs `action` on `requested` (or the last delegated executor when `null`) and selects
        /// that executor for this task's continuations.
        private <T extends @Nullable Object> T delegateTo(@Nullable Executor requested, Callable<T> action) throws Exception {
            Executor target = requested != null ? requested : resultExecutor;
            resultExecutor = executor;
            if (!isCurrentExecutor(target)) {
                Work<T> work = submitCallback(target, action);
                work.awaitCompletion(true);
                resultExecutor = target;
                return work.completedOutcome();
            }
            try {
                return action.call();
            } finally {
                resultExecutor = target;
            }
        }

        /// Dispatches a callback as a descendant of the current submission.
        private <T extends @Nullable Object> Work<T> submitCallback(Executor target, Callable<T> action) {
            Work<T> work = new Work<>(target, action);
            work.submit();
            return work;
        }
    }

    /// Limits the number of unfinished branches submitted by one batch.
    @NotNullByDefault
    private final class BatchWindow {
        /// Maximum number of admitted branches.
        private final int limit;

        /// Accepted branches tracked until completion, in submission order and guarded by the wait lock.
        private final Set<Work<?>> active = new LinkedHashSet<>();

        /// Wakes the submitting worker on branch completion or arrival of runnable descendants.
        private final Condition changed = waitLock.newCondition();

        /// Tracks a batch through admission and completion.
        BatchWindow(int limit) {
            this.limit = limit;
        }

        /// Waits for a slot, cancellation, or interruption, servicing work that needs the submitting worker.
        void awaitSlot() {
            // The task scheduler supplies workers for queued branches (either virtual threads or
            // ForkJoinPool compensation triggered by Condition.await). Its submitting worker can
            // service callbacks without getting stuck inside a slow branch itself.
            boolean helpQueuedBranches = currentExecutor() != Schedulers.defaultScheduler();
            while (true) {
                @Nullable Work<?> next = null;
                waitLock.lock();
                try {
                    if (active.size() < limit || isCancelledOrInterrupted())
                        return;
                    next = availableForCurrentThread(helpQueuedBranches);
                    if (next == null)
                        changed.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } finally {
                    waitLock.unlock();
                }
                if (next != null)
                    next.runWhileWaiting();
            }
        }

        /// Finds work for the waiting worker across all admitted branches.
        private @Nullable Work<?> availableForCurrentThread(boolean includeBranches) {
            for (Work<?> branch : active) {
                @Nullable Work<?> next = branch.availableForCurrentThread(includeBranches);
                if (next != null)
                    return next;
            }
            return null;
        }
    }

    /// A submission claimed once by its executor, a waiting worker, or a cancellation worker.
    @NotNullByDefault
    private final class Work<T extends @Nullable Object> extends FutureTask<T> implements ForkJoinPool.ManagedBlocker {
        /// Executor to which this work is submitted and indexed for helping.
        private final Executor executor;

        /// Executor of the current thread while this work is on its stack.
        /// Only the claiming thread accesses this field after construction.
        private Executor activeExecutor;

        /// Whether a waiting worker may take this submission from its executor.
        private final boolean canBeHelped;

        /// The admission window to release on completion, if this submission is a bounded batch item.
        private final @Nullable BatchWindow window;

        /// Shared with the batch window or created on the first wait for this submission.
        private volatile @Nullable Condition changed;

        /// Enclosing submission in this execution tree.
        private final @Nullable Work<?> parent;

        /// Enclosing work on the same thread, accessed only by that thread while running.
        private @Nullable Work<?> previousOnThread;

        /// Accepted, unclaimed descendants on constrained executors, guarded by the wait lock.
        private @Nullable Map<Executor, Set<Work<?>>> pending;

        /// Nested calls on the current stack, including work claimed while waiting.
        private int inlineDepth;

        /// Registration state of a helpable submission, guarded by the wait lock.
        private DispatchState dispatchState = DispatchState.UNREGISTERED;

        /// A worker can start a submission before its submitter registers it for helping.
        @NotNullByDefault
        private enum DispatchState {
            /// The submitter has not added this work to the helping index.
            UNREGISTERED,
            /// A waiting worker may take the work from its executor.
            QUEUED,
            /// A worker has claimed the work.
            STARTED
        }

        /// Creates a submission for the given executor.
        Work(Executor executor, Callable<T> action) {
            this(executor, action, null, true);
        }

        /// Creates a submission and associates it with its batch window, when present.
        Work(Executor executor, Callable<T> action, @Nullable BatchWindow window, boolean allowHelping) {
            super(action);
            this.executor = executor;
            this.activeExecutor = executor;
            this.canBeHelped = allowHelping && !(executor instanceof UnboundedExecutorService);
            this.window = window;
            this.changed = window == null ? null : window.changed;
            @Nullable Work<?> current = CURRENT_WORK.get();
            this.parent = current != null && current.owner() == TaskExecution.this ? current : null;
        }

        /// Returns the task tree owning this submission.
        private TaskExecution owner() {
            return TaskExecution.this;
        }

        /// Finds work for this thread among queued descendants and, if allowed, this submission.
        private @Nullable Work<?> availableForCurrentThread(boolean includeSelf) {
            // The scheduler can supply a fresh stack. A constrained executor may still need this worker.
            @Nullable Work<?> current = CURRENT_WORK.get();
            @Nullable Executor deferred = current != null && current.inlineDepth >= MAX_INLINE_DEPTH
                    ? Schedulers.defaultScheduler() : null;
            if (includeSelf && executor != deferred && dispatchState == DispatchState.QUEUED && isCurrentExecutor(executor))
                return this;
            if (pending == null || pending.isEmpty())
                return null;
            for (@Nullable Work<?> work = current; work != null; work = work.previousOnThread) {
                if (work.activeExecutor == deferred)
                    continue;
                @Nullable Set<Work<?>> available = pending.get(work.activeExecutor);
                if (available != null)
                    return available.iterator().next();
            }
            // A thread can enter the framework directly, without a matching submission on its stack.
            for (Executor candidate : pending.keySet()) {
                if (candidate instanceof SingleThreadExecutor single && single.isCurrentThread())
                    return pending.get(candidate).iterator().next();
            }
            return null;
        }

        /// Submits a callback that must run even if cancellation has been requested.
        void submit() {
            submit(false);
        }

        /// Submits the work and registers it for helping and batch completion.
        /// A task body has a cancellation check before any user code runs.
        void submit(boolean taskBody) {
            executor.execute(this);
            if ((!canBeHelped && window == null) || isDone())
                return;
            waitLock.lock();
            try {
                // Only the submitter admits branches. Completion may race with registration.
                if (window != null && !isDone())
                    window.active.add(this);
                if (!canBeHelped || dispatchState == DispatchState.STARTED)
                    return;
                dispatchState = DispatchState.QUEUED;
                updateAncestors(true);
                if (!taskBody || !(executor instanceof ThreadPoolExecutor))
                    return;
                if (!cancellationRequested) {
                    if (queuedBodies == null)
                        queuedBodies = new LinkedHashSet<>();
                    queuedBodies.add(this);
                    return;
                }
            } finally {
                waitLock.unlock();
            }
            // Cancellation raced with registration.
            scheduleCancellation();
        }

        /// Dispatches the body's initial cancellation check to the task scheduler.
        /// Running it inline could clear the submitting parent's interrupt status.
        private void scheduleCancellation() {
            Executor scheduler = Schedulers.defaultScheduler();
            scheduler.execute(() -> runInContext(true, scheduler));
        }

        /// Updates the pending work index of each ancestor in this tree.
        private void updateAncestors(boolean enqueue) {
            for (@Nullable Work<?> node = parent; node != null; node = node.parent) {
                if (enqueue) {
                    if (node.pending == null)
                        node.pending = new IdentityHashMap<>();
                    node.pending.computeIfAbsent(executor, ignored -> new LinkedHashSet<>()).add(this);
                    if (node.changed != null)
                        node.changed.signalAll();
                } else {
                    var index = Objects.requireNonNull(node.pending);
                    var available = Objects.requireNonNull(index.get(executor));
                    available.remove(this);
                    if (available.isEmpty())
                        index.remove(executor);
                }
            }
        }

        /// Publishes a submission failure to waiters.
        void reject(Throwable failure) {
            setException(failure);
        }

        /// Reads the completed submission and propagates its original failure to the caller.
        private T completedOutcome() throws Exception {
            try {
                return get();
            } catch (ExecutionException e) {
                throw Task.rethrow(Objects.requireNonNull(e.getCause()));
            }
        }

        /// Waits for the submission and propagates its result or failure.
        private T await(boolean propagateWaitInterruption) throws Exception {
            awaitCompletion(propagateWaitInterruption);
            return completedOutcome();
        }

        /// A fresh stack or an unbounded executor can finish this work without the waiting worker.
        @Override
        public boolean isReleasable() {
            return isDone();
        }

        /// Waits for publication. The caller reads the result and its exception separately.
        @Override
        public boolean block() throws InterruptedException {
            try {
                get();
            } catch (ExecutionException ignored) {
                // completedOutcome propagates the original failure.
            }
            return true;
        }

        /// Waits for completion while allowing a constrained worker to run other work for its executor.
        /// Restores the interrupt status after the work stops and reports a wait interruption if requested.
        void awaitCompletion(boolean propagateWaitInterruption) throws InterruptedException {
            boolean interrupted = false;
            boolean stackHandoff = !canBeHelped && ForkJoinTask.getPool() == executor && isCurrentExecutor(executor);
            try {
                // Even an external caller may own a single-thread executor needed by a descendant.
                if (stackHandoff || currentExecutor() instanceof UnboundedExecutorService) {
                    while (!isDone()) {
                        try {
                            ForkJoinPool.managedBlock(this);
                        } catch (InterruptedException e) {
                            interrupted = true;
                        } catch (RejectedExecutionException saturated) {
                            // A pool at its compensation limit cannot supply a fresh stack.
                            if (stackHandoff) {
                                runWhileWaiting();
                                interrupted |= Thread.interrupted();
                            }
                            break;
                        }
                    }
                }
                while (!isDone()) {
                    @Nullable Work<?> next = null;
                    waitLock.lock();
                    try {
                        if (isDone())
                            break;
                        next = window == null ? availableForCurrentThread(true) : window.availableForCurrentThread(true);
                        if (next == null) {
                            if (changed == null)
                                changed = waitLock.newCondition();
                            if (!isDone())
                                changed.await();
                        }
                    } catch (InterruptedException e) {
                        interrupted = true;
                    } finally {
                        waitLock.unlock();
                    }
                    if (next != null) {
                        next.runWhileWaiting();
                        interrupted |= Thread.interrupted();
                    }
                }
            } finally {
                if (interrupted)
                    Thread.currentThread().interrupt();
            }
            if (interrupted && propagateWaitInterruption)
                throw new InterruptedException();
        }

        /// Isolates the waiter's interrupt status from the helped work in both directions.
        private void runWhileWaiting() {
            boolean interrupted = Thread.interrupted();
            try {
                runInContext(true, executor);
            } finally {
                if (interrupted)
                    Thread.currentThread().interrupt();
            }
        }

        /// Claims work eligible for helping and removes it from its ancestors' indexes.
        private boolean tryStart() {
            waitLock.lock();
            try {
                DispatchState previous = dispatchState;
                if (previous == DispatchState.STARTED)
                    return false;
                dispatchState = DispatchState.STARTED;
                if (previous == DispatchState.UNREGISTERED)
                    return true;
                if (queuedBodies != null)
                    queuedBodies.remove(this);
                updateAncestors(false);
                return true;
            } finally {
                waitLock.unlock();
            }
        }

        /// Runs this submission once in its assigned executor context.
        @Override
        public void run() {
            runInContext(true, null);
        }

        /// Claims and runs this work on its executor or a helper, optionally restoring
        /// the thread's interrupt status on exit.
        private void runInContext(boolean restoreInterrupt, @Nullable Executor helper) {
            // A fork-join stack handoff can also be claimed by the waiting worker on saturation.
            if (!(executor instanceof UnboundedExecutorService) && !tryStart())
                return;
            if (helper != null) {
                activeExecutor = helper;
                if (executor instanceof ThreadPoolExecutor pool) {
                    // A pool may wrap submissions. tryStart() prevents a second execution.
                    try {
                        pool.remove(this);
                    } catch (RuntimeException ignored) {
                        // Removal is optional. Only this worker can complete the claimed work.
                    }
                }
            }
            boolean interrupted = restoreInterrupt && Thread.currentThread().isInterrupted();
            previousOnThread = CURRENT_WORK.get();
            inlineDepth = previousOnThread == null ? 0 : previousOnThread.inlineDepth + 1;
            CURRENT_WORK.set(this);
            try {
                super.run();
            } finally {
                if (previousOnThread == null)
                    CURRENT_WORK.remove();
                else
                    CURRENT_WORK.set(previousOnThread);
                previousOnThread = null;
                if (restoreInterrupt) {
                    if (interrupted)
                        Thread.currentThread().interrupt();
                    else
                        Thread.interrupted();
                }
            }
        }

        /// Wakes the parent waiting for this submission.
        @Override
        protected void done() {
            if (window == null && changed == null)
                return;
            waitLock.lock();
            try {
                if (window != null)
                    window.active.remove(this);
                if (changed != null)
                    changed.signalAll();
            } finally {
                waitLock.unlock();
            }
        }
    }

    /// Sets the handler for unexpected runtime exceptions reported by start or test.
    static void setUncaughtExceptionHandler(Thread.@Nullable UncaughtExceptionHandler handler) {
        uncaughtExceptionHandler = handler;
    }
}
