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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/// Verifies delivery and validation of progress independently of the UI toolkit.
@NotNullByDefault
final class TaskProgressTest {
    /// A child can share its reporter with a worker without losing repeated values or retries.
    @Test
    void reportsEveryUpdateOnTheCallingThread() {
        AtomicReference<@Nullable Thread> reportingThread = new AtomicReference<>();
        Task<?> child = new Task<@Nullable Void>() {
            /// Reports partial work from a worker and a retry from the task body.
            @Override
            public @Nullable Void execute(TaskExecutionContext context) throws Exception {
                TaskProgress reporter = context.progress();
                Schedulers.io().submit(() -> {
                    reportingThread.set(Thread.currentThread());
                    reporter.update(1, 4);
                    reporter.update(0.5);
                    reporter.update(0.5);
                }).get();
                reportingThread.set(Thread.currentThread());
                reporter.update(0);
                reporter.update(3, 2);
                reporter.update(0, 0);
                return null;
            }
        };
        List<Double> reports = new CopyOnWriteArrayList<>();
        Task<?> root = Task.allOf(child).addTaskListener(new TaskListener() {
            /// Records the source and value of each report before the task finishes.
            @Override
            public void onTaskProgress(Task<?> task, double fraction) {
                assertSame(child, task);
                assertSame(reportingThread.get(), Thread.currentThread());
                reports.add(fraction);
            }
        });
        assertTrue(root.test());
        assertEquals(List.of(0.25, 0.5, 0.5, 0.0, 1.0, 1.0), reports);
    }

    /// An unnamed wrapper reports a nonnegative estimate even when the clock has not advanced.
    @Test
    void fakeProgressStaysInRangeUntilCompletion() {
        AtomicInteger polls = new AtomicInteger();
        Task<Integer> task = Task.supplyAsync(() -> 42)
                .withFakeProgress(null, () -> polls.incrementAndGet() > 2, 3.0);
        assertNull(task.getName());
        List<Double> reports = new CopyOnWriteArrayList<>();
        task.addTaskListener(new TaskListener() {
            /// Records the estimates and final completion in delivery order.
            @Override
            public void onTaskProgress(Task<?> source, double fraction) {
                if (source == task)
                    reports.add(fraction);
            }
        });

        assertTrue(task.test(), () -> String.valueOf(task.exceptionNowOrNull()));
        assertEquals(42, task.resultNow());
        assertEquals(3, reports.size());
        assertEquals(0.0, reports.get(0));
        assertTrue(reports.get(1) >= 0.0 && reports.get(1) < 1.0);
        assertEquals(1.0, reports.get(2));
    }

    /// Rejects invalid scales before the source can run.
    @ParameterizedTest
    @ValueSource(doubles = {-1.0, 0.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY})
    void rejectsInvalidFakeProgressScale(double scale) {
        assertThrows(IllegalArgumentException.class,
                () -> Task.completed(0).withFakeProgress(new TaskName.Simple("Waiting"), () -> true, scale));
    }

    /// Cancellation on the first progress report stops the wait before the next estimate.
    @Test
    void cancelsFakeProgressWhileWaiting() {
        AtomicInteger polls = new AtomicInteger();
        Task<Integer> task = Task.completed(42).withFakeProgress(new TaskName.Simple("Waiting"),
                () -> polls.incrementAndGet() > 2, 1.0);
        task.addTaskListener(new TaskListener() {
            /// Cancels once the wrapper starts waiting.
            @Override
            public void onTaskProgress(Task<?> source, double fraction) {
                task.cancel();
            }
        });
        assertThrows(CancellationException.class, task::run);
        assertEquals(2, polls.get());
    }

    /// Runs the wait on the selected pool through executor inheritance.
    private static Task<Integer> fakeProgressOn(ForkJoinPool pool, BooleanSupplier done) {
        return new Task<>() {
            /// {@inheritDoc}
            @Override
            protected ForkJoinPool getExecutor() {
                return pool;
            }

            /// {@inheritDoc}
            @Override
            public Integer execute(TaskExecutionContext context) throws Exception {
                return context.run(Task.completed(42).withFakeProgress(new TaskName.Simple("Waiting"), done, 1.0));
            }
        };
    }

    /// A waiting worker must allow queued work on the same pool to signal completion.
    @Test
    void keepsForkJoinPoolAvailableWhileWaitingForFakeProgress() throws Exception {
        ForkJoinPool pool = new ForkJoinPool(1);
        CountDownLatch waiting = new CountDownLatch(1);
        AtomicBoolean done = new AtomicBoolean();
        Task<Integer> task = fakeProgressOn(pool, () -> {
            waiting.countDown();
            return done.get();
        });
        try {
            FutureTask<Integer> result = new FutureTask<>(task::run);
            Schedulers.io().execute(result);
            assertTrue(waiting.await(10, TimeUnit.SECONDS));
            pool.execute(() -> done.set(true));
            assertEquals(42, result.get(10, TimeUnit.SECONDS));
            assertTrue(done.get());
        } finally {
            done.set(true);
            pool.shutdownNow();
        }
    }

    /// A pool at its worker limit can still poll for completion.
    @Test
    void waitsForFakeProgressWithNoSpareWorkers() {
        ForkJoinPool pool = new ForkJoinPool(1, ForkJoinPool.defaultForkJoinWorkerThreadFactory, null,
                false, 1, 1, 1, null, 60, TimeUnit.SECONDS);
        try {
            CompletableFuture<Boolean> signal = new CompletableFuture<>();
            Task<Integer> task = fakeProgressOn(pool,
                    () -> signal.completeOnTimeout(true, 100, TimeUnit.MILLISECONDS).isDone());
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertEquals(42, task.run()));
            assertTrue(signal.isDone());
        } finally {
            pool.shutdownNow();
        }
    }

    /// Direct execution validates fractions and counts even without a listener.
    @Test
    void rejectsInvalidProgressWithoutListeners() throws Exception {
        new Task<@Nullable Void>() {
            /// Checks both reporting overloads.
            @Override
            public @Nullable Void execute(TaskExecutionContext context) {
                TaskProgress reporter = context.progress();
                assertThrows(IllegalArgumentException.class, () -> reporter.update(Double.NaN));
                assertThrows(IllegalArgumentException.class, () -> reporter.update(1.5));
                assertThrows(IllegalArgumentException.class, () -> reporter.update(-0.1));
                assertThrows(IllegalArgumentException.class, () -> reporter.update(-1, 1));
                assertThrows(IllegalArgumentException.class, () -> reporter.update(1, -1));
                return null;
            }
        }.run();
    }
}
