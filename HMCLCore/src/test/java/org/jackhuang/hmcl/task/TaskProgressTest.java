// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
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

    /// The first estimate must be nonnegative even when the clock has not advanced.
    @Test
    void fakeProgressStaysInRangeUntilCompletion() {
        AtomicInteger polls = new AtomicInteger();
        Task<Integer> task = Task.supplyAsync(() -> 42)
                .withFakeProgress(new TaskName.Simple("Waiting"), () -> polls.incrementAndGet() > 2, 3.0);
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
