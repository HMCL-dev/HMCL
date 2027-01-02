// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/// Exercises synchronous child execution across worker pools and lifecycle boundaries.
@NotNullByDefault
final class TaskExecutionContextTest {
    /// A child on another single-thread pool can return to its parent's worker.
    @Test
    void returnsToWaitingWorker() {
        ExecutorService parentPool = Executors.newSingleThreadExecutor();
        ExecutorService childPool = Executors.newSingleThreadExecutor();
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                Task<Integer> root = task(parentPool, parent -> {
                    Thread parentThread = Thread.currentThread();
                    Task<Integer> child = task(childPool, context -> {
                        assertNotSame(parentThread, Thread.currentThread());
                        return context.call(parentPool, () -> {
                            assertSame(parentThread, Thread.currentThread());
                            return 17;
                        });
                    });
                    return parent.run(child);
                });
                assertEquals(17, root.run());
            });
        } finally {
            parentPool.shutdownNow();
            childPool.shutdownNow();
        }
    }

    /// A direct executor retains access to the enclosing worker for both inline and queued children.
    @Test
    void directExecutorReturnsToEnclosingWorker() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Thread thread = worker.submit(Thread::currentThread).get(10, TimeUnit.SECONDS);
            Task<Thread> root = task(worker, parent -> parent.run(task(Runnable::run, context -> {
                assertSame(thread, context.run(Task.supplyAsync(worker, Thread::currentThread)));
                assertSame(thread, context.call(worker, Thread::currentThread));
                assertSame(thread, context.runAll(List.of(Task.supplyAsync(worker, Thread::currentThread))).get(0));
                return context.run(task(Schedulers.io(), child -> child.call(worker, Thread::currentThread)));
            })));
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertSame(thread, root.run()));
        } finally {
            worker.shutdownNow();
        }
    }

    /// An interrupted parent can still service a queued descendant on its own worker.
    @Test
    void interruptedWaitDrainsQueuedDescendant() throws Exception {
        ExecutorService parent = Executors.newSingleThreadExecutor();
        ExecutorService child = Executors.newSingleThreadExecutor();
        try {
            CompletableFuture<Boolean> queued = new CompletableFuture<>();
            Executor interruptAfterSubmission = command -> {
                child.execute(command);
                queued.orTimeout(10, TimeUnit.SECONDS).join();
                Thread.currentThread().interrupt();
            };
            Task<Integer> descendant = Task.supplyAsync(parent, () -> 42);
            Task<?> branch = task(interruptAfterSubmission, context -> context.runAll(
                    List.of(descendant, Task.supplyAsync(Runnable::run, () -> queued.complete(true)))));
            task(parent, context -> {
                try {
                    assertThrows(InterruptedException.class, () -> context.run(branch));
                    assertTrue(Thread.currentThread().isInterrupted());
                    assertEquals(42, descendant.resultNow());
                } finally {
                    Thread.interrupted();
                }
                return null;
            }).run();
        } finally {
            child.shutdownNow();
            parent.shutdownNow();
        }
    }

    /// Children inherit their executor through batches. A separately submitted root uses the task scheduler.
    @Test
    void distinguishesInheritedAndRootExecutors() throws Exception {
        ExecutorService parent = Executors.newSingleThreadExecutor();
        ExecutorService other = Executors.newSingleThreadExecutor();
        try {
            Thread otherWorker = other.submit(Thread::currentThread).get(10, TimeUnit.SECONDS);
            task(parent, context -> {
                Thread parentWorker = Thread.currentThread();
                assertNotSame(parentWorker, Task.supplyAsync(Thread::currentThread).run());

                Task<List<Thread>> branch = task(children -> children.runAll(List.of(
                        Task.supplyAsync(Thread::currentThread),
                        task(other, nested -> nested.run(Task.supplyAsync(Thread::currentThread))))));
                assertEquals(List.of(parentWorker, otherWorker), context.run(branch));
                return null;
            }).run();
        } finally {
            parent.shutdownNow();
            other.shutdownNow();
        }
    }

    /// Models an event thread whose callbacks are dispatched through the supplied executor.
    @NotNullByDefault
    private record EventExecutor(Thread thread, Executor dispatcher) implements SingleThreadExecutor {
        /// {@inheritDoc}
        @Override
        public boolean isCurrentThread() {
            return Thread.currentThread() == thread;
        }

        /// {@inheritDoc}
        @Override
        public void execute(Runnable command) {
            dispatcher.execute(command);
        }
    }

    /// The owning thread runs work inline, while callers outside it dispatch to that thread.
    @Test
    void singleThreadExecutorRunsInlineOrDispatches() throws Exception {
        Thread owner = Thread.currentThread();
        Executor reject = command -> fail("Work on the current thread should run inline");
        Task<Thread> inline = task(new EventExecutor(owner, reject), context ->
                context.call(new EventExecutor(owner, reject), Thread::currentThread));
        assertSame(owner, inline.run());

        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Thread targetOwner = worker.submit(Thread::currentThread).get(10, TimeUnit.SECONDS);
            SingleThreadExecutor target = new EventExecutor(targetOwner, worker);
            Task<Thread> dispatched = task(context -> context.call(target, Thread::currentThread));
            assertSame(targetOwner, dispatched.run());
        } finally {
            worker.shutdownNow();
        }
    }

    /// An external event thread can service a callback from a child on a different executor.
    @Test
    void returnsToExternalSingleThreadExecutor() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Thread owner = worker.submit(Thread::currentThread).get(10, TimeUnit.SECONDS);
            SingleThreadExecutor target = new EventExecutor(owner, worker);
            Task<Thread> child = task(Schedulers.io(), context -> context.call(target, Thread::currentThread));
            Task<Thread> root = task(context -> context.run(child));
            var result = worker.submit(root::run);
            assertSame(owner, result.get(10, TimeUnit.SECONDS));
        } finally {
            worker.shutdownNow();
        }
    }

    /// A completed source is reused on the current executor even after its original executor shuts down.
    @Test
    void composesAfterSourceCompletion() throws Exception {
        ExecutorService original = Executors.newSingleThreadExecutor();
        AtomicInteger calls = new AtomicInteger();
        Task<Integer> source = Task.supplyAsync(original, calls::incrementAndGet);
        try {
            assertEquals(1, source.run());
        } finally {
            original.shutdownNow();
        }
        Task<Integer> root = task(Runnable::run, context -> {
            Thread worker = Thread.currentThread();
            return context.run(source.thenApply(value -> {
                assertSame(worker, Thread.currentThread());
                return value + 10;
            }));
        });
        AtomicInteger sourceEvents = new AtomicInteger();
        root.addTaskListener(new TaskListener() {
            /// Counts any repeated lifecycle event emitted for the completed source.
            @Override
            public void onTaskStarted(Task<?> task, TaskStage.@Nullable Scope scope) {
                if (task == source)
                    sourceEvents.incrementAndGet();
            }

            /// Counts any repeated completion event emitted for the completed source.
            @Override
            public void onTaskFinished(Task<?> task, TaskStage.@Nullable Scope scope, @Nullable Throwable failure) {
                if (task == source)
                    sourceEvents.incrementAndGet();
            }
        });
        assertEquals(11, root.run());
        assertEquals(1, calls.get());
        assertEquals(0, sourceEvents.get());
    }

    /// Cancellation lets an active child finish, skips success callbacks, and reaches the completion observer.
    @Test
    void cancellationPropagatesThroughRunningTree() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean bodyFinished = new AtomicBoolean();
        AtomicBoolean continued = new AtomicBoolean();
        List<@Nullable Throwable> observed = new ArrayList<>();
        Task<Integer> completed = Task.completed(42);
        Task<@Nullable Void> child = task(Schedulers.io(), context -> {
            entered.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            assertThrows(CancellationException.class, context::checkCancellation);
            bodyFinished.set(true);
            return null;
        });
        Task<?> root = task(parent -> {
            parent.run(completed);
            try {
                return parent.run(child);
            } finally {
                assertTrue(parent.isCancelled());
            }
        }).thenRun(() -> continued.set(true)).whenComplete((value, failure) -> observed.add(failure));

        CompletableFuture<Boolean> outcome = CompletableFuture.supplyAsync(root::test);
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            root.cancel();
            assertTrue(root.isCancellationRequested());
            assertFalse(root.isCancelled());
            assertFalse(child.isCancelled());
        } finally {
            release.countDown();
        }
        assertFalse(outcome.get(10, TimeUnit.SECONDS));
        assertTrue(bodyFinished.get());
        assertFalse(continued.get());
        assertTrue(root.isCancelled());
        assertTrue(child.isCancelled());
        assertEquals(42, completed.resultNow());
        assertEquals(List.of(root.exceptionNow()), observed);
    }

    /// Creates a single-worker pool that reports queued submissions before execute returns.
    private static ThreadPoolExecutor singleWorkerPool(Runnable onQueued) {
        return new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(2)) {
            /// Runs the hook on the submitting thread while the worker is occupied.
            @Override
            public void execute(Runnable command) {
                super.execute(command);
                if (!getQueue().isEmpty())
                    onQueued.run();
            }
        };
    }

    /// Cancels the tree once its submissions are queued and awaits the root's terminal event.
    private static void cancelWhenQueued(Task<?> root, CountDownLatch queued) throws Exception {
        var done = completionOf(root);
        root.start();
        assertTrue(queued.await(5, TimeUnit.SECONDS));
        root.cancel();
        assertFalse(done.get(5, TimeUnit.SECONDS));
        assertTrue(root.isCancelled());
    }

    /// Cancelling a queued root or bounded batch item does not require freeing a
    /// worker in the occupied pool. The task and its decorator each finish once.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cancelsQueuedTaskBeforeWorkerBecomesAvailable(boolean batch) throws Exception {
        var queued = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var pool = singleWorkerPool(queued::countDown);
        var occupied = pool.submit(() -> release.await(30, TimeUnit.SECONDS));
        var task = Task.supplyAsync(pool, () -> fail("Cancelled body was invoked"));
        var decorated = task.withCounter();
        var next = Task.supplyAsync(pool, () -> fail("Unexpected admission after cancellation"));
        Task<?> root = batch ? Task.allOf(List.of(decorated, next), 1) : decorated;
        var finished = new CopyOnWriteArrayList<Task<?>>();
        root.addTaskListener(new TaskListener() {
            /// Records the terminal events in the order in which they are delivered.
            @Override
            public void onTaskFinished(Task<?> task, TaskStage.@Nullable Scope scope, @Nullable Throwable failure) {
                finished.add(task);
            }
        });
        try {
            cancelWhenQueued(root, queued);
            assertTrue(task.isCancelled());
            assertTrue(decorated.isCancelled());
            assertEquals(Task.State.NEW, next.getState());
            assertTrue(pool.getQueue().isEmpty());
            assertFalse(occupied.isDone());
            release.countDown();
            assertTrue(occupied.get(5, TimeUnit.SECONDS));
            assertEquals(batch ? List.of(task, decorated, root) : List.of(task, decorated), finished);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    /// Cancellation completes whether removing the unwrapped submission returns false or throws.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancelsWrappedSubmissionBeforeWorkerBecomesAvailable(boolean rejectRemoval) throws Exception {
        var queued = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var pool = new ScheduledThreadPoolExecutor(1) {
            /// Models a queue that rejects removal keys of the wrong type.
            @Override
            public boolean remove(Runnable task) {
                if (rejectRemoval)
                    throw new ClassCastException("Expected a scheduled future");
                return super.remove(task);
            }
        };
        try {
            var occupied = pool.submit(() -> release.await(30, TimeUnit.SECONDS));
            var calls = new AtomicInteger();
            var source = Task.supplyAsync(pool, calls::incrementAndGet);
            cancelWhenQueued(Task.allOf(source, Task.runAsync(Runnable::run, queued::countDown)), queued);
            assertTrue(source.isCancelled());
            assertFalse(occupied.isDone());
            release.countDown();
            // Drain the wrapper and verify that it cannot start the cancelled body.
            assertEquals(0, pool.submit(calls::get).get(5, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    /// Default failure observers must not be queued back onto the occupied pool.
    @ParameterizedTest
    @ValueSource(strings = {"whenComplete", "handle"})
    void observesQueuedCancellationBeforeWorkerBecomesAvailable(String method) throws Exception {
        var queued = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var pool = singleWorkerPool(queued::countDown);
        try {
            var occupied = pool.submit(() -> release.await(30, TimeUnit.SECONDS));
            var source = Task.supplyAsync(pool, () -> fail("Cancelled body ran")).withCounter();
            List<@Nullable Throwable> observed = new ArrayList<>();
            Task<?> root = switch (method) {
                case "whenComplete" -> source.whenComplete((value, failure) -> observed.add(failure));
                case "handle" -> source.handle((value, failure) -> observed.add(failure));
                default -> throw new AssertionError(method);
            };
            cancelWhenQueued(root, queued);
            assertTrue(source.isCancelled());
            assertFalse(occupied.isDone());
            assertEquals(List.of(source.exceptionNow()), observed);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    /// An event thread waiting for a queued root can service its cancellation listener.
    @Test
    void returnsToEventThreadDuringQueuedCancellation() throws Exception {
        var queued = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var pool = singleWorkerPool(queued::countDown);
        var events = Executors.newSingleThreadExecutor();
        var callbacks = new ArrayBlockingQueue<Runnable>(1);
        try {
            var occupied = pool.submit(() -> release.await(30, TimeUnit.SECONDS));
            Thread owner = events.submit(Thread::currentThread).get(5, TimeUnit.SECONDS);
            var target = new EventExecutor(owner, callbacks::add);
            var calledOnOwner = new AtomicBoolean();
            var root = Task.supplyAsync(pool, () -> fail("Cancelled body ran"));
            root.addTaskListener(new TaskListener() {
                /// Waits for the event thread before completing the root dispatch.
                @Override
                public void onTaskFinished(Task<?> task, TaskStage.@Nullable Scope scope, @Nullable Throwable failure) {
                    TaskExecution.tryRunAndWait(target, () -> calledOnOwner.set(target.isCurrentThread()));
                }
            });
            var result = events.submit(root::test);
            assertTrue(queued.await(5, TimeUnit.SECONDS));
            root.cancel();
            assertFalse(result.get(5, TimeUnit.SECONDS));
            assertTrue(root.isCancelled());
            assertTrue(calledOnOwner.get());
            assertFalse(occupied.isDone());
        } finally {
            // Unblock the listener even if the waiting event thread failed to help.
            callbacks.forEach(Runnable::run);
            release.countDown();
            pool.shutdownNow();
            events.shutdownNow();
        }
    }

    /// A listener awaiting the event thread must not prevent cancellation of the
    /// other branch that the event thread is waiting for.
    @Test
    void cancelsQueuedSiblingsWhileListenerWaitsForEventThread() throws Exception {
        var events = Executors.newSingleThreadExecutor();
        var pool = Executors.newFixedThreadPool(1);
        var release = new CountDownLatch(1);
        try {
            var occupied = pool.submit(() -> release.await(30, TimeUnit.SECONDS));
            Thread owner = events.submit(Thread::currentThread).get(5, TimeUnit.SECONDS);
            var target = new EventExecutor(owner, events);
            var first = Task.runAsync(pool, () -> fail("First body ran"));
            var second = Task.runAsync(pool, () -> fail("Second body ran"));
            // This inline marker runs only after both submissions have been registered.
            var queued = new CountDownLatch(1);
            var marker = Task.runAsync(Runnable::run, queued::countDown);
            var branch = task(target, context -> context.runAll(List.of(second, marker)));
            var root = Task.allOf(first, branch);
            var calledOnOwner = new AtomicBoolean();
            root.addTaskListener(new TaskListener() {
                /// Waits for the event thread to return from the other branch.
                @Override
                public void onTaskFinished(Task<?> task, TaskStage.@Nullable Scope scope, @Nullable Throwable failure) {
                    if (task == first)
                        TaskExecution.tryRunAndWait(target, () -> calledOnOwner.set(target.isCurrentThread()));
                }
            });
            cancelWhenQueued(root, queued);
            assertTrue(first.isCancelled());
            assertTrue(second.isCancelled());
            assertTrue(calledOnOwner.get());
            assertFalse(occupied.isDone());
        } finally {
            release.countDown();
            pool.shutdown();
            events.shutdown();
        }
    }

    /// A cancellation request received before execute returns must not let a skipped
    /// child clear an interruption belonging to the submitting parent.
    @Test
    void preservesInterruptionWhenCancellationRacesWithSubmission() throws Exception {
        var cancel = new CompletableFuture<Runnable>();
        var release = new CountDownLatch(1);
        var pool = singleWorkerPool(() -> {
            cancel.join().run();
            Thread.currentThread().interrupt();
        });
        var occupied = pool.submit(() -> release.await(30, TimeUnit.SECONDS));
        try {
            Task<Integer> child = Task.supplyAsync(pool, () -> fail("Cancelled child ran"));
            var interrupted = new AtomicBoolean();
            Task<Integer> root = task(context -> {
                try {
                    return context.run(child);
                } finally {
                    interrupted.set(Thread.interrupted());
                }
            });
            cancel.complete(root::cancel);
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertThrows(CancellationException.class, root::run));
            assertTrue(interrupted.get());
            assertTrue(child.isCancelled());
            assertTrue(pool.getQueue().isEmpty());
            assertFalse(occupied.isDone());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    /// Cancelling after dispatch keeps queued success callbacks from running.
    @ParameterizedTest
    @ValueSource(strings = {"thenApply", "thenCompose"})
    void skipsQueuedSuccessCallbackAfterCancellation(String method) throws Exception {
        CountDownLatch submitted = new CountDownLatch(1);
        CompletableFuture<@Nullable Void> release = new CompletableFuture<>();
        Executor executor = command -> {
            submitted.countDown();
            release.orTimeout(10, TimeUnit.SECONDS).join();
            command.run();
        };
        AtomicInteger calls = new AtomicInteger();
        Task<Integer> source = Task.completed(1);
        Task<?> continuation = switch (method) {
            case "thenApply" -> source.thenApplyAsync(executor, value -> calls.incrementAndGet());
            case "thenCompose" -> source.thenComposeAsync(executor, value -> Task.completed(calls.incrementAndGet()));
            default -> throw new AssertionError(method);
        };
        CompletableFuture<Boolean> outcome = CompletableFuture.supplyAsync(continuation::test);
        try {
            assertTrue(submitted.await(10, TimeUnit.SECONDS));
            continuation.cancel();
        } finally {
            release.complete(null);
        }
        assertFalse(outcome.get(10, TimeUnit.SECONDS));
        assertTrue(continuation.isCancelled());
        assertEquals(0, calls.get());
    }

    /// A cancelled parent leaves an unsubmitted child available for reuse through either submission API.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void leavesNewChildUnsubmittedAfterCancellation(boolean batch) throws Exception {
        Task<Integer> child = Task.completed(42);
        Task<Integer> completed = Task.completed(1);
        completed.run();
        Task<Integer> root = new Task<>() {
            /// Cancels the tree before attempting to submit the child.
            @Override
            public Integer execute(TaskExecutionContext context) throws Exception {
                cancel();
                if (batch)
                    assertThrows(CancellationException.class, () -> context.runAll(List.of(completed)));
                else
                    assertThrows(CancellationException.class, () -> context.run(completed));
                return batch ? context.runAll(List.of(child)).get(0) : context.run(child);
            }
        };
        assertThrows(CancellationException.class, root::run);
        assertEquals(Task.State.NEW, child.getState());
        assertEquals(42, child.run());
    }

    /// Cancellation retains the interruption, including any cleanup failures attached to it.
    @Test
    void interruptedTaskPreservesCause() {
        InterruptedException interrupted = new InterruptedException();
        IOException cleanupFailure = new IOException("Cleanup failed");
        Task<?> task = Task.runAsync(() -> {
            try (AutoCloseable resource = () -> { throw cleanupFailure; }) {
                throw interrupted;
            }
        });

        CancellationException cancellation = assertThrows(CancellationException.class, task::run);
        assertSame(interrupted, cancellation.getCause());
        assertArrayEquals(new Throwable @Unmodifiable []{cleanupFailure}, interrupted.getSuppressed());
    }

    /// A cancelled task must not leave its worker interrupted for the next local submission.
    @Test
    void forkJoinWorkerDoesNotPassInterruptionToNextTask() throws Exception {
        ForkJoinPool pool = new ForkJoinPool(1);
        try {
            CompletableFuture<Boolean> nextInterrupted = new CompletableFuture<>();
            Task<?> task = Task.runAsync(pool, () -> {
                pool.execute(() -> nextInterrupted.complete(Thread.currentThread().isInterrupted()));
                Thread.currentThread().interrupt();
            });
            assertThrows(CancellationException.class, task::run);
            assertFalse(nextInterrupted.get(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    /// Child and listener interrupts do not leak to the parent across normal, failed, cancelled, or decorated runs.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void isolatesChildInterruptStatus(boolean batch) throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        Executor rejecting = command -> {
            throw new RejectedExecutionException("rejected");
        };
        try {
            IOException ioFailure = new IOException("Child failed");
            CancellationException cancelFailure = new CancellationException("Child cancelled");
            Task<?> reinterrupted = Task.runAsync(() -> {
                Thread.currentThread().interrupt();
                throw new InterruptedException();
            });
            @Unmodifiable List<Task<?>> children = List.of(
                    reinterrupted,
                    Task.runAsync(() -> Thread.currentThread().interrupt()),
                    Task.runAsync(() -> {
                        Thread.currentThread().interrupt();
                        throw ioFailure;
                    }),
                    Task.runAsync(() -> {
                        Thread.currentThread().interrupt();
                        throw cancelFailure;
                    })
            );
            Task<@Nullable Void> failingPrepare = new Task<>() {
                /// Fails during preparation.
                @Override
                public @Nullable TaskStage getStage() {
                    throw new IllegalStateException("prepare failed");
                }

                /// {@inheritDoc}
                @Override
                public @Nullable Void execute(TaskExecutionContext context) {
                    return null;
                }
            };
            Task<Integer> rejectedChild = Task.supplyAsync(rejecting, () -> 0);
            Task<Integer> listenerTarget = Task.completed(40);
            Task<Integer> root = task(worker, context -> {
                for (Task<?> child : children) {
                    boolean succeeded = batch ? context.tryRunAll(List.of(child)) : context.tryRun(child);
                    assertFalse(succeeded);
                    assertFalse(Thread.currentThread().isInterrupted());
                    assertFalse(context.isCancelled());
                }
                assertThrows(IllegalStateException.class, () -> context.run(failingPrepare));
                assertFalse(Thread.currentThread().isInterrupted());
                assertThrows(RejectedExecutionException.class, () -> context.run(rejectedChild));
                assertFalse(Thread.currentThread().isInterrupted());
                int decorated = context.run(listenerTarget.withCounter());
                assertFalse(Thread.currentThread().isInterrupted());
                return decorated + context.run(Task.completed(2));
            });
            root.addTaskListener(new TaskListener() {
                /// Interrupts the worker during non-root completion notifications.
                @Override
                public void onTaskFinished(Task<?> finishedTask, TaskStage.@Nullable Scope scope, @Nullable Throwable failure) {
                    if (finishedTask == failingPrepare || finishedTask == rejectedChild || finishedTask == listenerTarget)
                        Thread.currentThread().interrupt();
                }
            });
            assertEquals(42, root.run());
            assertInstanceOf(InterruptedException.class, reinterrupted.exceptionNow().getCause());
            assertTrue(children.get(1).isCancelled());
            assertSame(ioFailure, children.get(2).exceptionNow());
            assertSame(cancelFailure, children.get(3).exceptionNow());
        } finally {
            worker.shutdownNow();
        }
    }

    /// A bounded batch continues admitting remaining children after one child leaves the worker interrupted.
    @Test
    void admitsRemainingBoundedBatchAfterChildInterrupt() {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            IOException failure = new IOException("First child failed");
            Task<Integer> first = Task.supplyAsync(() -> {
                Thread.currentThread().interrupt();
                throw failure;
            });
            Task<Integer> second = Task.completed(2);
            Task<Integer> third = Task.completed(3);
            Task<List<Integer>> root = task(worker, context -> context.runAll(List.of(first, second, third), 1));
            assertSame(failure, assertThrows(IOException.class, root::run));
            assertSame(failure, first.exceptionNow());
            assertEquals(2, second.resultNow());
            assertEquals(3, third.resultNow());
        } finally {
            worker.shutdownNow();
        }
    }

    /// Querying cancellation observes the worker's interrupt status and leaves it set.
    @Test
    void observesInterruptionWithoutClearingIt() throws Exception {
        task(context -> {
            Thread.currentThread().interrupt();
            try {
                assertTrue(context.isCancelled());
                assertThrows(CancellationException.class, context::checkCancellation);
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
            return null;
        }).run();
    }

    /// Child failures are reported as false while VM errors propagate. Cancellation of a child alone leaves its parent usable.
    @Test
    void reportsTryRunOutcome() throws Exception {
        task(context -> {
            assertTrue(context.tryRun(Task.completed(false)));
            assertTrue(context.tryRunAll(List.of()));
            assertTrue(context.tryRunAll(List.of(Task.completed(1))));
            for (Throwable failure : List.of(new IOException(), new AssertionError(), new CancellationException())) {
                Task<?> child = Task.failed(failure);
                assertFalse(context.tryRun(child));
                assertFalse(context.tryRunAll(List.of(child)));
                assertSame(failure, child.exceptionNow());
            }
            return null;
        }).run();

        OutOfMemoryError oom = new OutOfMemoryError("synthetic");
        assertSame(oom, assertThrows(OutOfMemoryError.class,
                () -> task(context -> context.tryRun(Task.failed(oom))).run()));
        assertSame(oom, assertThrows(OutOfMemoryError.class,
                () -> task(context -> context.tryRunAll(List.of(Task.failed(oom)))).run()));
    }

    /// A request to cancel the whole tree propagates through both failure-tolerant entry points.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void tryRunPropagatesCancellation(boolean batch) {
        Task<?> root = new Task<@Nullable Void>() {
            /// Requests cancellation from inside the child.
            @Override
            public @Nullable Void execute(TaskExecutionContext context) {
                Task<?> child = Task.runAsync(this::cancel);
                if (batch)
                    context.tryRunAll(List.of(child));
                else
                    context.tryRun(child);
                return fail("Cancellation must reach the parent");
            }
        };
        assertThrows(CancellationException.class, root::run);
    }

    /// A batch reports its failure only after its other children have finished.
    @Test
    void drainsConcurrentSiblingsOnFailure() {
        IOException failure = new IOException("Child failed");
        CountDownLatch failed = new CountDownLatch(1);
        Task<Integer> first = Task.failed(failure);
        Task<Integer> second = Task.supplyAsync(() -> {
            assertTrue(failed.await(10, TimeUnit.SECONDS));
            return 2;
        });
        Task<?> batch = Task.allOf(first, second);
        batch.addTaskListener(new TaskListener() {
            /// Allows the sibling to finish after the failure is published.
            @Override
            public void onTaskFinished(Task<?> task, TaskStage.@Nullable Scope scope, @Nullable Throwable cause) {
                if (task == first)
                    failed.countDown();
            }
        });
        assertSame(failure, assertThrows(IOException.class, batch::run));
        assertEquals(2, second.resultNow());
    }

    /// A waiting batch worker can run a later sibling while the first admitted child is blocked.
    @ParameterizedTest
    @ValueSource(ints = {2, 3})
    void helpsLaterBatchBranches(int limit) throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            CompletableFuture<Integer> result = new CompletableFuture<>();
            Task<Integer> first = Task.supplyAsync(Schedulers.io(), () -> result.get(10, TimeUnit.SECONDS));
            Task<Integer> second = Task.supplyAsync(worker, () -> {
                result.complete(1);
                return 2;
            });
            assertEquals(List.of(1, 2, 3), task(worker, context ->
                    context.runAll(List.of(first, second, Task.completed(3)), limit)).run());
        } finally {
            worker.shutdownNow();
        }
    }

    /// A dispatch failure reaches the decorated child and allows the remaining siblings to run.
    @Test
    void drainsSiblingsWhenExecutorSelectionFails() {
        IllegalStateException failure = new IllegalStateException("No executor available");
        Task<Integer> broken = new Task<>() {
            /// Rejects dispatch before the body starts.
            @Override
            protected Executor getExecutor() {
                throw failure;
            }

            /// {@inheritDoc}
            @Override
            public Integer execute(TaskExecutionContext context) {
                return fail("Unexpected execution");
            }
        };
        Task<Integer> branch = broken.withCounter();
        Task<Integer> sibling = Task.completed(2);
        assertSame(failure, assertThrows(IllegalStateException.class, Task.allOf(branch, sibling)::run));
        assertSame(failure, branch.exceptionNow());
        assertSame(failure, broken.exceptionNow());
        assertEquals(2, sibling.resultNow());
    }

    /// Fresh, completed, and empty batches keep their input positions and validate the concurrency limit.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void returnsResultsInInputOrder(boolean bounded) throws Exception {
        assertTrue(Task.allOf().run().isEmpty());
        assertTrue(Task.allOf(List.of(), 1).run().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> Task.allOf(List.of(), 0));

        CountDownLatch released = new CountDownLatch(1);
        Task<String> first = Task.supplyAsync(() -> {
            assertTrue(released.await(10, TimeUnit.SECONDS));
            return "first";
        });
        Task<String> second = Task.completed("second");
        Task<@Nullable String> previous = Task.completed(null);
        previous.run();

        @Unmodifiable List<Task<@Nullable String>> children = List.of(first, second, previous);
        Task<List<@Nullable String>> batch = bounded ? Task.allOf(children, 2) : Task.allOf(children);
        batch.addTaskListener(new TaskListener() {
            /// Releases the first child after the second result is available.
            @Override
            public void onTaskFinished(Task<?> task, TaskStage.@Nullable Scope scope, @Nullable Throwable failure) {
                if (task == second)
                    released.countDown();
            }
        });
        assertEquals(Arrays.asList("first", "second", null), batch.run());
    }

    /// Observes completion of an asynchronous root without submitting it again.
    private static CompletableFuture<Boolean> completionOf(Task<?> root) {
        CompletableFuture<Boolean> finished = new CompletableFuture<>();
        root.addTaskListener(new TaskListener() {
            /// {@inheritDoc}
            @Override
            public void onExecutionFinished(Task<?> task, boolean success) {
                finished.complete(success);
            }
        });
        return finished;
    }

    /// A bounded batch can start another child when one slot frees while the first child is still busy.
    @Test
    void refillsAvailableSlotsWithinConcurrencyLimit() throws Exception {
        int limit = 2;
        CountDownLatch entered = new CountDownLatch(limit);
        CountDownLatch nextEntered = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch releaseSecond = new CountDownLatch(1);
        AtomicInteger active = new AtomicInteger();
        List<Task<@Nullable Void>> children = new ArrayList<>();
        for (int i = 0; i <= limit; i++) {
            CountDownLatch started = i < limit ? entered : nextEntered;
            CountDownLatch release = i == 0 ? releaseFirst : releaseSecond;
            children.add(Task.runAsync(Schedulers.io(), () -> {
                int concurrent = active.incrementAndGet();
                try {
                    assertTrue(concurrent <= limit, "Too many active children");
                    started.countDown();
                    assertTrue(release.await(10, TimeUnit.SECONDS));
                } finally {
                    active.decrementAndGet();
                }
            }));
        }
        Task<?> batch = Task.allOf(children, limit);
        CompletableFuture<Boolean> finished = completionOf(batch);
        assertTrue(batch.start());
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            releaseSecond.countDown();
            assertTrue(nextEntered.await(10, TimeUnit.SECONDS));
        } finally {
            releaseFirst.countDown();
            releaseSecond.countDown();
        }
        assertTrue(finished.get(10, TimeUnit.SECONDS));
    }

    /// A rejected submission frees its slot. A later error takes precedence and the batch drains.
    @Test
    void drainsBoundedBatchAfterFailures() {
        RejectedExecutionException rejection = new RejectedExecutionException("Download unavailable");
        Task<Integer> rejected = Task.supplyAsync(command -> {
            throw rejection;
        }, () -> fail("Unexpected execution"));
        AssertionError error = new AssertionError("Fatal download failure");
        Task<Integer> last = Task.completed(3);
        Task<?> batch = Task.allOf(List.of(rejected, Task.<Integer>failed(error), last), 1);
        assertSame(error, assertThrows(AssertionError.class, batch::run));
        assertSame(rejection, rejected.exceptionNow());
        assertEquals(3, last.resultNow());
    }

    /// Cancellation drains the running children and leaves a child outside the limit available for reuse.
    @Test
    void stopsBatchAdmissionOnCancellation() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        Task<Integer> running = Task.supplyAsync(Schedulers.io(), () -> {
            entered.countDown();
            assertTrue(cancelled.await(10, TimeUnit.SECONDS));
            return 1;
        });
        Task<Integer> pending = Task.completed(3);
        Task<?> root = new Task<List<Integer>>() {
            /// Cancels the parent while both available slots are occupied.
            @Override
            public List<Integer> execute(TaskExecutionContext context) throws Exception {
                Task<Integer> trigger = Task.supplyAsync(Schedulers.io(), () -> {
                    assertTrue(entered.await(10, TimeUnit.SECONDS));
                    cancel();
                    cancelled.countDown();
                    return 2;
                });
                return context.runAll(List.of(running, trigger, pending), 2);
            }
        };
        assertThrows(CancellationException.class, root::run);
        assertTrue(running.isCancelled());
        assertEquals(Task.State.NEW, pending.getState());
        assertEquals(3, pending.run());
    }

    /// An interrupted batch drains its child, preserves the interrupt flag, and gives an error precedence.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void drainsInterruptedBatch(boolean fatal) {
        ExecutorService parent = Executors.newSingleThreadExecutor();
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                AssertionError error = new AssertionError("Admitted child failed");
                Task<Integer> pending = Task.completed(2);
                task(parent, context -> {
                    Thread parentThread = Thread.currentThread();
                    Task<Integer> child = task(Schedulers.io(), childContext -> {
                        childContext.call(parent, () -> null);
                        while (parentThread.getState() != Thread.State.WAITING)
                            Thread.sleep(1);
                        parentThread.interrupt();
                        return childContext.call(parent, () -> {
                            if (fatal)
                                throw error;
                            return 1;
                        });
                    });
                    try {
                        @Unmodifiable List<Task<Integer>> children = List.of(child, pending);
                        if (fatal) {
                            assertSame(error, assertThrows(AssertionError.class, () -> context.runAll(children, 1)));
                            assertSame(error, child.exceptionNow());
                        } else {
                            assertThrows(InterruptedException.class, () -> context.runAll(children, 1));
                            assertEquals(1, child.resultNow());
                        }
                        assertTrue(Thread.currentThread().isInterrupted());
                        assertEquals(Task.State.NEW, pending.getState());
                    } finally {
                        Thread.interrupted();
                    }
                    return null;
                }).run();
            });
        } finally {
            parent.shutdownNow();
        }
    }

    /// Nested synchronous child calls can span multiple worker stacks on the default scheduler.
    @Test
    void defaultSchedulerRunsDeeplyNestedChildren() throws Exception {
        int length = 1024;
        Task<Integer> chain = Task.completed(0);
        for (int i = 0; i < length; i++) {
            Task<Integer> child = chain;
            chain = task(context -> context.run(child) + 1);
        }
        Task<Integer> root = chain;
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertEquals(length, root.run()));
    }

    /// Waiting workers can help nested batches without exhausting their stacks.
    @Test
    void defaultSchedulerRunsDeeplyNestedBatches() throws Exception {
        Task<Integer> leaf = Task.completed(42);
        Task<?> root = leaf;
        for (int i = 0; i < 3000; i++)
            root = Task.allOf(root);

        CompletableFuture<Boolean> finished = completionOf(root);
        assertTrue(root.start());
        assertTrue(finished.get(20, TimeUnit.SECONDS));
        assertEquals(42, leaf.resultNow());
    }

    /// A deeply nested parent must still service a batch confined to its own worker.
    @Test
    void deepParentHelpsSingleThreadBatch() {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Task<Integer> chain = task(context -> context.runAll(List.of(Task.completed(42))).get(0));
            for (int i = 0; i < 40; i++) {
                Task<Integer> child = chain;
                chain = task(worker, context -> context.run(child));
            }
            Task<Integer> root = chain;
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertEquals(42, root.run()));
        } finally {
            worker.shutdownNow();
        }
    }

    /// Children confined to one worker can finish even when its executor has no queue.
    @Test
    void nestedChildrenOnQueueLessExecutor() throws Exception {
        ExecutorService worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new SynchronousQueue<>());
        try {
            Task<Integer> chain = Task.completed(0);
            for (int i = 0; i < 64; i++) {
                Task<Integer> child = chain;
                chain = task(worker, context -> context.run(child) + 1);
            }
            Task<Integer> root = chain;
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertEquals(64, root.run()));
        } finally {
            worker.shutdownNow();
        }
    }

    /// Continuations follow the executor of the leaf, mapping callback, child, or failed predecessor,
    /// while explicit executors override inheritance.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void continuationsFollowResultExecutors(boolean selectExecutor) throws Exception {
        ExecutorService leaves = Executors.newSingleThreadExecutor();
        ExecutorService callbacks = Executors.newSingleThreadExecutor();
        ExecutorService handlers = Executors.newSingleThreadExecutor();
        try {
            Thread leafWorker = leaves.submit(Thread::currentThread).get(10, TimeUnit.SECONDS);
            Thread callbackWorker = callbacks.submit(Thread::currentThread).get(10, TimeUnit.SECONDS);
            Thread handlerWorker = selectExecutor ? handlers.submit(Thread::currentThread).get(10, TimeUnit.SECONDS) : callbackWorker;
            Task<Thread> chain = Task.supplyAsync(leaves, Thread::currentThread)
                    .thenApply(sourceWorker -> {
                        assertSame(sourceWorker, Thread.currentThread());
                        return sourceWorker;
                    })
                    .thenApplyAsync(callbacks, sourceWorker -> {
                        assertSame(leafWorker, sourceWorker);
                        return Thread.currentThread();
                    }).withCounter()
                    .thenCompose(mappingWorker -> {
                        assertSame(callbackWorker, mappingWorker);
                        assertSame(mappingWorker, Thread.currentThread());
                        return Task.supplyAsync(leaves, Thread::currentThread);
                    })
                    .thenApplyAsync(null, childWorker -> {
                        assertSame(childWorker, Thread.currentThread());
                        return childWorker;
                    });
            assertSame(leafWorker, chain.run());

            IOException failure = new IOException("Mapping failed");
            Task<Thread> skipped = Task.supplyAsync(Thread::currentThread);
            Task<Integer> failed = Task.completed(1).thenApplyAsync(callbacks, value -> {
                assertSame(callbackWorker, Thread.currentThread());
                throw failure;
            });
            Task<Integer> recovered = failed.thenCompose(skipped)
                    .handleAsync(selectExecutor ? handlers : null, (value, cause) -> {
                        assertSame(failure, cause);
                        assertSame(handlerWorker, Thread.currentThread());
                        return 42;
                    })
                    .whenCompleteAsync(selectExecutor ? callbacks : null, (value, cause) ->
                            assertSame(selectExecutor ? callbackWorker : handlerWorker, Thread.currentThread()));
            assertEquals(42, recovered.run());
            assertEquals(Task.State.NEW, skipped.getState());

            Task<Thread> composed = Task.completed(1).thenCompose(skipped);
            assertSame(Thread.currentThread(), task(Runnable::run, context -> context.run(composed)).run());
            assertSame(skipped.resultNow(), composed.resultNow());
        } finally {
            handlers.shutdownNow();
            callbacks.shutdownNow();
            leaves.shutdownNow();
        }
    }

    /// Recovery runs on the current executor after the executor for a leaf or callback rejects its work.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void recoversFromRejectedDispatchOnCurrentExecutor(boolean rejectCallback) throws Exception {
        RejectedExecutionException rejection = new RejectedExecutionException("Unavailable");
        Executor unavailable = command -> { throw rejection; };
        Task<Integer> failed = rejectCallback
                ? Task.completed(1).thenApplyAsync(unavailable, value -> value)
                : Task.supplyAsync(unavailable, () -> 1);
        Task<Thread> recovered = failed.handle((value, cause) -> {
            assertSame(rejection, cause);
            return Thread.currentThread();
        });
        assertSame(Thread.currentThread(), task(Runnable::run, context -> context.run(recovered)).run());
    }

    /// Decorated downloads can fill their pool while an independent job uses a spare parent worker.
    @Test
    void decoratedBatchLeavesParentWorkerAvailable() throws Exception {
        ExecutorService parents = Executors.newFixedThreadPool(2);
        ExecutorService downloads = Executors.newFixedThreadPool(3);
        try {
            CountDownLatch entered = new CountDownLatch(3);
            List<Task<Integer>> children = new ArrayList<>();
            TaskStage stage = new TaskStage.Simple("download");
            for (int i = 0; i < 3; i++) {
                children.add(task(downloads, context -> {
                    entered.countDown();
                    assertTrue(entered.await(10, TimeUnit.SECONDS));
                    return parents.submit(() -> 1).get(10, TimeUnit.SECONDS);
                }).withCounter().withStage(stage).withStageHints(stage));
            }
            assertEquals(List.of(1, 1, 1), task(parents, context -> context.runAll(children)).run());
        } finally {
            parents.shutdownNow();
            downloads.shutdownNow();
        }
    }

    /// A rejected or cancelled download leaves no admitted task pending and contributes no completed items.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void closesDecoratorsBeforeBodyEntry(boolean cancel) throws Exception {
        RejectedExecutionException rejection = new RejectedExecutionException("Download unavailable");
        CompletableFuture<Runnable> submitted = new CompletableFuture<>();
        Task<Integer> source = Task.supplyAsync(command -> {
            if (!cancel)
                throw rejection;
            submitted.complete(command);
        }, () -> fail("Download should not start"));
        Task<Integer> counted = source.withCounter();
        Task<Integer> root = counted.withStage(new TaskStage.Simple("download"));
        AtomicInteger completedItems = new AtomicInteger();
        root.addTaskListener(new TaskListener() {
            /// Records items reported before the stage closes.
            @Override
            public void onStageProgress(TaskStage.Scope scope, int completedDelta, int totalDelta) {
                completedItems.addAndGet(completedDelta);
            }
        });
        FutureTask<RuntimeException> outcome = new FutureTask<>(() -> assertThrows(RuntimeException.class, root::run));
        Schedulers.io().execute(outcome);
        if (cancel) {
            Runnable command = submitted.get(10, TimeUnit.SECONDS);
            root.cancel();
            command.run();
        }
        RuntimeException failure = outcome.get(10, TimeUnit.SECONDS);
        if (cancel)
            assertInstanceOf(CancellationException.class, failure);
        else
            assertSame(rejection, failure);
        assertSame(failure, root.exceptionNow());
        for (Task<?> child : List.of(counted, source)) {
            if (child.getState() != Task.State.NEW)
                assertSame(failure, child.exceptionNow());
        }
        assertEquals(0, completedItems.get());
    }

    /// A null result is available after success and distinguishable from a task that has yet to run.
    @Test
    void resultNowReturnsNullOnlyAfterSuccess() throws Exception {
        Task<@Nullable String> root = Task.completed(null);
        assertThrows(IllegalStateException.class, root::resultNow);
        assertThrows(IllegalStateException.class, root::exceptionNow);
        assertNull(root.resultNowOrNull());
        assertNull(root.exceptionNowOrNull());
        assertNull(root.run());
        assertNull(root.resultNow());
        assertNull(root.resultNowOrNull());
        assertThrows(IllegalStateException.class, root::exceptionNow);
        assertNull(root.exceptionNowOrNull());
    }

    /// Observers see a throwable returned by a successful task as its value, even when an observer throws.
    @Test
    void observersSeeTerminalStateOnce() {
        CancellationException value = new CancellationException();
        Task<CancellationException> root = Task.completed(value);
        AtomicInteger completions = new AtomicInteger();
        root.addTaskListener(new TaskListener() {
            /// Observes the published state and result, then exercises listener failure isolation.
            @Override
            public void onTaskFinished(Task<?> task, TaskStage.@Nullable Scope scope, @Nullable Throwable failure) {
                assertSame(root, task);
                assertNull(failure);
                assertEquals(Task.State.SUCCEEDED, task.getState());
                assertSame(value, task.resultNow());
                assertSame(value, task.resultNowOrNull());
                completions.incrementAndGet();
                throw new IllegalStateException("Observer failed");
            }
        });
        assertTrue(root.test());
        assertEquals(1, completions.get());
        assertFalse(root.isCancelled());
        assertThrows(IllegalStateException.class, root::exceptionNow);
        assertNull(root.exceptionNowOrNull());
    }

    /// All root entry points observe the published outcome after the task has finished.
    @Test
    void reusesPublishedRootOutcomes() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        Task<Integer> root = Task.supplyAsync(calls::incrementAndGet);
        assertEquals(1, root.run());
        assertFalse(root.start());
        assertTrue(root.test());
        assertEquals(1, root.run());
        assertEquals(1, calls.get());

        for (Throwable failure : List.of(new IOException(), new AssertionError(), new CancellationException())) {
            Task<?> failed = Task.failed(failure);
            assertSame(failure, assertThrows(failure.getClass(), failed::run));
            assertFalse(failed.start());
            assertFalse(failed.test());
            assertSame(failure, assertThrows(failure.getClass(), failed::run));
            assertSame(failure, failed.exceptionNowOrNull());
        }
    }

    /// Competing submissions fail during start notification and while running without disturbing the first submission.
    @Test
    void rejectsConcurrentSubmission() throws Exception {
        AtomicInteger bodies = new AtomicInteger();
        CountDownLatch inStart = new CountDownLatch(1);
        CompletableFuture<@Nullable Void> releaseStart = new CompletableFuture<>();
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Task<Integer> root = Task.supplyAsync(() -> {
            running.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return bodies.incrementAndGet() * 42;
        });
        root.addTaskListener(new TaskListener() {
            /// Holds the first caller before the root body can run.
            @Override
            public void onExecutionStarted(Task<?> task) {
                inStart.countDown();
                releaseStart.orTimeout(10, TimeUnit.SECONDS).join();
            }
        });
        CompletableFuture<Boolean> finished = completionOf(root);
        CompletableFuture<Boolean> first = CompletableFuture.supplyAsync(root::start);
        try {
            assertTrue(inStart.await(10, TimeUnit.SECONDS));
            assertEquals(Task.State.READY, root.getState());
            assertFalse(root.start());
            assertThrows(IllegalStateException.class, root::run);
            assertThrows(IllegalStateException.class, root::test);
            releaseStart.complete(null);

            assertTrue(running.await(10, TimeUnit.SECONDS));
            assertThrows(IllegalStateException.class, root::run);
            assertThrows(IllegalStateException.class, root::test);
            assertFalse(root.start());
        } finally {
            releaseStart.complete(null);
            release.countDown();
        }
        assertTrue(first.get(10, TimeUnit.SECONDS));
        assertTrue(finished.get(10, TimeUnit.SECONDS));
        assertEquals(42, root.resultNow());
        assertEquals(42, root.run());
        assertEquals(1, bodies.get());
    }

    /// Root configuration reserves the task for direct submission, including after a rejected child submission.
    @Test
    void reservesConfiguredRoots() throws Exception {
        Task<Integer> observed = Task.completed(1);
        AtomicInteger completions = new AtomicInteger();
        observed.addTaskListener(new TaskListener() {
            /// Counts completion notifications emitted for the reserved root.
            @Override
            public void onTaskFinished(Task<?> task, TaskStage.@Nullable Scope scope, @Nullable Throwable failure) {
                completions.incrementAndGet();
            }
        });
        Task<Integer> cancelled = Task.completed(2);
        cancelled.cancel();
        task(context -> {
            assertThrows(IllegalStateException.class, () -> context.run(observed));
            assertThrows(IllegalStateException.class, () -> context.runAll(List.of(cancelled)));
            return null;
        }).run();

        assertEquals(1, observed.run());
        assertEquals(1, completions.get());
        assertTrue(cancelled.isCancellationRequested());
        assertFalse(cancelled.isCancelled());
        assertThrows(CancellationException.class, cancelled::run);
        assertTrue(cancelled.isCancelled());
    }

    /// Reading an unsubmitted task leaves it available as a child, which cannot control the enclosing tree.
    @Test
    void rejectsRootControlsOnChildren() throws Exception {
        TaskListener listener = new TaskListener() {};
        Task<Integer> child = new Task<>() {
            /// Attempts root-only operations while the task is running as a child.
            @Override
            public Integer execute(TaskExecutionContext context) {
                assertThrows(IllegalStateException.class, this::run);
                assertThrows(IllegalStateException.class, this::test);
                assertThrows(IllegalStateException.class, this::cancel);
                assertThrows(IllegalStateException.class, this::isCancellationRequested);
                assertFalse(isCancelled());
                assertThrows(IllegalStateException.class, () -> addTaskListener(listener));
                assertThrows(IllegalStateException.class, () -> removeTaskListener(listener));
                assertFalse(context.isCancelled());
                return 42;
            }
        };
        assertFalse(child.isCancelled());
        assertFalse(child.isCancellationRequested());
        child.removeTaskListener(listener);
        assertEquals(42, Task.composeAsync(() -> child).run());
        assertFalse(child.start());
        assertTrue(child.test());
        assertEquals(42, child.run());
        assertThrows(IllegalStateException.class, child::cancel);
        assertThrows(IllegalStateException.class, () -> child.addTaskListener(listener));
    }

    /// Interrupting a synchronous test's waiting thread preserves its interrupt status and the root's outcome.
    @Test
    void interruptedTestWaitReportsRootOutcome() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Task<Integer> root = Task.supplyAsync(Schedulers.io(), () -> {
            started.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return 42;
        });
        List<Boolean> finished = new CopyOnWriteArrayList<>();
        root.addTaskListener(new TaskListener() {
            /// Records the outcome published to observers of the same root.
            @Override
            public void onExecutionFinished(Task<?> rootTask, boolean success) {
                finished.add(success);
            }
        });
        FutureTask<Boolean> outcome = new FutureTask<>(() -> {
            boolean success = root.test();
            assertTrue(Thread.currentThread().isInterrupted());
            return success;
        });
        Thread caller = new Thread(outcome);
        caller.start();
        try {
            assertTrue(started.await(10, TimeUnit.SECONDS));
            caller.interrupt();
        } finally {
            release.countDown();
        }
        assertTrue(outcome.get(10, TimeUnit.SECONDS));
        assertEquals(List.of(true), finished);
        assertEquals(42, root.resultNow());
        assertNull(root.exceptionNowOrNull());
    }

    /// A repeated child fails the batch once its siblings finish and retains its own successful result.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsRepeatedChildWithoutFailingItsFirstExecution(boolean bounded) throws Exception {
        AtomicInteger calls = new AtomicInteger();
        Task<Integer> shared = Task.supplyAsync(calls::incrementAndGet);
        Task<Integer> last = Task.completed(22);
        task(context -> {
            @Unmodifiable List<Task<Integer>> children = List.of(shared, shared, last);
            assertThrows(IllegalStateException.class, () -> {
                if (bounded)
                    context.runAll(children, 1);
                else
                    context.runAll(children);
            });
            assertEquals(22, last.resultNow());
            return null;
        }).run();
        assertEquals(1, calls.get());
        assertEquals(1, shared.resultNow());
    }

    /// A competing decorator fails without changing the outcome of the already running source.
    @Test
    void rejectsCompetingDecoratorWithoutChangingSource() throws Exception {
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Task<Integer> source = Task.supplyAsync(Schedulers.io(), () -> {
            running.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return 42;
        });
        Task<Integer> winner = source.withCounter();
        CompletableFuture<Boolean> finished = completionOf(winner);
        assertTrue(winner.start());
        try {
            assertTrue(running.await(10, TimeUnit.SECONDS));
            Task<Integer> contender = source.withStage(new TaskStage.Simple("download"));
            assertThrows(IllegalStateException.class, contender::run);
        } finally {
            release.countDown();
        }
        assertTrue(finished.get(10, TimeUnit.SECONDS));
        assertEquals(42, winner.resultNow());
    }

    /// A notification uses the registration order captured before a callback changes the listeners.
    @Test
    void snapshotsListenersForEachNotification() throws Exception {
        List<TaskListener> started = new ArrayList<>();
        List<TaskListener> finished = new ArrayList<>();

        /// Records which registrations receive each lifecycle event.
        @NotNullByDefault
        class RecordingListener extends TaskListener {
            /// {@inheritDoc}
            @Override
            public void onExecutionStarted(Task<?> rootTask) {
                started.add(this);
            }

            /// {@inheritDoc}
            @Override
            public void onExecutionFinished(Task<?> rootTask, boolean success) {
                finished.add(this);
            }
        }

        TaskListener repeated = new RecordingListener();
        TaskListener added = new RecordingListener();
        TaskListener middle = new RecordingListener() {
            /// Removes the first registration of the repeated listener and appends a new listener.
            @Override
            public void onExecutionStarted(Task<?> rootTask) {
                super.onExecutionStarted(rootTask);
                rootTask.removeTaskListener(repeated);
                rootTask.addTaskListener(added);
            }
        };
        Task<Integer> root = Task.completed(1);
        root.addTaskListener(repeated);
        root.addTaskListener(middle);
        root.addTaskListener(repeated);

        root.run();
        assertEquals(List.of(repeated, middle, repeated), started);
        assertEquals(List.of(middle, repeated, added), finished);
    }

    /// An inline decorated root retains its thread's interrupt status when its source fails after interruption.
    @Test
    void preservesInterruptStatusWhenDecoratedRootFailsInline() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Task<@Nullable Void> decorated = Task.runAsync(worker, () -> {
                Thread.currentThread().interrupt();
                throw new InterruptedException("Interrupted source");
            }).withStage(new TaskStage.Simple("decorated"));
            boolean retained = Task.supplyAsync(worker, () -> {
                assertFalse(decorated.test());
                assertTrue(decorated.isCancelled());
                return Thread.interrupted();
            }).run();
            assertTrue(retained);
        } finally {
            worker.shutdownNow();
        }
    }

    /// Deep pure decorator chains execute and cancel iteratively without overflowing the stack.
    @Test
    void deepDecoratorChainCompletesWithoutStackOverflow() throws Exception {
        Task<Integer> chain = Task.completed(42);
        for (int i = 0; i < 6000; i++) {
            chain = chain.withCounter();
        }
        assertEquals(42, chain.run());

        Task<Integer> cancelled = Task.completed(1);
        for (int i = 0; i < 6000; i++) {
            cancelled = cancelled.withCounter();
        }
        cancelled.cancel();
        assertThrows(CancellationException.class, cancelled::run);
        assertEquals(Task.State.CANCELLED, cancelled.getState());
    }

    /// Helped work is removed from a bounded ThreadPoolExecutor queue so subsequent submissions succeed.
    @Test
    void helpedWorkVacatesBoundedThreadPoolQueue() {
        ThreadPoolExecutor bounded = new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1));
        try {
            Task<@Unmodifiable List<Integer>> root = task(bounded, context -> {
                List<Integer> batch = context.runAll(List.of(
                        Task.supplyAsync(bounded, () -> 1),
                        Task.supplyAsync(bounded, () -> 2)), 1);
                int a = context.call(bounded, () -> 3);
                int b = context.call(bounded, () -> 4);
                return List.of(batch.get(0), batch.get(1), a, b);
            });
            assertTimeoutPreemptively(Duration.ofSeconds(10),
                    () -> assertEquals(List.of(1, 2, 3, 4), root.run()));
        } finally {
            bounded.shutdownNow();
        }
    }

    /// Creates a task exposing its context to a test body.
    private static <T extends @Nullable Object> Task<T> task(Body<T> body) {
        return task(null, body);
    }

    /// Creates a task with an optional executor preference for its body.
    private static <T extends @Nullable Object> Task<T> task(@Nullable Executor executor, Body<T> body) {
        return new Task<>() {
            /// Returns the test task's executor preference.
            @Override
            @Nullable
            protected Executor getExecutor() {
                return executor;
            }

            /// Invokes the test body on the selected worker.
            @Override
            public T execute(TaskExecutionContext context) throws Exception {
                return body.execute(context);
            }
        };
    }

    /// A checked operation performed in a task's context.
    @FunctionalInterface
    @NotNullByDefault
    private interface Body<T extends @Nullable Object> {
        /// Returns the test task's result.
        T execute(TaskExecutionContext context) throws Exception;
    }
}
