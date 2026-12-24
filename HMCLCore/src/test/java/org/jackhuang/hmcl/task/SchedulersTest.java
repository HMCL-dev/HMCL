// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import javafx.application.Platform;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.FutureTask;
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

    /// A synchronous caller on the JavaFX thread can service a callback from the awaited task.
    @Test
    @EnabledIf("org.jackhuang.hmcl.JavaFXLauncher#isStarted")
    void returnsToJavaFxCaller() throws Exception {
        FutureTask<Boolean> check = new FutureTask<>(() -> new Task<Boolean>() {
            /// {@inheritDoc}
            @Override
            public Boolean execute(TaskExecutionContext context) throws Exception {
                return context.call(Schedulers.javafx(), Platform::isFxApplicationThread);
            }
        }.run());
        Platform.runLater(check);
        assertTrue(check.get(10, TimeUnit.SECONDS));
    }

    /// The JavaFX callback leaves the event loop available and its child inherits the task body's executor.
    @Test
    @EnabledIf("org.jackhuang.hmcl.JavaFXLauncher#isStarted")
    void keepsJavaFxAvailableWhileWaitingForSource() throws Exception {
        Task<Boolean> source = Task.supplyAsync(() -> {
            FutureTask<Boolean> event = new FutureTask<>(Platform::isFxApplicationThread);
            Platform.runLater(event);
            return event.get(10, TimeUnit.SECONDS);
        });
        Task<Boolean> composed = source.thenComposeAsync(Schedulers.javafx(), processed -> {
            assertTrue(processed);
            assertTrue(Platform.isFxApplicationThread());
            return Task.supplyAsync(Platform::isFxApplicationThread);
        });
        assertFalse(composed.run());
    }

    /// A task dispatched onto JavaFX leaves the event thread available for the next event.
    @Test
    @EnabledIf("org.jackhuang.hmcl.JavaFXLauncher#isStarted")
    void javaFxDoesNotPassInterruptionToNextEvent() throws Exception {
        Task<?> task = Task.runAsync(Schedulers.javafx(), () -> Thread.currentThread().interrupt());
        assertThrows(CancellationException.class, task::run);
        FutureTask<Boolean> next = new FutureTask<>(Thread::interrupted);
        Platform.runLater(next);
        assertFalse(next.get(10, TimeUnit.SECONDS));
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
