// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/// Exercises scheduling of independently submitted tasks.
@NotNullByDefault
final class SchedulersTest {
    /// An independent root can run while earlier roots wait for work on another executor.
    @Test
    void runsIndependentRootWhileWorkersWaitForChildren() throws Exception {
        int parents = Schedulers.defaultScheduler() instanceof ForkJoinPool pool ? pool.getParallelism() : 4;

        CountDownLatch childrenRunning = new CountDownLatch(parents);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(parents);
        try {
            for (int i = 0; i < parents; i++) {
                Task.runAsync(Schedulers.io(), () -> {
                    childrenRunning.countDown();
                    release.await();
                }).thenRunAsync(finished::countDown).start();
            }
            assertTrue(childrenRunning.await(10, TimeUnit.SECONDS));

            CountDownLatch independent = new CountDownLatch(1);
            Task.runAsync(independent::countDown).start();
            assertTrue(independent.await(10, TimeUnit.SECONDS));
        } finally {
            release.countDown();
        }
        assertTrue(finished.await(10, TimeUnit.SECONDS));
    }
}
