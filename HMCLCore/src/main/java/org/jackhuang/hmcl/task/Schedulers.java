// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import javafx.application.Platform;
import org.jackhuang.hmcl.util.Lang;
import org.jackhuang.hmcl.util.MathUtils;
import org.jackhuang.hmcl.util.platform.Bits;
import org.jackhuang.hmcl.util.platform.SystemInfo;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Supplies executors used for task bodies, blocking I/O, and JavaFX callbacks.
public final class Schedulers {

    /// Prevents instantiation.
    private Schedulers() {
    }

    /// Virtual-thread executor factory, absent on runtimes older than Java 21.
    private static final @Nullable Function<String, ExecutorService> NEW_VIRTUAL_THREAD_PER_TASK_EXECUTOR;

    static {
        if (Runtime.version().feature() >= 21 && SystemInfo.CURRENT_ARCH.getBits() != Bits.BIT_32) {
            try {
                MethodHandles.Lookup lookup = MethodHandles.publicLookup();

                Class<?> vtBuilderCls = Class.forName("java.lang.Thread$Builder$OfVirtual");

                MethodHandle ofVirtualHandle = lookup.findStatic(Thread.class, "ofVirtual", MethodType.methodType(vtBuilderCls));
                MethodHandle setNameHandle = lookup.findVirtual(vtBuilderCls, "name", MethodType.methodType(vtBuilderCls, String.class, long.class));
                MethodHandle toFactoryHandle = lookup.findVirtual(vtBuilderCls, "factory", MethodType.methodType(ThreadFactory.class));
                MethodHandle newThreadPerTaskExecutorFactory = lookup.findStatic(Executors.class, "newThreadPerTaskExecutor", MethodType.methodType(ExecutorService.class, ThreadFactory.class));

                NEW_VIRTUAL_THREAD_PER_TASK_EXECUTOR = name -> {
                    try {
                        Object virtualThreadBuilder = ofVirtualHandle.invoke();
                        setNameHandle.invoke(virtualThreadBuilder, name, 1L);
                        ThreadFactory threadFactory = (ThreadFactory) toFactoryHandle.invoke(virtualThreadBuilder);

                        return (ExecutorService) newThreadPerTaskExecutorFactory.invokeExact(threadFactory);
                    } catch (Throwable e) {
                        throw new AssertionError("Unreachable", e);
                    }
                };
            } catch (Throwable e) {
                throw new AssertionError("Unreachable", e);
            }
        } else {
            NEW_VIRTUAL_THREAD_PER_TASK_EXECUTOR = null;
        }
    }

    /// Creates an unbounded service that starts a named virtual thread for each submission.
    /// Returns `null` on runtimes older than Java 21 or on 32-bit runtimes.
    public static @Nullable ExecutorService newVirtualThreadPerTaskExecutor(String name) {
        if (NEW_VIRTUAL_THREAD_PER_TASK_EXECUTOR == null) {
            return null;
        }

        return new UnboundedExecutorService(NEW_VIRTUAL_THREAD_PER_TASK_EXECUTOR.apply(name), true);
    }

    /// This thread pool is suitable for network and local I/O operations.
    ///
    /// For Java 21 or later, all tasks will be dispatched to virtual threads.
    ///
    /// @return Thread pool for I/O operations.
    public static ExecutorService io() {
        return Holder.IO_EXECUTOR;
    }

    /// Executes task bodies on virtual threads when available, or on a private fork/join
    /// pool that can compensate for workers waiting on child tasks.
    public static Executor defaultScheduler() {
        return Holder.TASK_EXECUTOR;
    }

    /// Returns a [SingleThreadExecutor] for the JavaFX application thread.
    public static SingleThreadExecutor javafx() {
        return JAVAFX_EXECUTOR;
    }

    /// Runs the action on the JavaFX thread, even when it is waiting for the calling task.
    /// Runs inline before toolkit initialization. Restores interruption after the action completes.
    public static void runOnFxThreadAndWait(Runnable action) {
        if (JAVAFX_EXECUTOR.isCurrentThread() || !TaskExecution.tryRunAndWait(JAVAFX_EXECUTOR, action))
            action.run();
    }

    /// Allows the JavaFX application thread to service callbacks while waiting for a task.
    private static final SingleThreadExecutor JAVAFX_EXECUTOR = new SingleThreadExecutor() {
        /// {@inheritDoc}
        @Override
        public boolean isCurrentThread() {
            return Platform.isFxApplicationThread();
        }

        /// {@inheritDoc}
        @Override
        public void execute(Runnable command) {
            Platform.runLater(command);
        }
    };

    /// Logs the application shutdown request.
    public static void shutdown() {
        LOG.info("Shutting down executor services.");

        // shutdownNow will interrupt all threads.
        // So when we want to close the app, no threads need to be waited for finish.
        // Sometimes it resolves the problem that the app does not exit.
    }

    /// Initializes shared executors on first use.
    private static final class Holder {
        /// Workers used by task bodies that synchronously coordinate child tasks.
        private static final ExecutorService TASK_EXECUTOR;

        /// Workers used by tasks that perform blocking I/O.
        private static final ExecutorService IO_EXECUTOR;

        static {
            @Nullable ExecutorService virtualThreads = newVirtualThreadPerTaskExecutor("HMCL Worker");
            if (virtualThreads != null) {
                TASK_EXECUTOR = virtualThreads;
                IO_EXECUTOR = virtualThreads;
            } else {
                int parallelism = MathUtils.clamp(Runtime.getRuntime().availableProcessors(), 4, 32);
                var workerIds = new AtomicLong();
                // Task submissions are not joined as ForkJoinTasks, so use local FIFO scheduling.
                TASK_EXECUTOR = new ForkJoinPool(parallelism, pool -> {
                    ForkJoinWorkerThread worker = ForkJoinPool.defaultForkJoinWorkerThreadFactory.newThread(pool);
                    worker.setName("HMCL Worker #" + workerIds.incrementAndGet());
                    return worker;
                }, null, true);

                IO_EXECUTOR = new UnboundedExecutorService(Executors.newCachedThreadPool(Lang.counterThreadFactory("IO", true)), false);
            }
        }
    }

}
