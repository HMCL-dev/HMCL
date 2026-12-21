// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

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
            public void execute() throws Exception {
                TaskProgress reporter = progress();
                Schedulers.io().submit(() -> {
                    reportingThread.set(Thread.currentThread());
                    reporter.update(1, 4);
                    reporter.update(0.5);
                    reporter.update(0.5);
                }).get();
                reportingThread.set(Thread.currentThread());
                updateProgress(0);
                updateProgress(3, 2);
                updateProgress(0, 0);
            }
        };
        List<Double> reports = new CopyOnWriteArrayList<>();
        TaskExecutor executor = Task.allOf(child).executor(new TaskListener() {
            /// Records the source and value of each report before the task finishes.
            @Override
            public void onTaskProgress(Task<?> task, double fraction) {
                assertSame(child, task);
                assertSame(reportingThread.get(), Thread.currentThread());
                reports.add(fraction);
            }
        });
        assertTrue(executor.test());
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
        TaskExecutor executor = task.executor(new TaskListener() {
            /// Records the estimates and final completion in delivery order.
            @Override
            public void onTaskProgress(Task<?> source, double fraction) {
                if (source == task)
                    reports.add(fraction);
            }
        });

        assertTrue(executor.test(), () -> String.valueOf(executor.getException()));
        assertEquals(42, task.getResult());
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

    /// Cancellation stops the wait even when the completion signal remains false.
    @Test
    void cancelsFakeProgressWhileWaiting() {
        AtomicInteger polls = new AtomicInteger();
        Task<Integer> task = Task.completed(42).withFakeProgress(new TaskName.Simple("Waiting"),
                () -> polls.incrementAndGet() > 2, 1.0);
        task.setCancelled(() -> true);
        assertThrows(CancellationException.class, task::run);
    }

    /// A waiting worker must allow queued work on the same pool to signal completion.
    @Test
    void keepsForkJoinPoolAvailableWhileWaitingForFakeProgress() throws Exception {
        ForkJoinPool pool = new ForkJoinPool(1);
        CountDownLatch waiting = new CountDownLatch(1);
        AtomicBoolean done = new AtomicBoolean();
        Task<Integer> task = Task.completed(42).withFakeProgress(new TaskName.Simple("Waiting"), () -> {
            waiting.countDown();
            return done.get();
        }, 1.0);
        try {
            var result = pool.submit(task::run);
            assertTrue(waiting.await(10, TimeUnit.SECONDS));
            pool.execute(() -> done.set(true));
            assertEquals(42, result.get(10, TimeUnit.SECONDS));
        } finally {
            done.set(true);
            pool.shutdownNow();
        }
    }

    /// A pool at its worker limit can still poll for completion.
    @Test
    void waitsForFakeProgressWithNoSpareWorkers() throws Exception {
        ForkJoinPool pool = new ForkJoinPool(1, ForkJoinPool.defaultForkJoinWorkerThreadFactory, null,
                false, 1, 1, 1, null, 60, TimeUnit.SECONDS);
        try {
            AtomicInteger polls = new AtomicInteger();
            Task<Integer> task = Task.completed(42).withFakeProgress(new TaskName.Simple("Waiting"),
                    () -> polls.incrementAndGet() > 2, 1.0);
            assertEquals(42, pool.submit(task::run).get(10, TimeUnit.SECONDS));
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
            public void execute() {
                TaskProgress reporter = progress();
                assertThrows(IllegalArgumentException.class, () -> reporter.update(Double.NaN));
                assertThrows(IllegalArgumentException.class, () -> reporter.update(1.5));
                assertThrows(IllegalArgumentException.class, () -> reporter.update(-0.1));
                assertThrows(IllegalArgumentException.class, () -> reporter.update(-1, 1));
                assertThrows(IllegalArgumentException.class, () -> reporter.update(1, -1));
            }
        }.run();
    }
}
