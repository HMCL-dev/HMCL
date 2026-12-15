// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import com.google.gson.JsonParseException;
import javafx.application.Platform;
import org.jackhuang.hmcl.util.Lang;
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

    /// Tasks whose bodies or lifecycle callbacks are on the calling thread's stack.
    private static final ThreadLocal<@Nullable ArrayDeque<Binding>> ACTIVE_TASKS = new ThreadLocal<>();

    /// Sentinel executor for a non-executable helping anchor on threads outside any task executor.
    private static final Executor NO_EXECUTOR = command -> {
        throw new AssertionError("Sentinel executor cannot run work");
    };

    /// Maximum number of nested task bodies on a worker before dispatching another submission.
    private static final int MAX_INLINE_DEPTH = 32;

    /// Handler for unexpected runtime exceptions from a root task.
    private static volatile Thread.@Nullable UncaughtExceptionHandler uncaughtExceptionHandler;

    /// Guards queued work and waits, which can link independently started executions.
    /// Untimed waits on conditions from this lock participate in [ForkJoinPool] compensation.
    private static final ReentrantLock WAIT_LOCK = new ReentrantLock();

    /// Other task bodies or lifecycle callbacks currently observing a result in this execution.
    private @Nullable Set<SharedWait> observers;

    /// Links an observed task to the binding and submission blocked on its result.
    private record SharedWait(Task<?> target, Binding binding, Binding @Unmodifiable [] callers, @Nullable Work<?> waiter) {
        /// Indexes the dependency for cycle checks and for the workers blocked on the caller.
        void register() {
            TaskExecution execution = binding.owner();
            if (execution.observers == null)
                execution.observers = Collections.newSetFromMap(new IdentityHashMap<>());
            execution.observers.add(this);
            for (@Nullable Work<?> node = waiter; node != null; node = node.parent) {
                if (node.dependencies == null)
                    node.dependencies = Collections.newSetFromMap(new IdentityHashMap<>());
                node.dependencies.add(this);
            }
            execution.signalObservers();
        }

        /// Removes the dependency when the caller leaves the shared wait.
        void unregister() {
            TaskExecution execution = binding.owner();
            Objects.requireNonNull(execution.observers).remove(this);
            if (execution.observers.isEmpty())
                execution.observers = null;
            for (@Nullable Work<?> node = waiter; node != null; node = node.parent) {
                Objects.requireNonNull(node.dependencies).remove(this);
                if (node.dependencies.isEmpty())
                    node.dependencies = null;
            }
        }
    }

    /// Tracks a worker actively helping another submission until its callbacks return.
    private record ActiveHelp(Work<?> target, Work<?> helper) {
        /// Links the waiter's ancestor chain to the helped submission.
        void register() {
            if (target.helpers == null)
                target.helpers = Collections.newSetFromMap(new IdentityHashMap<>());
            target.helpers.add(this);
            for (@Nullable Work<?> node = helper; node != null; node = node.parent) {
                if (node.helped == null)
                    node.helped = Collections.newSetFromMap(new IdentityHashMap<>());
                node.helped.add(this);
            }
        }

        /// Removes the active-helping dependency once the helped submission returns.
        void unregister() {
            Objects.requireNonNull(target.helpers).remove(this);
            if (target.helpers.isEmpty())
                target.helpers = null;
            for (@Nullable Work<?> node = helper; node != null; node = node.parent) {
                Objects.requireNonNull(node.helped).remove(this);
                if (node.helped.isEmpty())
                    node.helped = null;
            }
        }
    }

    /// Condition for shared observers, created under the lock on the first shared wait.
    private @Nullable Condition sharedChanged;

    /// Number of shared observers, updated under the lock.
    private volatile int sharedWaiters;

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

    /// Task frames blocked by this root's synchronous submission, including while helping another root.
    private volatile Binding @Unmodifiable @Nullable [] synchronousCallers;

    /// Work blocked in the call that submitted this root synchronously.
    private volatile @Nullable Work<?> synchronousParent;

    /// The execution and logical parent of an admitted task. A completed child drops both references.
    @NotNullByDefault
    static final class Binding {
        /// Marker retaining the root-only API restrictions after a child completes.
        static final Binding FINISHED_CHILD = new Binding(null);

        /// The tree that schedules this task.
        private final @Nullable TaskExecution execution;

        /// Parent in the execution tree, including decorators executed inline.
        private final @Nullable Binding parent;

        /// Extra active callers from another tree when dispatched through an outer execution context.
        private final Binding @Unmodifiable @Nullable [] extraCallers;

        /// Binding that owns the dispatch. A decorator and its reserved sources are dispatched together.
        private final Binding dispatch;

        /// Work a shared observer may help once the dispatch has been decided.
        private volatile @Nullable Work<?> work;

        /// Creates a root binding, or the completed-child marker if `execution` is null.
        private Binding(@Nullable TaskExecution execution) {
            this.execution = execution;
            this.parent = null;
            this.extraCallers = null;
            this.dispatch = this;
        }

        /// Binds a child to its parent's tree. A decorator's source shares the decorator's dispatch.
        Binding(Binding parent, boolean decoratorSource) {
            this.execution = parent.owner();
            this.parent = parent;
            this.extraCallers = captureExtraCallers(parent);
            this.dispatch = decoratorSource ? parent.dispatch : this;
        }

        /// Returns distinct active bindings on the calling thread not already on `target`'s ancestor chain.
        private static Binding @Unmodifiable @Nullable [] captureExtraCallers(Binding target) {
            @Nullable ArrayDeque<Binding> active = ACTIVE_TASKS.get();
            if (active == null || active.isEmpty())
                return null;
            @Nullable List<Binding> extra = null;
            for (Binding caller : active) {
                if (isAncestorOrSame(target, caller))
                    continue;
                if (extra == null)
                    extra = new ArrayList<>(active.size());
                boolean duplicate = false;
                for (Binding existing : extra) {
                    if (existing.dispatch == caller.dispatch) {
                        duplicate = true;
                        break;
                    }
                }
                if (!duplicate)
                    extra.add(caller);
            }
            return extra == null ? null : extra.toArray(Binding[]::new);
        }

        /// Tests whether `candidate` shares a dispatch with `target` or one of its ancestors.
        private static boolean isAncestorOrSame(Binding target, Binding candidate) {
            if (candidate.execution != target.execution)
                return false;
            for (@Nullable Binding cursor = target; cursor != null; cursor = cursor.parent) {
                if (cursor.dispatch == candidate.dispatch)
                    return true;
            }
            return false;
        }

        /// Reserves a new root execution.
        static Binding root() {
            return new Binding(new TaskExecution());
        }

        /// Returns the execution controlling this active task or root.
        TaskExecution owner() {
            return Objects.requireNonNull(execution);
        }

        /// Returns whether this binding controls a root execution.
        boolean isRoot() {
            return parent == null && execution != null;
        }

        /// Returns the execution for a root-only operation.
        TaskExecution requireRootExecution() {
            if (!isRoot())
                throw new IllegalStateException("Task has been submitted as a child");
            return owner();
        }

        /// Wakes observers when work becomes available or the task finishes, including inline tasks.
        void setWork(@Nullable Work<?> work) {
            this.work = work;
            owner().signalSharedWaiters();
        }

        /// Tracks user code that must return before this task or its ancestors can finish.
        private void enter() {
            @Nullable ArrayDeque<Binding> active = ACTIVE_TASKS.get();
            if (active == null) {
                // A worker usually enters only a few tasks before its stack is cleared.
                active = new ArrayDeque<>(4);
                ACTIVE_TASKS.set(active);
            }
            active.push(this);
        }

        /// Leaves the current task's user code.
        private void leave() {
            ArrayDeque<Binding> active = Objects.requireNonNull(ACTIVE_TASKS.get());
            active.pop();
            if (active.isEmpty())
                ACTIVE_TASKS.remove();
        }

        /// Rejects cycles through parents, synchronously started roots and existing shared waits.
        private void checkWait() {
            @Nullable ArrayDeque<Binding> active = ACTIVE_TASKS.get();
            if (active == null)
                return;
            var pending = new ArrayDeque<>(active);
            var seen = new HashSet<Binding>();
            while (!pending.isEmpty()) {
                Binding b = pending.pop();
                if (b.dispatch == dispatch)
                    throw new IllegalStateException("Cannot wait for the current task, an ancestor, or its inline source");
                if (!seen.add(b))
                    continue;
                if (b.extraCallers != null)
                    Collections.addAll(pending, b.extraCallers);
                if (b.parent != null) {
                    pending.push(b.parent);
                } else {
                    Binding @Unmodifiable @Nullable [] callers = b.owner().synchronousCallers;
                    if (callers != null)
                        Collections.addAll(pending, callers);
                }
                if (b.owner().observers != null) {
                    for (SharedWait wait : b.owner().observers) {
                        if (wait.binding.dispatch == b.dispatch && !wait.target.isDone())
                            Collections.addAll(pending, wait.callers);
                    }
                }
            }
        }
    }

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
            Executor scheduler = Schedulers.tasks();
            Work<Boolean> work = new Work<>(scheduler, () -> runToCompletion(root));
            root.binding().setWork(work);
            work.submit();
        } catch (Throwable failure) {
            if (root.getState() == Task.State.READY) {
                failure = Objects.requireNonNull(finishTask(root, null, null, failure));
                notifyExecutionFinished(root);
            }
            throw Task.rethrow(failure);
        }
    }

    /// Runs a ready root and returns its outcome, preserving the waiting thread's interrupt status.
    boolean test(Task<?> root) {
        captureSynchronousCaller();
        notifyExecutionStarted(root);
        return runToCompletion(root);
    }

    /// Runs a ready root synchronously and propagates its failure to the caller.
    <T extends @Nullable Object> T run(Task<T> root) throws Exception {
        captureSynchronousCaller();
        notifyExecutionStarted(root);
        try {
            return runRoot(root, true);
        } finally {
            notifyExecutionFinished(root);
        }
    }

    /// Delivers the start event before dispatch, exposing a helping anchor linked to the calling
    /// thread's active work so both shared waiters and callers' waiters can service nested work.
    private void notifyExecutionStarted(Task<?> root) {
        TaskListener @Unmodifiable [] listeners = taskListeners;
        if (listeners.length == 0)
            return;
        Binding binding = root.binding();
        @Nullable Work<?> previous = CURRENT_WORK.get();
        Work<@Nullable Void> anchor = new Work<>(currentExecutorOrSentinel(), previous);
        anchor.previousOnThread = previous;
        CURRENT_WORK.set(anchor);
        binding.enter();
        binding.setWork(anchor);
        try {
            notifyListeners(listeners, listener -> listener.onExecutionStarted(root));
        } finally {
            binding.leave();
            if (binding.work == anchor)
                binding.setWork(null);
            if (previous == null)
                CURRENT_WORK.remove();
            else
                CURRENT_WORK.set(previous);
            anchor.previousOnThread = null;
        }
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
            context = prepare(root, Schedulers.tasks(), null);
            context.runReady(propagateWaitInterruption);
            return root.completedOutcome();
        } catch (Throwable failure) {
            if (root.getState() == Task.State.READY) {
                failure = context != null
                        ? context.fail(failure)
                        : Objects.requireNonNull(finishTask(root, null, null, failure));
            }
            throw Task.rethrow(failure);
        }
    }

    /// Reports the root's published outcome and releases references to its listeners.
    private void notifyExecutionFinished(Task<?> root) {
        boolean success = root.getState() == Task.State.SUCCEEDED;
        try {
            var listeners = (TaskListener @Unmodifiable []) TASK_LISTENERS.getAndSet(this, FINISHED);
            notifyListeners(listeners, listener -> listener.onExecutionFinished(root, success));
        } finally {
            synchronousCallers = null;
            synchronousParent = null;
        }
    }

    /// Requests cancellation of this execution.
    void cancel() {
        cancellationRequested = true;
    }

    /// Returns whether cancellation was requested for this execution.
    boolean isCancellationRequested() {
        return cancellationRequested;
    }

    /// Captures the caller before this root can dispatch any work to another thread.
    private void captureSynchronousCaller() {
        @Nullable ArrayDeque<Binding> active = ACTIVE_TASKS.get();
        synchronousCallers = active == null ? null : active.toArray(Binding[]::new);
        synchronousParent = CURRENT_WORK.get();
    }

    /// Returns whether the next nested task needs a new submission.
    private static boolean atInlineLimit() {
        @Nullable ArrayDeque<Binding> active = ACTIVE_TASKS.get();
        return active != null && active.size() >= MAX_INLINE_DEPTH;
    }

    /// Returns the innermost executor on the calling thread.
    private static @Nullable Executor currentExecutor() {
        @Nullable Work<?> current = CURRENT_WORK.get();
        if (current != null) {
            if (current.executor != NO_EXECUTOR)
                return current.executor;
            return Platform.isFxApplicationThread() ? Schedulers.javafx() : null;
        }
        return Platform.isFxApplicationThread() ? Schedulers.javafx() : null;
    }

    /// Returns the innermost executor on the calling thread, or [#NO_EXECUTOR] outside any executor.
    private static Executor currentExecutorOrSentinel() {
        @Nullable Executor current = currentExecutor();
        return current != null ? current : NO_EXECUTOR;
    }

    /// Tests whether this thread can run work inline, including through a nested direct executor.
    private static boolean isCurrentExecutor(Executor executor) {
        for (@Nullable Work<?> work = CURRENT_WORK.get(); work != null; work = work.previousOnThread) {
            if (work.executor == executor)
                return true;
        }
        return executor == Schedulers.javafx() && Platform.isFxApplicationThread();
    }

    /// Temporary state held for one layer while iteratively preparing a decorator chain.
    private static final class PreparedFrame<T extends @Nullable Object> {
        /// The task prepared at this layer.
        private final Task<T> task;
        /// The task's execution binding.
        private final Binding binding;
        /// The calling thread's previous work before this frame installed an anchor.
        private final @Nullable Work<?> previousWork;
        /// Effective stage scope for this task.
        private TaskStage.@Nullable Scope scope;
        /// Isolated helping anchor installed by this frame, if any.
        private @Nullable Work<?> anchor;

        /// Records a frame entered during preparation.
        private PreparedFrame(Task<T> task, Binding binding, @Nullable Work<?> previousWork,
                              TaskStage.@Nullable Scope scope) {
            this.task = task;
            this.binding = binding;
            this.previousWork = previousWork;
            this.scope = scope;
        }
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
                Binding binding = current.binding();
                @Nullable Work<?> previous = CURRENT_WORK.get();
                PreparedFrame<T> frame = new PreparedFrame<>(current, binding, previous, currentScope);
                frames.add(frame);
                binding.enter();
                if (binding.dispatch.work == null)
                    frame.anchor = installAnchor(binding.dispatch, previous);
                @Unmodifiable List<TaskStage.Hint> hints = current.getStageHints();
                @Nullable TaskStage stage = current.getStage();
                if (!hints.isEmpty())
                    notifyListeners(listener -> listener.onStagesDeclared(hints));
                if (stage != null) {
                    TaskStage.Scope declared = new TaskStage.Scope(stage, current, currentScope);
                    currentScope = declared;
                    frame.scope = declared;
                    notifyListeners(listener -> listener.onStageStarted(declared));
                }
                if (current instanceof Task.Decorator<T> decorator) {
                    if (isCancelledOrInterrupted())
                        throw new CancellationException("Cancelled by user");
                    if (!decorator.source.tryMarkReadyAsChild(binding, true)) {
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
            Throwable effective = failure;
            for (int i = frames.size() - 1; i >= 0; i--) {
                PreparedFrame<T> frame = frames.get(i);
                effective = Objects.requireNonNull(finishTask(frame.task, frame.scope, null, effective));
            }
            throw Task.rethrow(effective);
        } finally {
            for (int i = frames.size() - 1; i >= 0; i--) {
                PreparedFrame<T> frame = frames.get(i);
                frame.binding.leave();
                if (frame.anchor != null)
                    uninstallAnchor(frame.binding.dispatch, frame.anchor, frame.previousWork);
            }
        }
    }

    /// Prepares a single non-decorator task without allocating a frame list.
    private <T extends @Nullable Object> Context<T> prepareLeaf(Task<T> task, Executor inheritedExecutor,
                                                                 TaskStage.@Nullable Scope scope) {
        Binding binding = task.binding();
        @Nullable Work<?> previous = CURRENT_WORK.get();
        @Nullable Work<?> anchor = null;
        binding.enter();
        try {
            if (binding.dispatch.work == null)
                anchor = installAnchor(binding.dispatch, previous);
            @Unmodifiable List<TaskStage.Hint> hints = task.getStageHints();
            @Nullable TaskStage stage = task.getStage();
            if (!hints.isEmpty())
                notifyListeners(listener -> listener.onStagesDeclared(hints));
            if (stage != null) {
                TaskStage.Scope declared = new TaskStage.Scope(stage, task, scope);
                scope = declared;
                notifyListeners(listener -> listener.onStageStarted(declared));
            }
            @Nullable Executor executor = task.getExecutor();
            return new Context<>(task, executor != null ? executor : inheritedExecutor, scope, null);
        } catch (Throwable failure) {
            throw Task.rethrow(Objects.requireNonNull(finishTask(task, scope, null, failure)));
        } finally {
            binding.leave();
            if (anchor != null)
                uninstallAnchor(binding.dispatch, anchor, previous);
        }
    }

    /// Installs an isolated helping anchor linked to the calling thread's previous work.
    private Work<@Nullable Void> installAnchor(Binding dispatch, @Nullable Work<?> previous) {
        Work<@Nullable Void> anchor = new Work<>(currentExecutorOrSentinel(), previous);
        anchor.previousOnThread = previous;
        CURRENT_WORK.set(anchor);
        dispatch.setWork(anchor);
        return anchor;
    }

    /// Restores the calling thread's previous work and detaches an installed anchor.
    private static void uninstallAnchor(Binding dispatch, Work<?> anchor, @Nullable Work<?> previous) {
        if (dispatch.work == anchor)
            dispatch.setWork(null);
        if (previous == null)
            CURRENT_WORK.remove();
        else
            CURRENT_WORK.set(previous);
        anchor.previousOnThread = null;
    }

    /// Tests whether the calling thread's work already propagates queued callbacks to the target work.
    private static boolean isDescendantWork(@Nullable Work<?> work, Work<?> ancestor) {
        for (@Nullable Work<?> current = work; current != null; current = current.parent) {
            if (current == ancestor)
                return true;
        }
        return false;
    }

    /// Releases task resources, publishes the outcome, notifies listeners, then closes the task's stage.
    ///
    /// @return the published terminal failure, or `null` on success
    private <T extends @Nullable Object> @Nullable Throwable finishTask(Task<T> task, TaskStage.@Nullable Scope scope,
                                                                        @Nullable T result, @Nullable Throwable failure) {
        Binding binding = task.binding();
        @Nullable Work<?> previous = CURRENT_WORK.get();
        @Nullable Work<?> anchor = null;
        if (previous == null || previous.owner() != TaskExecution.this || binding.dispatch.work != previous) {
            // Expose a helping anchor across cleanup and completion notifications outside an active work.
            anchor = installAnchor(binding.dispatch, previous);
        }
        boolean isolateInterrupt = !binding.isRoot();
        boolean interruptedBefore = isolateInterrupt && Thread.interrupted();
        try {
            try {
                task.onFinished(failure);
            } catch (Throwable cleanupFailure) {
                if (failure == null) {
                    failure = cleanupFailure;
                    result = null;
                } else if (failure instanceof CancellationException && !(cleanupFailure instanceof CancellationException)) {
                    if (cleanupFailure != failure)
                        cleanupFailure.addSuppressed(failure);
                    failure = cleanupFailure;
                    result = null;
                } else if (cleanupFailure != failure) {
                    failure.addSuppressed(cleanupFailure);
                }
            }
            @Nullable Throwable finalFailure = failure;
            task.finish(result, finalFailure);
            notifyListeners(listener -> listener.onTaskFinished(task, scope, finalFailure));
            if (scope != null && scope.task() == task)
                notifyListeners(listener -> listener.onStageFinished(scope, finalFailure));
            return finalFailure;
        } finally {
            if (isolateInterrupt) {
                if (interruptedBefore)
                    Thread.currentThread().interrupt();
                else
                    Thread.interrupted();
            }
            if (anchor != null)
                uninstallAnchor(binding.dispatch, anchor, previous);
        }
    }

    /// Retains the first batch failure, giving errors precedence over ordinary exceptions.
    static Throwable batchFailure(@Nullable Throwable previous, Throwable next) {
        return previous == null || next instanceof Error && !(previous instanceof Error) ? next : previous;
    }

    /// Reports why batch admission stopped, preserving the caller's interrupt status.
    static Exception batchCancellation() {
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
    private final class Context<R extends @Nullable Object> implements TaskExecutionContext, TaskProgress {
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
            boolean sameExecutor = isCurrentExecutor(executor);
            boolean stackHandoff = sameExecutor && (executor instanceof UnboundedExecutorService
                    || executor == Schedulers.tasks()) && atInlineLimit();
            if (!sameExecutor || stackHandoff) {
                submit(null, !stackHandoff).await(propagateWaitInterruption);
                return;
            }
            @Nullable Work<?> current = CURRENT_WORK.get();
            if (current != null && current.owner() == TaskExecution.this) {
                task.binding().setWork(current);
                execute();
            } else {
                // A root entered from another tree or directly on JavaFX needs its own helping index.
                Work<?> inline = newWork(null, true);
                task.binding().setWork(inline);
                @Nullable ActiveHelp crossTree = current != null ? new ActiveHelp(inline, current) : null;
                if (crossTree != null) {
                    WAIT_LOCK.lock();
                    try {
                        crossTree.register();
                    } finally {
                        WAIT_LOCK.unlock();
                    }
                }
                try {
                    inline.runInContext(false, false);
                } finally {
                    if (crossTree != null) {
                        WAIT_LOCK.lock();
                        try {
                            crossTree.unregister();
                        } finally {
                            WAIT_LOCK.unlock();
                        }
                    }
                }
                inline.completedOutcome();
            }
        }

        /// Creates a submission that publishes its outcome on the task.
        private Work<@Nullable Void> newWork(@Nullable BatchWindow window, boolean allowHelping) {
            return new Work<>(executor, () -> {
                execute();
                return null;
            }, window, allowHelping);
        }

        /// Submits the prepared task and publishes any rejection to its waiters.
        private Work<?> submit(@Nullable BatchWindow window, boolean allowHelping) {
            Work<?> work = newWork(window, allowHelping);
            Binding binding = task.binding();
            binding.enter();
            try {
                checkCancellation();
                binding.setWork(work);
                work.submit();
            } catch (Throwable failure) {
                if (task.getState() == Task.State.READY) {
                    work.reject(fail(failure));
                }
            } finally {
                binding.leave();
            }
            return work;
        }

        /// Publishes the task's result or failure before delivering completion notifications.
        private void execute() {
            if (preparedSource != null) {
                executeDecoratedChain();
                return;
            }
            Binding binding = task.binding();
            binding.enter();
            try {
                R result;
                try {
                    result = invokeBody();
                } catch (Throwable failure) {
                    fail(normalizeFailure(binding, failure));
                    return;
                }
                finishTask(task, stageScope, result, null);
                logTaskFinished();
            } finally {
                if (!binding.dispatch.isRoot())
                    Thread.interrupted();
                binding.leave();
            }
        }

        /// Executes a prepared decorator chain iteratively to avoid stack overflow on deep chains.
        private void executeDecoratedChain() {
            var entered = new ArrayDeque<Context<R>>();
            @Nullable Context<R> current = this;
            @Nullable Throwable chainFailure = null;
            try {
                while (current != null) {
                    Binding binding = current.task.binding();
                    binding.enter();
                    entered.push(current);
                    try {
                        current.startBody();
                    } catch (Throwable failure) {
                        chainFailure = current.fail(normalizeFailure(binding, failure));
                        entered.pop();
                        binding.leave();
                        break;
                    }
                    if (current.preparedSource == null) {
                        try {
                            R result;
                            if (current.task instanceof Task.Decorator<R> decorator) {
                                result = decorator.source.completedOutcome();
                                decorator.onSourceSuccess(current);
                            } else {
                                result = current.task.execute(current);
                            }
                            current.checkCancellation();
                            chainFailure = finishTask(current.task, current.stageScope, result, null);
                            if (chainFailure == null)
                                current.logTaskFinished();
                        } catch (Throwable failure) {
                            chainFailure = current.fail(normalizeFailure(binding, failure));
                        } finally {
                            entered.pop();
                            binding.leave();
                        }
                        break;
                    }
                    current = current.preparedSource;
                }

                while (!entered.isEmpty()) {
                    Context<R> outer = entered.pop();
                    Binding binding = outer.task.binding();
                    try {
                        if (outer.preparedSource != null)
                            outer.resultExecutor = outer.preparedSource.resultExecutor;
                        if (chainFailure != null) {
                            chainFailure = Objects.requireNonNull(
                                    finishTask(outer.task, outer.stageScope, null, chainFailure));
                            continue;
                        }
                        Task.Decorator<R> decorator = (Task.Decorator<R>) outer.task;
                        try {
                            R result = decorator.source.completedOutcome();
                            decorator.onSourceSuccess(outer);
                            outer.checkCancellation();
                            chainFailure = finishTask(outer.task, outer.stageScope, result, null);
                            if (chainFailure == null)
                                outer.logTaskFinished();
                        } catch (Throwable failure) {
                            chainFailure = Objects.requireNonNull(
                                    finishTask(outer.task, outer.stageScope, null, normalizeFailure(binding, failure)));
                        }
                    } finally {
                        binding.leave();
                    }
                }
            } finally {
                while (!entered.isEmpty()) {
                    Context<R> remaining = entered.pop();
                    remaining.task.binding().leave();
                }
                if (!task.binding().dispatch.isRoot())
                    Thread.interrupted();
            }
        }

        /// Normalizes a thrown failure, isolating child interruption before cleanup runs.
        private static Throwable normalizeFailure(Binding binding, Throwable failure) {
            Throwable cause = Lang.resolveException(failure);
            if (!binding.dispatch.isRoot())
                Thread.interrupted();
            if (cause instanceof InterruptedException)
                cause = new CancellationException(cause.getMessage()).initCause(cause);
            return cause;
        }

        /// Logs successful completion for significant tasks without failing the task if formatting throws.
        private void logTaskFinished() {
            if (task.getSignificance().shouldLog()) {
                try {
                    LOG.trace("Task finished: " + task.displayName());
                } catch (Throwable failure) {
                    LOG.warning("Failed to log task completion", failure);
                }
            }
        }

        /// Marks the task running and notifies start listeners, checking cancellation around each step.
        private void startBody() {
            checkCancellation();
            if (task.getSignificance().shouldLog()) {
                try {
                    LOG.trace("Executing task: " + task.displayName());
                } catch (Throwable failure) {
                    LOG.warning("Failed to log task start", failure);
                }
                checkCancellation();
            }
            task.markRunning();
            notifyListeners(listener -> listener.onTaskStarted(task, stageScope));
            checkCancellation();
        }

        /// Checks cancellation around a single task body and its start notification.
        private R invokeBody() throws Exception {
            startBody();
            R result;
            if (task instanceof Task.Decorator<R> decorator) {
                result = decorator.source.completedOutcome();
                decorator.onSourceSuccess(this);
            } else {
                result = task.execute(this);
            }
            checkCancellation();
            return result;
        }

        /// Closes any prepared sources whose bodies were skipped before reporting this task's failure.
        private Throwable fail(Throwable cause) {
            @Nullable ArrayDeque<Context<R>> readySources = null;
            for (@Nullable Context<R> source = preparedSource;
                 source != null && source.task.getState() == Task.State.READY;
                 source = source.preparedSource) {
                if (readySources == null)
                    readySources = new ArrayDeque<>();
                readySources.push(source);
            }
            Throwable effective = cause;
            if (readySources != null) {
                while (!readySources.isEmpty()) {
                    Context<R> source = readySources.pop();
                    effective = Objects.requireNonNull(finishTask(source.task, source.stageScope, null, effective));
                }
            }
            return Objects.requireNonNull(finishTask(task, stageScope, null, effective));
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
            notifyProgressListeners(listener -> listener.onTaskProgress(task, fraction));
        }

        /// {@inheritDoc}
        @Override
        public void addStageItems(int count) {
            if (count < 0)
                throw new IllegalArgumentException("Negative stage item count: " + count);
            if (count > 0 && stageScope != null)
                notifyProgressListeners(listener -> listener.onStageProgress(stageScope, 0, count));
        }

        /// {@inheritDoc}
        @Override
        public void completeStageItem() {
            if (stageScope != null)
                notifyProgressListeners(listener -> listener.onStageProgress(stageScope, 1, 0));
        }

        /// Delivers a progress notification while linking external threads to this task's observers.
        private void notifyProgressListeners(Consumer<TaskListener> notification) {
            Binding binding = task.binding();
            binding.enter();
            @Nullable Work<?> previous = CURRENT_WORK.get();
            @Nullable Work<?> ownerWork = binding.dispatch.work;
            @Nullable Work<@Nullable Void> anchor = null;
            @Nullable ActiveHelp help = null;
            if (taskListeners.length != 0 && ownerWork != null && !isDescendantWork(previous, ownerWork)) {
                anchor = new Work<>(currentExecutorOrSentinel(), previous);
                anchor.previousOnThread = previous;
                CURRENT_WORK.set(anchor);
                help = new ActiveHelp(anchor, ownerWork);
                WAIT_LOCK.lock();
                try {
                    help.register();
                } finally {
                    WAIT_LOCK.unlock();
                }
            }
            try {
                notifyListeners(notification);
            } finally {
                if (help != null) {
                    WAIT_LOCK.lock();
                    try {
                        help.unregister();
                    } finally {
                        WAIT_LOCK.unlock();
                    }
                }
                if (anchor != null) {
                    if (previous == null)
                        CURRENT_WORK.remove();
                    else
                        CURRENT_WORK.set(previous);
                    anchor.previousOnThread = null;
                }
                binding.leave();
            }
        }

        /// {@inheritDoc}
        @Override
        public <T extends @Nullable Object> T run(Task<T> child) throws Exception {
            runChild(child);
            return child.completedOutcome();
        }

        /// {@inheritDoc}
        @Override
        public <T extends @Nullable Object> T delegateTo(Task<T> child) throws Exception {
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
            if (!child.tryMarkReadyAsChild(task.binding(), false))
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
            Binding parent = task.binding();
            @Nullable Work<?> crossCaller = CURRENT_WORK.get();
            if (crossCaller != null && crossCaller.owner() == TaskExecution.this)
                crossCaller = null;
            @Nullable List<ActiveHelp> crossHelps = crossCaller != null ? new ArrayList<>(batch.size()) : null;
            // Every encountered instance gets one entry. Only newly scheduled children have work to await.
            Map<Task<? extends T>, @Nullable Work<?>> submissions = new IdentityHashMap<>(batch.size());
            List<Task<? extends T>> admitted = new ArrayList<>(batch.size());
            @Nullable Throwable failure = null;
            try {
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
                        if (child.tryMarkReadyAsChild(parent, false)) {
                            Work<?> submitted = prepare(child, executor, stageScope).submit(window, true);
                            submissions.put(child, submitted);
                            if (crossHelps != null && crossCaller != null && !submitted.isDone()) {
                                ActiveHelp help = new ActiveHelp(submitted, crossCaller);
                                WAIT_LOCK.lock();
                                try {
                                    help.register();
                                    submitted.signalHelpers();
                                } finally {
                                    WAIT_LOCK.unlock();
                                }
                                crossHelps.add(help);
                            }
                        }
                        admitted.add(child);
                    } catch (Throwable e) {
                        failure = batchFailure(failure, e);
                    }
                }

                return awaitBatch(admitted, submissions, failure);
            } finally {
                if (crossHelps != null && !crossHelps.isEmpty()) {
                    WAIT_LOCK.lock();
                    try {
                        for (ActiveHelp help : crossHelps)
                            help.unregister();
                    } finally {
                        WAIT_LOCK.unlock();
                    }
                }
            }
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

        /// {@inheritDoc}
        @Override
        public <T extends @Nullable Object> T delegateTo(@Nullable Executor requested, Callable<T> action) throws Exception {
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

        /// Dispatches a callback in this task's binding so its worker can help dependent work.
        private <T extends @Nullable Object> Work<T> submitCallback(Executor target, Callable<T> action) {
            Binding binding = task.binding();
            Binding @Unmodifiable @Nullable [] extra = Binding.captureExtraCallers(binding);
            Work<T> work = new Work<>(target, () -> {
                if (extra != null) {
                    for (int i = extra.length - 1; i >= 0; i--)
                        extra[i].enter();
                }
                binding.enter();
                try {
                    return action.call();
                } finally {
                    binding.leave();
                    if (extra != null) {
                        for (int i = 0; i < extra.length; i++)
                            extra[i].leave();
                    }
                }
            });
            work.submit();
            return work;
        }
    }

    /// Limits the number of unfinished branches submitted by one batch.
    private final class BatchWindow {
        /// Maximum number of admitted branches.
        private final int limit;

        /// Accepted branches tracked until completion, in submission order and guarded by the wait lock.
        private final Set<Work<?>> active = new LinkedHashSet<>();

        /// Wakes the submitting worker on branch completion or arrival of runnable descendants.
        private final Condition changed = WAIT_LOCK.newCondition();

        /// Tracks a batch through admission and completion.
        BatchWindow(int limit) {
            this.limit = limit;
        }

        /// Waits for a slot, cancellation, or interruption, servicing work that needs the submitting worker.
        void awaitSlot() {
            @Nullable Executor current = currentExecutor();
            // The task scheduler supplies workers for queued branches (either virtual threads or
            // ForkJoinPool compensation triggered by Condition.await). Its submitting worker can
            // service callbacks without getting stuck inside a slow branch itself.
            boolean helpQueuedBranches = current != Schedulers.tasks();
            while (true) {
                @Nullable Work<?> next = null;
                WAIT_LOCK.lock();
                try {
                    if (active.size() < limit || isCancelledOrInterrupted())
                        return;
                    next = availableFor(current, helpQueuedBranches);
                    if (next == null)
                        next = availableFromCurrentThreadHelps(current);
                    if (next == null)
                        awaitCondition(changed);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } finally {
                    WAIT_LOCK.unlock();
                }
                if (next != null)
                    next.runWhileWaiting();
            }
        }

        /// Finds work for the waiting worker across all admitted branches.
        private @Nullable Work<?> availableFor(@Nullable Executor worker, boolean includeBranches) {
            for (Work<?> branch : active) {
                @Nullable Work<?> next = branch.availableFor(worker, includeBranches);
                if (next != null)
                    return next;
            }
            return null;
        }
    }

    /// Waits for this task's published outcome, helping its submission and preserving interruption.
    boolean awaitShared(Task<?> task, Binding binding) {
        @Nullable Executor worker = currentExecutor();
        boolean interrupted = false;
        @Nullable SharedWait dependency = null;
        WAIT_LOCK.lock();
        try {
            sharedWaiters++;
            if (task.isDone())
                return false;
            binding.checkWait();
            if (sharedChanged == null)
                sharedChanged = WAIT_LOCK.newCondition();
            @Nullable ArrayDeque<Binding> active = ACTIVE_TASKS.get();
            if (active != null) {
                dependency = new SharedWait(task, binding, active.toArray(Binding[]::new), CURRENT_WORK.get());
                dependency.register();
            }
            while (!task.isDone()) {
                @Nullable Work<?> anchor = binding.dispatch.work;
                @Nullable Work<?> next = anchor == null ? null : anchor.availableFor(worker, true);
                if (next == null)
                    next = availableFromCurrentThreadHelps(worker);
                if (next == null) {
                    try {
                        awaitCondition(sharedChanged);
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                } else {
                    WAIT_LOCK.unlock();
                    try {
                        next.runWhileWaiting();
                    } finally {
                        if (Thread.interrupted())
                            interrupted = true;
                        WAIT_LOCK.lock();
                    }
                }
            }
        } finally {
            sharedWaiters--;
            if (dependency != null)
                dependency.unregister();
            WAIT_LOCK.unlock();
            if (interrupted)
                Thread.currentThread().interrupt();
        }
        return interrupted;
    }

    /// Wakes shared observers after an outcome or a submission has been published.
    private void signalSharedWaiters() {
        if (sharedWaiters == 0)
            return;
        WAIT_LOCK.lock();
        try {
            signalObservers();
        } finally {
            WAIT_LOCK.unlock();
        }
    }

    /// Wakes direct observers and workers that can now service a transitive callback,
    /// including workers waiting on threads actively helping an observed submission.
    private void signalObservers() {
        if (sharedChanged != null)
            sharedChanged.signalAll();
        if (observers == null)
            return;
        signalTransitive(this, null);
    }

    /// Walks shared-wait observers and active-helping chains together, waking every waiting worker once.
    private static void signalTransitive(@Nullable TaskExecution startTree, @Nullable Work<?> startWork) {
        var seenTrees = new HashSet<TaskExecution>();
        var pendingTrees = new ArrayDeque<TaskExecution>();
        var seenWorks = new HashSet<Work<?>>();
        var pendingWorks = new ArrayDeque<Work<?>>();
        if (startTree != null && seenTrees.add(startTree))
            pendingTrees.push(startTree);
        if (startWork != null && seenWorks.add(startWork))
            pendingWorks.push(startWork);
        while (!pendingTrees.isEmpty() || !pendingWorks.isEmpty()) {
            while (!pendingTrees.isEmpty()) {
                TaskExecution tree = pendingTrees.pop();
                if (tree.observers == null)
                    continue;
                for (SharedWait wait : tree.observers) {
                    for (@Nullable Work<?> node = wait.waiter; node != null; node = node.parent) {
                        if (node.changed != null)
                            node.changed.signalAll();
                        if (node.waitingOn != null)
                            node.waitingOn.signalAll();
                        if (node.helpers != null && seenWorks.add(node))
                            pendingWorks.push(node);
                        TaskExecution caller = node.owner();
                        if (caller.sharedWaiters != 0 && seenTrees.add(caller)) {
                            assert caller.sharedChanged != null;
                            caller.sharedChanged.signalAll();
                            if (caller.observers != null)
                                pendingTrees.push(caller);
                        }
                    }
                }
            }
            while (!pendingWorks.isEmpty()) {
                Work<?> helpedWork = pendingWorks.pop();
                if (helpedWork.helpers == null)
                    continue;
                for (ActiveHelp help : helpedWork.helpers) {
                    for (@Nullable Work<?> caller = help.helper(); caller != null; caller = caller.parent) {
                        if (caller.changed != null)
                            caller.changed.signalAll();
                        if (caller.waitingOn != null)
                            caller.waitingOn.signalAll();
                        if (caller.helpers != null && seenWorks.add(caller))
                            pendingWorks.push(caller);
                        TaskExecution owner = caller.owner();
                        if (owner.sharedWaiters != 0 && seenTrees.add(owner)) {
                            assert owner.sharedChanged != null;
                            owner.sharedChanged.signalAll();
                            if (owner.observers != null)
                                pendingTrees.push(owner);
                        }
                    }
                }
            }
        }
    }

    /// Awaits `condition` under [#WAIT_LOCK] while publishing it on this thread's active works for wakeups.
    private static void awaitCondition(Condition condition) throws InterruptedException {
        @Nullable Work<?> current = CURRENT_WORK.get();
        if (current == null) {
            condition.await();
            return;
        }
        if (current.previousOnThread == null) {
            @Nullable Condition previous = current.waitingOn;
            current.waitingOn = condition;
            try {
                condition.await();
            } finally {
                current.waitingOn = previous;
            }
            return;
        }
        var saved = new ArrayList<@Nullable Condition>(4);
        for (@Nullable Work<?> work = current; work != null; work = work.previousOnThread) {
            saved.add(work.waitingOn);
            work.waitingOn = condition;
        }
        try {
            condition.await();
        } finally {
            int i = 0;
            for (@Nullable Work<?> work = current; work != null; work = work.previousOnThread) {
                work.waitingOn = saved.get(i++);
            }
        }
    }

    /// Finds work for the waiting worker among active helping links attached to this thread's enclosing works.
    private static @Nullable Work<?> availableFromCurrentThreadHelps(@Nullable Executor worker) {
        if (worker == null || worker instanceof UnboundedExecutorService)
            return null;
        for (@Nullable Work<?> work = CURRENT_WORK.get(); work != null; work = work.previousOnThread) {
            if (work.helped == null)
                continue;
            for (ActiveHelp help : work.helped) {
                @Nullable Work<?> next = help.target().availableFor(worker, true);
                if (next != null)
                    return next;
            }
        }
        return null;
    }

    /// A submission that can be claimed once, either by its executor or by a waiting worker of that executor.
    @NotNullByDefault
    private final class Work<T extends @Nullable Object> extends FutureTask<T> implements ForkJoinPool.ManagedBlocker {
        /// Executor whose workers may run this submission.
        private final Executor executor;

        /// Whether a waiting worker may take this submission from its executor.
        private final boolean canBeHelped;

        /// The admission window to release on completion, if this submission is a bounded batch item.
        private final @Nullable BatchWindow window;

        /// Shared with the batch window or created on the first wait for this submission.
        private volatile @Nullable Condition changed;

        /// Condition currently awaited by the worker running this submission, guarded by the wait lock.
        private @Nullable Condition waitingOn;

        /// Enclosing submission, including one synchronously running this root.
        private final @Nullable Work<?> parent;

        /// Enclosing work on the same thread, accessed only by that thread while running.
        private @Nullable Work<?> previousOnThread;

        /// Accepted, unclaimed descendants on constrained executors, guarded by the wait lock.
        private @Nullable Map<Executor, Set<Work<?>>> pending;

        /// Shared results currently awaited by this submission or a descendant.
        private @Nullable Set<SharedWait> dependencies;

        /// Submissions actively being run while waiting inside this branch, guarded by the wait lock.
        private @Nullable Set<ActiveHelp> helped;

        /// Workers actively helping this submission, guarded by the wait lock.
        private @Nullable Set<ActiveHelp> helpers;

        /// Registration state of a helpable submission, guarded by the wait lock.
        private DispatchState dispatchState = DispatchState.UNREGISTERED;

        /// A worker can start a submission before its submitter registers it for helping.
        private enum DispatchState {
            /// The submitter has not added this work to the helping index.
            UNREGISTERED,
            /// A waiting worker may take the work from its executor.
            QUEUED,
            /// Either its executor or a waiting worker has claimed the work.
            STARTED
        }

        /// Creates a submission for the given executor.
        Work(Executor executor, Callable<T> action) {
            this(executor, action, null, true);
        }

        /// Creates a non-executable helping anchor linked to the calling thread's active work.
        Work(Executor executor, @Nullable Work<?> parent) {
            super(() -> null);
            this.executor = executor;
            this.canBeHelped = false;
            this.window = null;
            this.changed = null;
            this.parent = parent;
        }

        /// Creates a submission and associates it with its batch window, when present.
        Work(Executor executor, Callable<T> action, @Nullable BatchWindow window, boolean allowHelping) {
            super(action);
            this.executor = executor;
            this.canBeHelped = allowHelping && !(executor instanceof UnboundedExecutorService);
            this.window = window;
            this.changed = window == null ? null : window.changed;
            this.parent = enclosingWork();
        }

        /// Finds the innermost active work for this execution on the calling thread, falling back to synchronousParent.
        private @Nullable Work<?> enclosingWork() {
            for (@Nullable Work<?> work = CURRENT_WORK.get(); work != null; work = work.previousOnThread) {
                if (work.owner() == TaskExecution.this)
                    return work;
            }
            return synchronousParent;
        }

        /// Returns the task tree owning this submission.
        private TaskExecution owner() {
            return TaskExecution.this;
        }

        /// Finds work for the given worker among the descendants or, if allowed, this submission.
        private @Nullable Work<?> availableFor(@Nullable Executor worker, boolean includeSelf) {
            if (worker == null)
                return null;
            @Nullable Work<?> next = queuedForCurrentThread(includeSelf);
            if (next != null || (dependencies == null && helped == null) || worker instanceof UnboundedExecutorService)
                return next;
            // Follow only waits and active helping inside this branch. Inline tasks can share an anchor.
            var seen = new HashSet<Work<?>>();
            var branches = new ArrayDeque<Work<?>>();
            branches.push(this);
            while (!branches.isEmpty()) {
                Work<?> branch = branches.pop();
                if (!seen.add(branch))
                    continue;
                if (branch.dependencies != null) {
                    for (SharedWait wait : branch.dependencies) {
                        @Nullable Work<?> target = wait.binding.dispatch.work;
                        if (target == null || wait.target.isDone())
                            continue;
                        next = target.queuedForCurrentThread(true);
                        if (next != null)
                            return next;
                        branches.push(target);
                    }
                }
                if (branch.helped != null) {
                    for (ActiveHelp help : branch.helped) {
                        Work<?> target = help.target();
                        next = target.queuedForCurrentThread(true);
                        if (next != null)
                            return next;
                        branches.push(target);
                    }
                }
            }
            return null;
        }

        /// Looks up accepted work on this branch without following shared waits.
        private @Nullable Work<?> queuedForCurrentThread(boolean includeSelf) {
            if (includeSelf && dispatchState == DispatchState.QUEUED && isCurrentExecutor(executor))
                return this;
            if (pending == null)
                return null;
            for (@Nullable Work<?> work = CURRENT_WORK.get(); work != null; work = work.previousOnThread) {
                @Nullable Set<Work<?>> available = pending.get(work.executor);
                if (available != null)
                    return available.iterator().next();
            }
            @Nullable Set<Work<?>> fx = pending.get(Schedulers.javafx());
            return fx != null && Platform.isFxApplicationThread() ? fx.iterator().next() : null;
        }

        /// Submits the work, then registers it with its batch window and waiting workers as needed.
        void submit() {
            @Nullable Work<?> caller = CURRENT_WORK.get();
            @Nullable ActiveHelp crossTree = caller != null && caller.owner() != TaskExecution.this
                    ? new ActiveHelp(this, caller) : null;
            if (crossTree != null) {
                WAIT_LOCK.lock();
                try {
                    crossTree.register();
                } finally {
                    WAIT_LOCK.unlock();
                }
            }
            try {
                executor.execute(this);
            } finally {
                if (crossTree != null) {
                    WAIT_LOCK.lock();
                    try {
                        crossTree.unregister();
                    } finally {
                        WAIT_LOCK.unlock();
                    }
                }
            }
            if ((!canBeHelped && window == null) || isDone())
                return;
            WAIT_LOCK.lock();
            try {
                // Only the submitter admits branches. Completion may race with registration.
                if (window != null && !isDone())
                    window.active.add(this);
                if (!canBeHelped || dispatchState == DispatchState.STARTED)
                    return;
                dispatchState = DispatchState.QUEUED;
                updateAncestors(true);
                if (helpers != null)
                    signalHelpers();
                signalObservers();
            } finally {
                WAIT_LOCK.unlock();
            }
        }

        /// Updates the index of each enclosing submission, including synchronous callers in other trees.
        private void updateAncestors(boolean enqueue) {
            for (@Nullable Work<?> node = parent; node != null; node = node.parent) {
                if (enqueue) {
                    if (node.pending == null)
                        node.pending = new IdentityHashMap<>();
                    node.pending.computeIfAbsent(executor, ignored -> new LinkedHashSet<>()).add(this);
                    if (node.changed != null)
                        node.changed.signalAll();
                    if (node.waitingOn != null)
                        node.waitingOn.signalAll();
                    if (node.helpers != null)
                        node.signalHelpers();
                    if (node.owner() != TaskExecution.this && node.owner().sharedWaiters != 0)
                        node.owner().signalObservers();
                } else {
                    var index = Objects.requireNonNull(node.pending);
                    var available = Objects.requireNonNull(index.get(executor));
                    available.remove(this);
                    if (available.isEmpty())
                        index.remove(executor);
                }
            }
        }

        /// Wakes workers waiting on threads that are actively helping or synchronously awaiting this submission.
        private void signalHelpers() {
            signalTransitive(null, this);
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
            @Nullable Executor current = currentExecutor();
            @Nullable Work<?> caller = CURRENT_WORK.get();
            @Nullable ActiveHelp crossTree = caller != null && caller.owner() != TaskExecution.this && !isDone()
                    ? new ActiveHelp(this, caller) : null;
            if (crossTree != null) {
                WAIT_LOCK.lock();
                try {
                    crossTree.register();
                    signalHelpers();
                } finally {
                    WAIT_LOCK.unlock();
                }
            }
            boolean interrupted = false;
            boolean stackHandoff = !canBeHelped && ForkJoinTask.getPool() == executor && isCurrentExecutor(executor);
            try {
                if (stackHandoff || current instanceof UnboundedExecutorService || current == null) {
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
                    WAIT_LOCK.lock();
                    try {
                        if (isDone())
                            break;
                        next = window == null ? availableFor(current, true) : window.availableFor(current, true);
                        if (next == null)
                            next = availableFromCurrentThreadHelps(current);
                        if (next == null) {
                            if (changed == null)
                                changed = WAIT_LOCK.newCondition();
                            if (!isDone())
                                awaitCondition(changed);
                        }
                    } catch (InterruptedException e) {
                        interrupted = true;
                    } finally {
                        WAIT_LOCK.unlock();
                    }
                    if (next != null) {
                        next.runWhileWaiting();
                        interrupted |= Thread.interrupted();
                    }
                }
            } finally {
                if (crossTree != null) {
                    WAIT_LOCK.lock();
                    try {
                        crossTree.unregister();
                    } finally {
                        WAIT_LOCK.unlock();
                    }
                }
                if (interrupted)
                    Thread.currentThread().interrupt();
            }
            if (interrupted && propagateWaitInterruption)
                throw new InterruptedException();
        }

        /// Isolates the waiter's interrupt status from the helped work in both directions
        /// and keeps the helping dependency visible until all completion callbacks return.
        private void runWhileWaiting() {
            @Nullable Work<?> helper = CURRENT_WORK.get();
            @Nullable ActiveHelp activeHelp = helper != null && helper != this ? new ActiveHelp(this, helper) : null;
            if (activeHelp != null) {
                WAIT_LOCK.lock();
                try {
                    activeHelp.register();
                } finally {
                    WAIT_LOCK.unlock();
                }
            }
            boolean interrupted = Thread.interrupted();
            try {
                runInContext(true, true);
            } finally {
                if (interrupted)
                    Thread.currentThread().interrupt();
                if (activeHelp != null) {
                    WAIT_LOCK.lock();
                    try {
                        activeHelp.unregister();
                    } finally {
                        WAIT_LOCK.unlock();
                    }
                }
            }
        }

        /// Claims work eligible for helping and removes it from its ancestors' indexes.
        private boolean tryStart() {
            WAIT_LOCK.lock();
            try {
                DispatchState previous = dispatchState;
                if (previous == DispatchState.STARTED)
                    return false;
                dispatchState = DispatchState.STARTED;
                if (previous == DispatchState.UNREGISTERED)
                    return true;
                updateAncestors(false);
                return true;
            } finally {
                WAIT_LOCK.unlock();
            }
        }

        /// Runs this submission once in its assigned executor context.
        @Override
        public void run() {
            runInContext(true, false);
        }

        /// Executor dispatches restore the thread for its next event. Inline calls retain wait interruptions.
        private void runInContext(boolean restoreInterrupt, boolean helped) {
            // A fork-join stack handoff can also be claimed by the waiting worker on saturation.
            if (!(executor instanceof UnboundedExecutorService) && !tryStart())
                return;
            if (helped && executor instanceof ThreadPoolExecutor pool)
                pool.remove(this);
            boolean interrupted = restoreInterrupt && Thread.currentThread().isInterrupted();
            previousOnThread = CURRENT_WORK.get();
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
            WAIT_LOCK.lock();
            try {
                if (window != null)
                    window.active.remove(this);
                if (changed != null)
                    changed.signalAll();
            } finally {
                WAIT_LOCK.unlock();
            }
        }
    }

    /// Sets the handler for unexpected runtime exceptions reported by start or test.
    static void setUncaughtExceptionHandler(Thread.@Nullable UncaughtExceptionHandler handler) {
        uncaughtExceptionHandler = handler;
    }
}
