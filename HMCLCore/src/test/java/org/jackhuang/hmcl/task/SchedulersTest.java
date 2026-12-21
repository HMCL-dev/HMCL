// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import javafx.application.Platform;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/// Exercises task scheduling and synchronous JavaFX callbacks.
@NotNullByDefault
final class SchedulersTest {
    /// An interrupted worker waits for its JavaFX action and retains its interrupt status.
    @Test
    @EnabledIf("org.jackhuang.hmcl.JavaFXLauncher#isStarted")
    void preservesInterruptionAcrossJavaFxWait() throws Exception {
        Task<Boolean> interrupted = Task.supplyAsync(() -> {
            AtomicBoolean published = new AtomicBoolean();
            Thread.currentThread().interrupt();
            Schedulers.runOnFxThreadAndWait(() -> published.set(Platform.isFxApplicationThread()));
            assertTrue(published.get());
            return Thread.interrupted();
        });
        assertTrue(interrupted.run());
    }

    /// A failure in the action must not trigger the fallback for an unavailable toolkit.
    @Test
    @EnabledIf("org.jackhuang.hmcl.JavaFXLauncher#isStarted")
    void propagatesJavaFxActionFailureWithoutRetrying() {
        AtomicInteger calls = new AtomicInteger();
        IllegalStateException failure = new IllegalStateException("Action failed");
        assertSame(failure, assertThrows(IllegalStateException.class, () ->
                Schedulers.runOnFxThreadAndWait(() -> {
                    calls.incrementAndGet();
                    assertTrue(Platform.isFxApplicationThread());
                    throw failure;
                })));
        assertEquals(1, calls.get());
    }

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
