// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/// Exercises cooperative waits for tasks whose execution already has an owner.
@NotNullByDefault
final class TaskSharedWaitTest {
    /// The first caller and later observers get the same published result if a display name fails to render.
    @Test
    void traceLoggingPreservesSharedOutcome() throws Exception {
        Task<Integer> task = Task.completed(42).setSignificance(Task.Significance.MODERATE);
        task.setName(() -> {
            throw new IllegalStateException("Cannot render task name");
        });
        assertEquals(42, task.run());
        assertEquals(42, task.run());
    }

    /// Waiting for another root completes even when it needs the same single-thread executor.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void waitsForSharedRootOnSingleWorker(boolean descendant) {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Task<Integer> onWorker = Task.supplyAsync(worker, () -> 42);
            Task<Integer> shared = descendant ? Task.composeAsync(() -> onWorker) : onWorker;
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> Task.runAsync(worker, () -> {
                shared.start();
                if (descendant) {
                    assertTrue(shared.test());
                    assertEquals(42, shared.resultNow());
                } else {
                    assertEquals(42, shared.run());
                }
            }).run());
        } finally {
            worker.shutdownNow();
        }
    }

    /// Helping an independently started root that interrupts itself does not leak interruption to the waiter.
    @Test
    void isolatesInterruptStatusFromHelpedSharedRoot() {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Task<?> other = Task.runAsync(worker, () -> Thread.currentThread().interrupt());
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> Task.runAsync(worker, () -> {
                other.start();
                assertFalse(other.test());
                assertFalse(Thread.currentThread().isInterrupted());
            }).run());
            assertTrue(other.isCancelled());
        } finally {
            worker.shutdownNow();
        }
    }

    /// An outer waiter can service a callback from an independently started, transitively awaited root.
    @Test
    void helpsPreviouslyStartedRootThroughAnotherWorker() {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Task<Thread> nested = Task.supplyAsync(worker, Thread::currentThread);
            Task<Thread> bridge = Task.supplyAsync(Schedulers.io(), nested::run);
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> Task.runAsync(worker, () -> {
                nested.start();
                bridge.start();
                assertSame(Thread.currentThread(), Task.supplyAsync(Schedulers.io(), bridge::run).run());
            }).run());
        } finally {
            worker.shutdownNow();
        }
    }

    /// A nested root rejects a wait on the caller underneath a shared task helped on its worker.
    @Test
    void rejectsWaitOnCallerOfHelpedTask() {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        ExecutorService other = Executors.newSingleThreadExecutor();
        try {
            Task<Boolean> outer = new Task<>() {
                /// Keeps this worker occupied until the shared submission can be helped.
                @Override
                protected Executor getExecutor() {
                    return worker;
                }

                /// Observes a task that synchronously enters a third execution.
                @Override
                public Boolean execute(TaskExecutionContext context) throws Exception {
                    Task<Boolean> shared = Task.supplyAsync(worker, () -> Task.supplyAsync(other, () -> {
                        assertThrows(IllegalStateException.class, this::run);
                        return true;
                    }).run());
                    shared.start();
                    return shared.run();
                }
            };
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertTrue(outer.run()));
        } finally {
            worker.shutdownNow();
            other.shutdownNow();
        }
    }

    /// A shared wait ends when the child finishes, even if the caller was interrupted or the parent is still active.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void waitsForInlineChildIndependentlyOfParent(boolean interrupted) {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            CountDownLatch childRunning = new CountDownLatch(1);
            CountDownLatch observing = new CountDownLatch(1);
            CountDownLatch observed = new CountDownLatch(1);
            Task<Integer> child = Task.composeAsync(() -> {
                childRunning.countDown();
                assertTrue(observing.await(10, TimeUnit.SECONDS));
                return Task.supplyAsync(worker, () -> 42);
            });
            Task<Integer> parent = child.thenApply(value -> {
                assertTrue(observed.await(10, TimeUnit.SECONDS));
                return value;
            });
            Task<Integer> observer = Task.supplyAsync(worker, () -> {
                assertTrue(childRunning.await(10, TimeUnit.SECONDS));
                observing.countDown();
                try {
                    if (interrupted) {
                        Thread.currentThread().interrupt();
                        assertThrows(InterruptedException.class, child::run);
                        assertTrue(Thread.interrupted());
                        return child.resultNow();
                    }
                    return child.run();
                } finally {
                    observed.countDown();
                }
            });
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                parent.start();
                assertEquals(42, observer.run());
                assertEquals(42, parent.run());
            });
        } finally {
            worker.shutdownNow();
        }
    }

    /// An observer waiting for a child's submission leaves queued siblings on its executor alone.
    @Test
    void observesPreparingChildWithoutRunningSibling() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        CountDownLatch preparing = new CountDownLatch(1);
        CountDownLatch observing = new CountDownLatch(1);
        CompletableFuture<@Nullable Executor> executor = new CompletableFuture<>();
        AtomicBoolean observed = new AtomicBoolean();
        try {
            Thread observerThread = worker.submit(Thread::currentThread).get(10, TimeUnit.SECONDS);
            Task<Integer> target = new Task<>() {
                /// Holds the child in READY after the sibling has been queued.
                @Override
                protected @Nullable Executor getExecutor() {
                    preparing.countDown();
                    return executor.orTimeout(10, TimeUnit.SECONDS).join();
                }

                /// {@inheritDoc}
                @Override
                public Integer execute(TaskExecutionContext context) {
                    return 42;
                }
            };
            Task<Boolean> sibling = Task.supplyAsync(worker, observed::get);
            Task<?> parent = Task.allOf(List.of(sibling, target));
            Task<Integer> observer = Task.supplyAsync(worker, () -> {
                parent.start();
                assertTrue(preparing.await(10, TimeUnit.SECONDS));
                observing.countDown();
                int result = target.run();
                observed.set(true);
                return result;
            });
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                observer.start();
                assertTrue(observing.await(10, TimeUnit.SECONDS));
                // The sole worker is now in target.run() or on its way there. Let it park
                // before allowing the target to finish selecting its executor.
                while (observerThread.getState() != Thread.State.WAITING)
                    Thread.sleep(1);
                executor.complete(null);
                assertEquals(42, observer.run());
                parent.run();
                assertTrue(sibling.resultNow());
            });
        } finally {
            executor.complete(null);
            worker.shutdownNow();
        }
    }

    /// Both inline and dispatched children reject waits on themselves and on the parent awaiting them.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsWaitsOnExecutingAncestors(boolean dispatchChild) {
        Task<Integer> root = new Task<>() {
            /// Checks reentry from the root and from its child.
            @Override
            public Integer execute(TaskExecutionContext context) throws Exception {
                Task<Integer> parent = this;
                assertThrows(IllegalStateException.class, parent::run);
                assertThrows(IllegalStateException.class, () -> context.call(Schedulers.io(), parent::run));
                return context.run(new Task<Integer>() {
                    /// Inherits the root worker or dispatches the child to a different executor.
                    @Override
                    protected @Nullable Executor getExecutor() {
                        return dispatchChild ? Schedulers.io() : null;
                    }

                    /// Neither task can finish until this body returns.
                    @Override
                    public Integer execute(TaskExecutionContext childContext) {
                        assertThrows(IllegalStateException.class, this::run);
                        assertThrows(IllegalStateException.class, parent::test);
                        return 42;
                    }
                });
            }
        };
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertEquals(42, root.run()));
    }

    /// A nested root on another worker can wait on its starter only when started asynchronously.
    @Test
    void distinguishesSynchronousNestedRootFromAsyncObserver() {
        ExecutorService nestedWorker = Executors.newSingleThreadExecutor();
        try {
            Task<Task<Integer>> parent = new Task<>() {
                /// Runs on the calling thread, separately from the nested roots.
                @Override
                protected Executor getExecutor() {
                    return Runnable::run;
                }

                /// Launches one nested root synchronously and another independently.
                @Override
                public Task<Integer> execute(TaskExecutionContext context) throws Exception {
                    Task.runAsync(nestedWorker, () -> assertThrows(IllegalStateException.class, this::run)).run();

                    CountDownLatch observing = new CountDownLatch(1);
                    Task<Integer> observer = Task.supplyAsync(nestedWorker, () -> {
                        observing.countDown();
                        this.run();
                        return 42;
                    });
                    observer.start();
                    assertTrue(observing.await(10, TimeUnit.SECONDS));
                    // The parent can finish only after the observer services this callback.
                    context.call(nestedWorker, () -> true);
                    return observer;
                }
            };
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertEquals(42, parent.run().run()));
        } finally {
            nestedWorker.shutdownNow();
        }
    }

    /// A nested root cannot wait for a source that needs the enclosing decorator's listener to return.
    @Test
    void rejectsWaitOnInlineSourceFromNestedRoot() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Task<Integer> source = Task.completed(42);
            Task<Integer> decorated = source.withCounter().withStage(new TaskStage.Simple("download"));
            AtomicBoolean rejected = new AtomicBoolean();
            decorated.addTaskListener(new TaskListener() {
                /// Tries to observe the reserved source on another worker before the decorator starts it.
                @Override
                public void onTaskStarted(Task<?> task, TaskStage.@Nullable Scope scope) {
                    if (task == decorated) {
                        Task<Integer> nested = Task.supplyAsync(boundedDispatch(worker), source::run);
                        assertThrows(IllegalStateException.class, nested::run);
                        rejected.set(true);
                    }
                }
            });
            assertEquals(42, decorated.run());
            assertTrue(rejected.get());
        } finally {
            worker.shutdownNow();
        }
    }

    /// A nested root's synchronous caller waits until its completion listener returns.
    @Test
    void rejectsWaitingOnCallerFromNestedCompletion() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        Executor dispatch = boundedDispatch(worker);
        AtomicBoolean listenerReturned = new AtomicBoolean();
        try {
            Task<Integer> root = new Task<>() {
                /// Runs the nested root synchronously on the other worker.
                @Override
                public Integer execute(TaskExecutionContext context) throws Exception {
                    Task<Integer> caller = this;
                    Task<Integer> nested = Task.supplyAsync(dispatch, () -> 42);
                    nested.addTaskListener(new TaskListener() {
                        /// Checks reentry after the nested result has been published.
                        @Override
                        public void onTaskFinished(Task<?> task, TaskStage.@Nullable Scope scope, @Nullable Throwable failure) {
                            if (failure == null) {
                                assertThrows(IllegalStateException.class, caller::run);
                                listenerReturned.set(true);
                            }
                        }
                    });
                    return nested.run();
                }
            };
            assertEquals(42, root.run());
            assertTrue(listenerReturned.get());
        } finally {
            worker.shutdownNow();
        }
    }

    /// The start listener cannot wait for the root it is about to run.
    @Test
    void rejectsSelfWaitFromStartListener() {
        Task<Integer> root = Task.completed(42);
        AtomicBoolean listenerReturned = new AtomicBoolean();
        root.addTaskListener(new TaskListener() {
            /// A waiting reentry would prevent the original caller from submitting the body.
            @Override
            public void onExecutionStarted(Task<?> task) {
                assertThrows(IllegalStateException.class, task::run);
                listenerReturned.set(true);
            }
        });
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertEquals(42, root.run()));
        assertTrue(listenerReturned.get());
    }

    /// A shared waiter on a single-threaded executor helps nested work submitted by the root's start listener.
    @Test
    void sharedWaiterHelpsNestedWorkFromStartListener() throws Exception {
        ExecutorService single = Executors.newSingleThreadExecutor();
        CountDownLatch listenerEntered = new CountDownLatch(1);
        CountDownLatch waiterStarted = new CountDownLatch(1);
        AtomicInteger nestedResult = new AtomicInteger();
        try {
            Task<Integer> root = Task.completed(7);
            root.addTaskListener(new TaskListener() {
                /// Waits until the single-threaded waiter begins observing the root, then runs work on its executor.
                @Override
                public void onExecutionStarted(Task<?> task) {
                    listenerEntered.countDown();
                    try {
                        assertTrue(waiterStarted.await(10, TimeUnit.SECONDS));
                        nestedResult.set(Task.supplyAsync(single, () -> 42).run());
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                }
            });
            Task<Integer> waiter = Task.supplyAsync(single, () -> {
                waiterStarted.countDown();
                return root.run();
            });
            Thread starter = new Thread(root::start);
            starter.start();
            assertTrue(listenerEntered.await(10, TimeUnit.SECONDS));
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                assertEquals(7, waiter.run());
                starter.join();
            });
            assertEquals(42, nestedResult.get());
        } finally {
            single.shutdownNow();
        }
    }

    /// A nested start() keeps the calling task's helping chain active during onExecutionStarted.
    @Test
    void nestedStartListenerSharesCallersHelpingChain() throws Exception {
        ExecutorService executorA = Executors.newSingleThreadExecutor();
        ExecutorService executorB = Executors.newSingleThreadExecutor();
        AtomicInteger nestedResult = new AtomicInteger();
        try {
            Task<Integer> root = Task.completed(7);
            root.addTaskListener(new TaskListener() {
                /// Synchronously submits work onto executorA while executorA waits for executorB.
                @Override
                public void onExecutionStarted(Task<?> task) {
                    try {
                        nestedResult.set(Task.supplyAsync(executorA, () -> 42).run());
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                }
            });
            Task<Integer> outer = new Task<>() {
                /// Runs on executorA and waits for a child on executorB that starts an independent root.
                @Override
                protected Executor getExecutor() {
                    return executorA;
                }

                /// {@inheritDoc}
                @Override
                public Integer execute(TaskExecutionContext context) throws Exception {
                    return context.run(Task.supplyAsync(executorB, () -> {
                        assertTrue(root.start());
                        return 1;
                    }));
                }
            };
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertEquals(1, outer.run()));
            assertEquals(42, nestedResult.get());
            assertEquals(7, root.run());
        } finally {
            executorA.shutdownNow();
            executorB.shutdownNow();
        }
    }

    /// A shared waiter on a single-threaded executor helps nested work submitted by stage listeners during prepare().
    @Test
    void sharedWaiterHelpsNestedWorkFromStageListeners() throws Exception {
        ExecutorService single = Executors.newSingleThreadExecutor();
        CountDownLatch declaredEntered = new CountDownLatch(1);
        CountDownLatch waiterStarted = new CountDownLatch(1);
        AtomicInteger declaredResult = new AtomicInteger();
        AtomicInteger stageResult = new AtomicInteger();
        try {
            TaskStage stage = new TaskStage.Simple("prepare.stage");
            Task<Integer> root = Task.completed(9).withStage(stage).withStageHints(stage);
            root.addTaskListener(new TaskListener() {
                /// Waits for the shared waiter on single, then runs nested work from onStagesDeclared.
                @Override
                public void onStagesDeclared(List<TaskStage.Hint> hints) {
                    declaredEntered.countDown();
                    try {
                        assertTrue(waiterStarted.await(10, TimeUnit.SECONDS));
                        declaredResult.set(Task.supplyAsync(single, () -> 11).run());
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                }

                /// Runs nested work on single from onStageStarted during prepare().
                @Override
                public void onStageStarted(TaskStage.Scope scope) {
                    try {
                        stageResult.set(Task.supplyAsync(single, () -> 22).run());
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                }
            });
            Task<Integer> waiter = Task.supplyAsync(single, () -> {
                waiterStarted.countDown();
                return root.run();
            });
            CompletableFuture<Integer> starter = CompletableFuture.supplyAsync(() -> {
                try {
                    return root.run();
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            });
            assertTrue(declaredEntered.await(10, TimeUnit.SECONDS));
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                assertEquals(9, waiter.run());
                assertEquals(9, starter.get(10, TimeUnit.SECONDS));
            });
            assertEquals(11, declaredResult.get());
            assertEquals(22, stageResult.get());
        } finally {
            single.shutdownNow();
        }
    }

    /// Using an outer task's context inside a nested root retains the outer worker's helping chain.
    @Test
    void outerContextRetainsParentWorkAcrossNestedRoot() throws Exception {
        ExecutorService executorA = Executors.newSingleThreadExecutor();
        ExecutorService executorB = Executors.newSingleThreadExecutor();
        AtomicInteger callbacks = new AtomicInteger();
        try {
            Task<Integer> parent = new Task<>() {
                /// Runs on executorA and waits for an outer child on executorB.
                @Override
                protected Executor getExecutor() {
                    return executorA;
                }

                /// {@inheritDoc}
                @Override
                public Integer execute(TaskExecutionContext parentContext) throws Exception {
                    return parentContext.run(new Task<Integer>() {
                        /// Runs on executorB and invokes an independent root on the same worker.
                        @Override
                        protected Executor getExecutor() {
                            return executorB;
                        }

                        /// {@inheritDoc}
                        @Override
                        public Integer execute(TaskExecutionContext outerContext) throws Exception {
                            Runnable callViaOuter = () -> {
                                try {
                                    callbacks.addAndGet(outerContext.run(Task.supplyAsync(executorA, () -> 1)));
                                } catch (Exception e) {
                                    throw new AssertionError(e);
                                }
                            };
                            Task<Integer> root = new Task<>() {
                                /// Declares a stage to exercise stage and completion listeners.
                                @Override
                                public TaskStage getStage() {
                                    return new TaskStage.Simple("nested.outer.ctx");
                                }

                                /// Runs inline on executorB.
                                @Override
                                protected Executor getExecutor() {
                                    return executorB;
                                }

                                /// {@inheritDoc}
                                @Override
                                public Integer execute(TaskExecutionContext context) {
                                    callViaOuter.run();
                                    return 42;
                                }

                                /// {@inheritDoc}
                                @Override
                                protected void onFinished(@Nullable Throwable failure) {
                                    callViaOuter.run();
                                }
                            };
                            root.addTaskListener(new TaskListener() {
                                /// {@inheritDoc}
                                @Override
                                public void onExecutionStarted(Task<?> task) {
                                    callViaOuter.run();
                                }

                                /// {@inheritDoc}
                                @Override
                                public void onStageStarted(TaskStage.Scope scope) {
                                    callViaOuter.run();
                                }

                                /// {@inheritDoc}
                                @Override
                                public void onTaskFinished(Task<?> task, TaskStage.@Nullable Scope scope, @Nullable Throwable failure) {
                                    callViaOuter.run();
                                }

                                /// {@inheritDoc}
                                @Override
                                public void onStageFinished(TaskStage.Scope scope, @Nullable Throwable failure) {
                                    callViaOuter.run();
                                }
                            });
                            return root.run();
                        }
                    });
                }
            };
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertEquals(42, parent.run()));
            assertEquals(6, callbacks.get());
        } finally {
            executorA.shutdownNow();
            executorB.shutdownNow();
        }
    }

    /// A worker waiting on an outer task can still help callbacks emitted by a root helped during awaitShared.
    @Test
    void helpedRootCompletionCallbacksRemainHelpable() throws Exception {
        ExecutorService executorA = Executors.newSingleThreadExecutor();
        ExecutorService executorB = Executors.newSingleThreadExecutor();
        AtomicInteger callbacks = new AtomicInteger();
        try {
            Task<Integer> parent = new Task<>() {
                /// Runs on executorA and waits for the outer child on executorB.
                @Override
                protected Executor getExecutor() {
                    return executorA;
                }

                /// {@inheritDoc}
                @Override
                public Integer execute(TaskExecutionContext parentContext) throws Exception {
                    return parentContext.run(new Task<Integer>() {
                        /// Starts an independent root on executorB and immediately helps it via shared wait.
                        @Override
                        protected Executor getExecutor() {
                            return executorB;
                        }

                        /// {@inheritDoc}
                        @Override
                        public Integer execute(TaskExecutionContext outerContext) throws Exception {
                            Runnable callA = () -> {
                                try {
                                    callbacks.addAndGet(Task.supplyAsync(executorA, () -> 1).run());
                                } catch (Exception e) {
                                    throw new AssertionError(e);
                                }
                            };
                            Task<Integer> root = new Task<>() {
                                /// Declares a stage so onStageFinished also runs on the helping worker.
                                @Override
                                public TaskStage getStage() {
                                    return new TaskStage.Simple("helped.finish");
                                }

                                /// Targets executorB so outer helps run this submission while awaiting it.
                                @Override
                                protected Executor getExecutor() {
                                    return executorB;
                                }

                                /// {@inheritDoc}
                                @Override
                                public Integer execute(TaskExecutionContext context) {
                                    return 42;
                                }
                            };
                            root.addTaskListener(new TaskListener() {
                                /// {@inheritDoc}
                                @Override
                                public void onTaskFinished(Task<?> task, TaskStage.@Nullable Scope scope, @Nullable Throwable failure) {
                                    callA.run();
                                }

                                /// {@inheritDoc}
                                @Override
                                public void onStageFinished(TaskStage.Scope scope, @Nullable Throwable failure) {
                                    callA.run();
                                }
                            });
                            root.start();
                            return root.run();
                        }
                    });
                }
            };
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertEquals(42, parent.run()));
            assertEquals(2, callbacks.get());
        } finally {
            executorA.shutdownNow();
            executorB.shutdownNow();
        }
    }

    /// Shared waiters on a constrained executor can help nested work launched from pre-execution onFinished cleanup.
    @ParameterizedTest
    @ValueSource(strings = {"prepare", "cancel", "reject"})
    void preExecutionFailureCleanupRemainsHelpable(String mode) throws Exception {
        ExecutorService single = Executors.newSingleThreadExecutor();
        CountDownLatch cleanupEntered = new CountDownLatch(1);
        CountDownLatch observerStarted = new CountDownLatch(1);
        AtomicInteger cleanupResult = new AtomicInteger();
        try {
            Executor rejecting = command -> {
                throw new RejectedExecutionException("Rejected");
            };
            Task<Integer> root = new Task<>() {
                /// Fails in getExecutor or targets a distinct executor so pre-execution paths trigger cleanup.
                @Override
                protected Executor getExecutor() {
                    if ("prepare".equals(mode))
                        throw new IllegalStateException("Prepare failed");
                    return "reject".equals(mode) ? rejecting : Schedulers.io();
                }

                /// {@inheritDoc}
                @Override
                public Integer execute(TaskExecutionContext context) {
                    throw new AssertionError("Body should not run");
                }

                /// Waits for the single-threaded observer and then submits nested work to that executor.
                @Override
                protected void onFinished(@Nullable Throwable failure) {
                    cleanupEntered.countDown();
                    try {
                        assertTrue(observerStarted.await(10, TimeUnit.SECONDS));
                        cleanupResult.set(Task.supplyAsync(single, () -> 42).run());
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                }
            };
            if ("cancel".equals(mode))
                root.cancel();

            Task<?> observer = Task.supplyAsync(single, () -> {
                observerStarted.countDown();
                try {
                    root.run();
                    throw new AssertionError("Expected root failure");
                } catch (Exception expected) {
                    return expected;
                }
            });
            CompletableFuture<Throwable> starter = CompletableFuture.supplyAsync(() -> {
                try {
                    root.run();
                    throw new AssertionError("Expected root failure");
                } catch (Throwable expected) {
                    return expected;
                }
            });
            assertTrue(cleanupEntered.await(10, TimeUnit.SECONDS));
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                Object observed = observer.run();
                Throwable started = starter.get(10, TimeUnit.SECONDS);
                if ("prepare".equals(mode)) {
                    assertInstanceOf(IllegalStateException.class, observed);
                    assertInstanceOf(IllegalStateException.class, started);
                } else if ("cancel".equals(mode)) {
                    assertInstanceOf(CancellationException.class, observed);
                    assertInstanceOf(CancellationException.class, started);
                } else {
                    assertInstanceOf(RejectedExecutionException.class, observed);
                    assertInstanceOf(RejectedExecutionException.class, started);
                }
            });
            assertEquals(42, cleanupResult.get());
        } finally {
            single.shutdownNow();
        }
    }

    /// An observer waiting on an inner root can help work submitted through an enclosing outer context.
    @Test
    void innerObserverHelpsCrossTreeOuterContextWork() throws Exception {
        ExecutorService executorA = Executors.newSingleThreadExecutor();
        ExecutorService executorB = Executors.newSingleThreadExecutor();
        CountDownLatch rootEntered = new CountDownLatch(1);
        CountDownLatch observerWaiting = new CountDownLatch(1);
        try {
            CompletableFuture<Task<Integer>> innerRef = new CompletableFuture<>();
            Task<Integer> outer = new Task<>() {
                /// Runs on executorB and starts an independent root whose body dispatches to A via outerContext.
                @Override
                protected Executor getExecutor() {
                    return executorB;
                }

                /// {@inheritDoc}
                @Override
                public Integer execute(TaskExecutionContext outerContext) throws Exception {
                    Task<Integer> root = new Task<>() {
                        /// Runs inline on executorB.
                        @Override
                        protected Executor getExecutor() {
                            return executorB;
                        }

                        /// {@inheritDoc}
                        @Override
                        public Integer execute(TaskExecutionContext context) throws Exception {
                            rootEntered.countDown();
                            assertTrue(observerWaiting.await(10, TimeUnit.SECONDS));
                            int a = outerContext.run(Task.supplyAsync(executorA, () -> 10));
                            int b = outerContext.call(executorA, () -> 20);
                            List<Integer> c = outerContext.runAll(List.of(Task.supplyAsync(executorA, () -> 12)));
                            return a + b + c.get(0);
                        }
                    };
                    innerRef.complete(root);
                    return root.run();
                }
            };
            CompletableFuture<Integer> outerFuture = CompletableFuture.supplyAsync(() -> {
                try {
                    return outer.run();
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            });
            Task<Integer> root = innerRef.get(10, TimeUnit.SECONDS);
            assertTrue(rootEntered.await(10, TimeUnit.SECONDS));
            Task<Integer> observer = Task.supplyAsync(executorA, () -> {
                observerWaiting.countDown();
                return root.run();
            });
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                assertEquals(42, observer.run());
                assertEquals(42, outerFuture.get(10, TimeUnit.SECONDS));
            });
        } finally {
            executorA.shutdownNow();
            executorB.shutdownNow();
        }
    }

    /// Shared waiters on a constrained executor can help nested work invoked from root preparation overrides
    /// and from a decorated source's completion listener.
    @Test
    void sharedWaiterHelpsPrepareOverridesAndDecoratedSourceFinishedListener() throws Exception {
        ExecutorService single = Executors.newSingleThreadExecutor();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch observerStarted = new CountDownLatch(1);
        AtomicInteger callbackCount = new AtomicInteger();
        try {
            Task<Integer> root = new Task<>() {
                /// Runs nested work on single before any listener or executor lookup occurs.
                @Override
                public @Nullable TaskStage getStage() {
                    entered.countDown();
                    try {
                        assertTrue(observerStarted.await(10, TimeUnit.SECONDS));
                        callbackCount.addAndGet(Task.supplyAsync(single, () -> 1).run());
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                    return null;
                }

                /// {@inheritDoc}
                @Override
                public Integer execute(TaskExecutionContext context) {
                    return 7;
                }
            };
            Task<Integer> observer = Task.supplyAsync(single, () -> {
                observerStarted.countDown();
                return root.run();
            });
            CompletableFuture<Integer> starter = CompletableFuture.supplyAsync(() -> {
                try {
                    return root.run();
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            });
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                assertEquals(7, observer.run());
                assertEquals(7, starter.get(10, TimeUnit.SECONDS));
            });
            assertEquals(1, callbackCount.get());

            CountDownLatch sourceFinished = new CountDownLatch(1);
            CountDownLatch decoratorObserver = new CountDownLatch(1);
            AtomicInteger sourceFinishedResult = new AtomicInteger();
            TaskStage sourceStage = new TaskStage.Simple("decorated.source");
            Task<Integer> source = new Task<>() {
                /// Declares a stage so cancellation happens after source preparation and before submit().
                @Override
                public TaskStage getStage() {
                    return sourceStage;
                }

                /// Targets another executor so cancellation occurs in Context.submit().
                @Override
                protected Executor getExecutor() {
                    return Schedulers.io();
                }

                /// {@inheritDoc}
                @Override
                public Integer execute(TaskExecutionContext context) {
                    throw new AssertionError("Should be cancelled before execute");
                }
            };
            Task<Integer> decorated = source.withCounter();
            decorated.addTaskListener(new TaskListener() {
                /// Cancels after source preparation and runs nested work on single in source's onTaskFinished.
                @Override
                public void onStageStarted(TaskStage.Scope scope) {
                    if (scope.stage().equals(sourceStage)) {
                        decorated.cancel();
                    }
                }

                /// {@inheritDoc}
                @Override
                public void onTaskFinished(Task<?> task, TaskStage.@Nullable Scope scope, @Nullable Throwable failure) {
                    if (task == source) {
                        sourceFinished.countDown();
                        try {
                            assertTrue(decoratorObserver.await(10, TimeUnit.SECONDS));
                            sourceFinishedResult.set(Task.supplyAsync(single, () -> 99).run());
                        } catch (Exception e) {
                            throw new AssertionError(e);
                        }
                    }
                }
            });
            Task<Throwable> observer2 = Task.supplyAsync(single, () -> {
                decoratorObserver.countDown();
                return assertThrows(CancellationException.class, decorated::run);
            });
            CompletableFuture<Throwable> starter2 = CompletableFuture.supplyAsync(
                    () -> assertThrows(CancellationException.class, decorated::run));
            assertTrue(sourceFinished.await(10, TimeUnit.SECONDS));
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                assertInstanceOf(CancellationException.class, observer2.run());
                assertInstanceOf(CancellationException.class, starter2.get(10, TimeUnit.SECONDS));
            });
            assertEquals(99, sourceFinishedResult.get());
        } finally {
            single.shutdownNow();
        }
    }

    /// A new shared wait created during a helped submission's finish listener wakes waiters on the helper's ancestors.
    @Test
    void helpedCallbackSharedWaitWakesOuterWaiter() throws Exception {
        ExecutorService executorA = Executors.newSingleThreadExecutor();
        ExecutorService executorB = Executors.newSingleThreadExecutor();
        ExecutorService executorC = Executors.newSingleThreadExecutor();
        AtomicInteger nestedResult = new AtomicInteger();
        try {
            Task<Integer> parent = new Task<>() {
                /// Runs on executorA and waits for executorB.
                @Override
                protected Executor getExecutor() {
                    return executorA;
                }

                /// {@inheritDoc}
                @Override
                public Integer execute(TaskExecutionContext parentContext) throws Exception {
                    return parentContext.run(new Task<Integer>() {
                        /// Starts a root targeting B, then waits for C which observes that root so B helps run it.
                        @Override
                        protected Executor getExecutor() {
                            return executorB;
                        }

                        /// {@inheritDoc}
                        @Override
                        public Integer execute(TaskExecutionContext outerContext) throws Exception {
                            Task<Integer> root = Task.supplyAsync(executorB, () -> 7);
                            root.addTaskListener(new TaskListener() {
                                /// Registers a fresh shared wait for A-bound work after root has finished.
                                @Override
                                public void onTaskFinished(Task<?> task, TaskStage.@Nullable Scope scope, @Nullable Throwable failure) {
                                    Task<Integer> nested = Task.supplyAsync(executorA, () -> 42);
                                    nested.start();
                                    try {
                                        nestedResult.set(nested.run());
                                    } catch (Exception e) {
                                        throw new AssertionError(e);
                                    }
                                }
                            });
                            root.start();
                            return outerContext.run(Task.supplyAsync(executorC, root::run));
                        }
                    });
                }
            };
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertEquals(7, parent.run()));
            assertEquals(42, nestedResult.get());
        } finally {
            executorA.shutdownNow();
            executorB.shutdownNow();
            executorC.shutdownNow();
        }
    }

    /// Wait cycle detection catches both cross-tree outer-context dispatch and cross-thread progress callbacks.
    @Test
    void detectsCyclesAcrossOuterContextAndCrossThreadProgress() throws Exception {
        ExecutorService executorB = Executors.newSingleThreadExecutor();
        ExecutorService executorC = Executors.newSingleThreadExecutor();
        try {
            Task<@Nullable Void> crossTree = new Task<>() {
                /// Runs on executorB and dispatches to executorC via outerContext from inside an inner root.
                @Override
                protected Executor getExecutor() {
                    return executorB;
                }

                /// {@inheritDoc}
                @Override
                public @Nullable Void execute(TaskExecutionContext outerContext) throws Exception {
                    Task<@Nullable Void> root = new Task<>() {
                        /// Runs inline on executorB.
                        @Override
                        protected Executor getExecutor() {
                            return executorB;
                        }

                        /// {@inheritDoc}
                        @Override
                        public @Nullable Void execute(TaskExecutionContext context) throws Exception {
                            Task<@Nullable Void> self = this;
                            assertThrows(IllegalStateException.class,
                                    () -> outerContext.call(executorC, self::run));
                            assertThrows(IllegalStateException.class,
                                    () -> outerContext.run(Task.supplyAsync(executorC, self::run)));
                            return null;
                        }
                    };
                    return root.run();
                }
            };
            assertTimeoutPreemptively(Duration.ofSeconds(10), crossTree::run);

            Task<@Nullable Void> progressCycle = new Task<>() {
                /// Reports progress from another worker while waiting for that worker to return.
                @Override
                public @Nullable Void execute(TaskExecutionContext context) throws Exception {
                    TaskProgress progress = context.progress();
                    executorC.submit(() -> progress.update(0.5)).get(10, TimeUnit.SECONDS);
                    return null;
                }
            };
            AtomicBoolean rejected = new AtomicBoolean();
            progressCycle.addTaskListener(new TaskListener() {
                /// Re-entering the reporting task from another worker must be rejected immediately.
                @Override
                public void onTaskProgress(Task<?> task, double fraction) {
                    assertThrows(IllegalStateException.class, task::run);
                    rejected.set(true);
                }
            });
            assertTimeoutPreemptively(Duration.ofSeconds(10), progressCycle::run);
            assertTrue(rejected.get());
        } finally {
            executorB.shutdownNow();
            executorC.shutdownNow();
        }
    }

    /// A shared waiter helps callbacks from child preparation, cross-tree inline dispatches, and cross-thread progress.
    @Test
    void sharedWaiterHelpsChildPrepareCrossTreeInlineAndCrossThreadProgress() throws Exception {
        ExecutorService executorA = Executors.newSingleThreadExecutor();
        ExecutorService executorB = Executors.newSingleThreadExecutor();
        ExecutorService external = Executors.newSingleThreadExecutor();
        try {
            // 1. Ordinary child preparation calling work on A while A observes the child.
            CountDownLatch childPreparing = new CountDownLatch(1);
            CountDownLatch observerStarted = new CountDownLatch(1);
            AtomicInteger preparedResult = new AtomicInteger();
            Task<Integer> child = new Task<>() {
                /// Waits for A to observe this child, then runs work on A during preparation.
                @Override
                public @Nullable TaskStage getStage() {
                    childPreparing.countDown();
                    try {
                        assertTrue(observerStarted.await(10, TimeUnit.SECONDS));
                        preparedResult.set(Task.supplyAsync(executorA, () -> 11).run());
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                    return null;
                }

                /// {@inheritDoc}
                @Override
                public Integer execute(TaskExecutionContext context) {
                    return 7;
                }
            };
            Task<Integer> parent = new Task<>() {
                /// Runs on executorB.
                @Override
                protected Executor getExecutor() {
                    return executorB;
                }

                /// {@inheritDoc}
                @Override
                public Integer execute(TaskExecutionContext context) throws Exception {
                    return context.run(child);
                }
            };
            parent.start();
            assertTrue(childPreparing.await(10, TimeUnit.SECONDS));
            Task<Integer> observerA = Task.supplyAsync(executorA, () -> {
                observerStarted.countDown();
                return child.run();
            });
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                assertEquals(7, observerA.run());
                assertEquals(7, parent.run());
            });
            assertEquals(11, preparedResult.get());

            // 2. Cross-tree inline dispatch and direct-executor callback while A observes the inner root.
            CountDownLatch innerEntered = new CountDownLatch(1);
            CountDownLatch innerObserved = new CountDownLatch(1);
            Task<Integer> innerHolder = new Task<>() {
                /// Runs outer on B, enters inner inline on B, and dispatches via outerContext.
                @Override
                protected Executor getExecutor() {
                    return executorB;
                }

                /// {@inheritDoc}
                @Override
                public Integer execute(TaskExecutionContext outerContext) throws Exception {
                    Task<Integer> inner = new Task<>() {
                        /// Runs inline on B.
                        @Override
                        protected Executor getExecutor() {
                            return executorB;
                        }

                        /// {@inheritDoc}
                        @Override
                        public Integer execute(TaskExecutionContext innerContext) throws Exception {
                            innerEntered.countDown();
                            assertTrue(innerObserved.await(10, TimeUnit.SECONDS));
                            int inlineValue = outerContext.run(Task.completed(0).thenApplyAsync(executorA, x -> 20));
                            int directValue = outerContext.call(Runnable::run, () -> outerContext.call(executorA, () -> 22));
                            return inlineValue + directValue;
                        }
                    };
                    Task<Integer> watcher = Task.supplyAsync(executorA, () -> {
                        assertTrue(innerEntered.await(10, TimeUnit.SECONDS));
                        innerObserved.countDown();
                        return inner.run();
                    });
                    watcher.start();
                    int result = inner.run();
                    assertEquals(result, watcher.run());
                    return result;
                }
            };
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertEquals(42, innerHolder.run()));

            // 3. External thread reporting progress whose listener waits on A while A observes the root.
            CountDownLatch rootRunning = new CountDownLatch(1);
            CountDownLatch rootObserved = new CountDownLatch(1);
            AtomicInteger progressResult = new AtomicInteger();
            Task<Integer> progressRoot = new Task<>() {
                /// Waits on an external thread that reports progress to listeners.
                @Override
                protected Executor getExecutor() {
                    return executorB;
                }

                /// {@inheritDoc}
                @Override
                public Integer execute(TaskExecutionContext context) throws Exception {
                    rootRunning.countDown();
                    assertTrue(rootObserved.await(10, TimeUnit.SECONDS));
                    TaskProgress progress = context.progress();
                    external.submit(() -> progress.update(0.5)).get(10, TimeUnit.SECONDS);
                    return 9;
                }
            };
            progressRoot.addTaskListener(new TaskListener() {
                /// Runs work on A from the external progress-reporting thread.
                @Override
                public void onTaskProgress(Task<?> task, double fraction) {
                    try {
                        progressResult.set(Task.supplyAsync(executorA, () -> 33).run());
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                }
            });
            progressRoot.start();
            assertTrue(rootRunning.await(10, TimeUnit.SECONDS));
            Task<Integer> progressWatcher = Task.supplyAsync(executorA, () -> {
                rootObserved.countDown();
                return progressRoot.run();
            });
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                assertEquals(9, progressWatcher.run());
                assertEquals(9, progressRoot.run());
            });
            assertEquals(33, progressResult.get());
        } finally {
            executorA.shutdownNow();
            executorB.shutdownNow();
            external.shutdownNow();
        }
    }

    /// Borrowing an ancestor context in the same tree still rejects cycles back to the active child.
    @Test
    void detectsCycleWhenBorrowingAncestorContextInSameTree() {
        ExecutorService executorB = Executors.newSingleThreadExecutor();
        ExecutorService executorC = Executors.newSingleThreadExecutor();
        try {
            Task<@Nullable Void> outer = new Task<>() {
                /// Runs on executorB.
                @Override
                protected Executor getExecutor() {
                    return executorB;
                }

                /// {@inheritDoc}
                @Override
                public @Nullable Void execute(TaskExecutionContext outerContext) throws Exception {
                    Task<@Nullable Void> child = new Task<>() {
                        /// Runs inline on executorB and dispatches back to executorC through outerContext.
                        @Override
                        protected Executor getExecutor() {
                            return executorB;
                        }

                        /// {@inheritDoc}
                        @Override
                        public @Nullable Void execute(TaskExecutionContext childContext) {
                            Task<@Nullable Void> self = this;
                            assertThrows(IllegalStateException.class,
                                    () -> outerContext.call(executorC, self::run));
                            assertThrows(IllegalStateException.class,
                                    () -> outerContext.call(Runnable::run, () -> outerContext.call(executorC, self::run)));
                            assertThrows(IllegalStateException.class,
                                    () -> outerContext.call(Runnable::run, () -> outerContext.run(Task.supplyAsync(executorC, self::run))));
                            assertThrows(IllegalStateException.class,
                                    () -> outerContext.run(Task.supplyAsync(executorC, self::run)));
                            assertThrows(IllegalStateException.class,
                                    () -> outerContext.runAll(List.of(Task.supplyAsync(executorC, self::run))));
                            return null;
                        }
                    };
                    return outerContext.run(child);
                }
            };
            assertTimeoutPreemptively(Duration.ofSeconds(10), outer::run);
        } finally {
            executorB.shutdownNow();
            executorC.shutdownNow();
        }
    }

    /// A parent blocked on a child or bounded batch on a single-thread executor still services callbacks
    /// triggered when a third thread reports progress on the parent's TaskProgress.
    @Test
    void parentOnSingleThreadHelpsCrossThreadProgressWhileAwaitingChild() {
        ExecutorService executorA = Executors.newSingleThreadExecutor();
        ExecutorService executorB = Executors.newSingleThreadExecutor();
        ExecutorService external = Executors.newSingleThreadExecutor();
        try {
            AtomicInteger rendered = new AtomicInteger();
            Task<Integer> root = new Task<>() {
                /// Runs on single-threaded executorA and awaits children on executorB.
                @Override
                protected Executor getExecutor() {
                    return executorA;
                }

                /// {@inheritDoc}
                @Override
                public Integer execute(TaskExecutionContext context) throws Exception {
                    TaskProgress parentProgress = context.progress();
                    int first = context.run(Task.supplyAsync(executorB, () -> {
                        external.submit(() -> parentProgress.update(0.25)).get(10, TimeUnit.SECONDS);
                        return 20;
                    }));
                    List<Integer> batch = context.runAll(List.of(
                            Task.supplyAsync(executorB, () -> {
                                external.submit(() -> parentProgress.update(0.75)).get(10, TimeUnit.SECONDS);
                                return 10;
                            }),
                            Task.supplyAsync(executorB, () -> 12)), 1);
                    return first + batch.get(0) + batch.get(1);
                }
            };
            root.addTaskListener(new TaskListener() {
                /// Dispatches a render callback back to executorA from the external progress thread.
                @Override
                public void onTaskProgress(Task<?> task, double fraction) {
                    assertTrue(Task.runAsync(executorA, rendered::incrementAndGet).test());
                }
            });
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertEquals(42, root.run()));
            assertEquals(2, rendered.get());
        } finally {
            executorA.shutdownNow();
            executorB.shutdownNow();
            external.shutdownNow();
        }
    }

    /// Bounds the wait for dispatched work so a missed cycle releases the caller and its listener.
    private static Executor boundedDispatch(ExecutorService worker) {
        return command -> {
            try {
                worker.submit(command).get(10, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        };
    }
}
