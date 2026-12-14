// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util;

import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutor;
import org.jackhuang.hmcl.task.TaskListener;
import org.jackhuang.hmcl.task.TaskName;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

public class TaskTest {
    /// Structured and literal names can be assigned and cleared through either overload.
    @Test
    public void testCustomTaskName() {
        Task<?> task = Task.completed(42);
        String className = task.getClass().getName();
        assertNull(task.getName());
        String unnamedDescription = task.toString();
        assertFalse(unnamedDescription.isBlank());

        TaskName name = () -> "custom";
        task.setName(name);
        assertSame(name, task.getName());
        assertEquals(className + "[custom]", task.toString());

        task.setName((TaskName) null);
        assertNull(task.getName());
        assertEquals(unnamedDescription, task.toString());

        assertSame(task, task.setName("literal"));
        assertEquals(new TaskName.Simple("literal"), task.getName());
        assertEquals(className + "[literal]", task.toString());

        task.setName((String) null);
        assertNull(task.getName());
        assertEquals(unnamedDescription, task.toString());
    }

    /// A factory captures its caller before the task name is read.
    @Test
    public void testCallSiteTaskName() {
        Task<?> task = createTaskWithCallSiteName();
        TaskName.CallSite name = assertInstanceOf(TaskName.CallSite.class, task.getName());
        StackTraceElement frame = name.frame();
        assertEquals(TaskTest.class.getName(), frame.getClassName());
        assertEquals("createTaskWithCallSiteName", frame.getMethodName());
        assertEquals(TaskTest.class.getName() + ".createTaskWithCallSiteName(TaskTest.java:" + frame.getLineNumber() + ")", name.text());
    }

    /// Verifies call-site formatting when a stack frame lacks a source file name and rejects null arguments.
    @Test
    public void testTaskNameRecordValidationAndFormatting() {
        assertThrows(NullPointerException.class, () -> new TaskName.Simple(null));
        assertThrows(NullPointerException.class, () -> new TaskName.CallSite(null));

        StackTraceElement withoutFile = new StackTraceElement("org.example.Demo", "run", null, -1);
        assertEquals("org.example.Demo.run", new TaskName.CallSite(withoutFile).text());
    }

    /// Creates a task whose factory call can be distinguished from the code reading its name.
    private static Task<Integer> createTaskWithCallSiteName() {
        return Task.supplyAsync(() -> 42);
    }

    /// Observers receive the original error before it reaches the global handler.
    @Test
    public void expectErrorUncaught() {
        Error error = new Error();
        AtomicReference<@Nullable Throwable> observed = new AtomicReference<>();
        AtomicReference<@Nullable Throwable> uncaught = new AtomicReference<>();
        Thread.@Nullable UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        try {
            Thread.setDefaultUncaughtExceptionHandler((thread, failure) -> uncaught.set(failure));
            assertFalse(Task.composeAsync(() -> Task.allOf(
                    Task.allOf(Task.runAsync(() -> { throw error; }))
            )).whenComplete((value, failure) -> observed.set(failure)).test());
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous);
        }
        assertSame(error, observed.get());
        assertSame(error, uncaught.get());
    }

    /// Unhandled errors complete both kinds of tasks and reach the global handler.
    @Test
    public void testUnhandledFailureLifecycle() {
        for (Error error : new Error[]{new OutOfMemoryError(), new AssertionError()}) {
            assertFailureLifecycle(Task.runAsync(() -> { throw error; }), error);
            assertFailureLifecycle(Task.failed(error), error);
        }
        Throwable failure = new Throwable();
        assertFailureLifecycle(Task.failed(failure), failure);
    }

    /// Checks notifications and exception storage for a failure outside the Exception hierarchy.
    private void assertFailureLifecycle(Task<?> task, Throwable error) {
        AtomicInteger doneCount = new AtomicInteger();
        AtomicReference<@Nullable Boolean> doneFailed = new AtomicReference<>();
        AtomicInteger failedCount = new AtomicInteger();
        AtomicReference<@Nullable Throwable> failedThrowable = new AtomicReference<>();
        AtomicInteger stopCount = new AtomicInteger();
        AtomicReference<@Nullable Boolean> stopSuccess = new AtomicReference<>();
        AtomicReference<@Nullable Throwable> uncaught = new AtomicReference<>();

        task.onDone().register(event -> {
            doneCount.incrementAndGet();
            doneFailed.set(event.isFailed());
        });
        TaskExecutor executor = task.executor(new TaskListener() {
            /// Records the original failure delivered to the listener.
            @Override
            public void onFailed(Task<?> failedTask, Throwable throwable) {
                failedCount.incrementAndGet();
                failedThrowable.set(throwable);
            }

            /// Counts stop notifications and records the final outcome.
            @Override
            public void onStop(boolean success, TaskExecutor taskExecutor) {
                stopCount.incrementAndGet();
                stopSuccess.set(success);
            }
        });

        Thread.@Nullable UncaughtExceptionHandler previousHandler = Thread.getDefaultUncaughtExceptionHandler();
        try {
            Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> uncaught.set(throwable));
            assertFalse(executor.test());
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previousHandler);
        }

        assertEquals(1, doneCount.get());
        assertEquals(Boolean.TRUE, doneFailed.get());
        assertEquals(1, failedCount.get());
        assertSame(error, failedThrowable.get());
        assertEquals(1, stopCount.get());
        assertEquals(Boolean.FALSE, stopSuccess.get());
        assertEquals(Task.TaskState.FAILED, task.getState());
        assertNotNull(task.getException());
        assertSame(error, task.getException().getCause());
        assertNotNull(executor.getException());
        assertSame(error, executor.getException().getCause());
        assertSame(error, uncaught.get());
    }

    /// Successful tasks deliver a single completion event even if a listener throws.
    @Test
    public void testThrowingSuccessListeners() {
        for (boolean failOnDone : List.of(false, true)) {
            assertSuccessfulCompletion(Task.supplyAsync(() -> 42), failOnDone);
            assertSuccessfulCompletion(Task.completed(42), failOnDone);
        }
    }

    /// Checks that notification failures cannot trigger cleanup or block subsequent listeners.
    private void assertSuccessfulCompletion(Task<Integer> task, boolean failOnDone) {
        AssertionError error = new AssertionError(failOnDone ? "onDone" : "onFinished");
        AtomicInteger completions = new AtomicInteger();
        AtomicInteger cleanups = new AtomicInteger();
        AtomicInteger finished = new AtomicInteger();
        AtomicInteger failed = new AtomicInteger();
        task.onDone().register(event -> {
            completions.incrementAndGet();
            if (event.isFailed())
                cleanups.incrementAndGet();
            if (failOnDone)
                throw error;
        });
        TaskExecutor executor = task.executor(new TaskListener() {
            /// Simulates a broken progress listener.
            @Override
            public void onFinished(Task<?> completed) {
                if (!failOnDone)
                    throw error;
            }
        });
        executor.addTaskListener(new TaskListener() {
            /// Counts success notifications after the throwing listener.
            @Override
            public void onFinished(Task<?> completed) {
                finished.incrementAndGet();
            }

            /// Detects an erroneous transition to failure.
            @Override
            public void onFailed(Task<?> failedTask, Throwable failure) {
                failed.incrementAndGet();
            }
        });
        AtomicReference<@Nullable Throwable> uncaught = new AtomicReference<>();
        Thread.@Nullable UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        boolean success;
        try {
            Thread.setDefaultUncaughtExceptionHandler((thread, failure) -> uncaught.set(failure));
            success = executor.test();
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous);
        }
        assertEquals(1, completions.get());
        assertEquals(0, cleanups.get());
        assertEquals(1, finished.get());
        assertEquals(0, failed.get());
        assertTrue(success);
        assertEquals(Task.TaskState.SUCCEEDED, task.getState());
        assertEquals(42, task.getResult());
        assertNull(task.getException());
        assertNull(executor.getException());
        assertSame(error, uncaught.get());
    }

    /// Failure notifications cannot replace the task error or prevent later listeners from running.
    @Test
    public void testThrowingFailureListeners() {
        AssertionError error = new AssertionError("task");
        IllegalStateException doneFailure = new IllegalStateException("onDone");
        IllegalStateException listenerFailure = new IllegalStateException("onFailed");
        IllegalStateException stopFailure = new IllegalStateException("onStop");
        Task<?> task = Task.runAsync(() -> { throw error; });
        task.onDone().register(event -> { throw doneFailure; });
        TaskExecutor executor = task.executor(new TaskListener() {
            /// Fails independently of the done event.
            @Override
            public void onFailed(Task<?> failedTask, Throwable failure) {
                throw listenerFailure;
            }

            /// Fails before the remaining stop listeners run.
            @Override
            public void onStop(boolean success, TaskExecutor executor) {
                throw stopFailure;
            }
        });
        AtomicReference<@Nullable Throwable> observed = new AtomicReference<>();
        AtomicReference<@Nullable Boolean> stopped = new AtomicReference<>();
        executor.addTaskListener(new TaskListener() {
            /// Rethrows the original error to exercise the self-suppression guard.
            @Override
            public void onFailed(Task<?> failedTask, Throwable failure) {
                observed.set(failure);
                throw error;
            }

            /// Records the original outcome after an earlier listener threw.
            @Override
            public void onStop(boolean success, TaskExecutor executor) {
                stopped.set(success);
            }
        });

        AtomicReference<@Nullable Throwable> uncaught = new AtomicReference<>();
        Thread.@Nullable UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        try {
            Thread.setDefaultUncaughtExceptionHandler((thread, failure) -> uncaught.set(failure));
            assertFalse(executor.test());
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous);
        }
        assertEquals(Task.TaskState.FAILED, task.getState());
        assertSame(error, observed.get());
        assertSame(error, executor.getException().getCause());
        assertSame(error, uncaught.get());
        assertEquals(Boolean.FALSE, stopped.get());
        assertArrayEquals(new Throwable[]{doneFailure, listenerFailure, stopFailure}, error.getSuppressed());
    }

    /// Stop listeners observe a successful result even when their own failures need reporting.
    @Test
    public void testThrowingStopListenersAfterSuccess() {
        TaskExecutor executor = Task.completed(1).executor();
        IllegalStateException first = new IllegalStateException("first");
        IllegalStateException second = new IllegalStateException("second");
        AtomicInteger successes = new AtomicInteger();
        for (IllegalStateException failure : List.of(first, second)) {
            executor.addTaskListener(new TaskListener() {
                /// Records the result before throwing a distinct listener failure.
                @Override
                public void onStop(boolean success, TaskExecutor executor) {
                    if (success)
                        successes.incrementAndGet();
                    throw failure;
                }
            });
        }
        AtomicReference<@Nullable Throwable> uncaught = new AtomicReference<>();
        Thread.@Nullable UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        try {
            Thread.setDefaultUncaughtExceptionHandler((thread, failure) -> uncaught.set(failure));
            assertTrue(executor.test());
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous);
        }
        assertNull(executor.getException());
        assertEquals(2, successes.get());
        assertSame(first, uncaught.get());
        assertArrayEquals(new Throwable[]{second}, first.getSuppressed());
    }

    /// Recovering an error clears the executor failure and bypasses the global handler.
    @Test
    public void testRecoveredError() {
        Error error = new OutOfMemoryError();
        AtomicReference<@Nullable Throwable> uncaught = new AtomicReference<>();
        Thread.@Nullable UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Task<Result<Object>> recovered = Task.failed(error).wrapResult();
        TaskExecutor executor = recovered.executor();
        try {
            Thread.setDefaultUncaughtExceptionHandler((thread, failure) -> uncaught.set(failure));
            assertTrue(executor.test());
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous);
        }
        assertSame(error, recovered.getResult().getException());
        assertNull(executor.getException());
        assertNull(uncaught.get());
    }

    /// A wrapper without a cause remains a failure through synchronous and asynchronous execution.
    @Test
    public void testWrapperWithoutCause() throws Exception {
        for (Exception failure : new Exception[]{new CompletionException(null), new ExecutionException(null)}) {
            assertSame(failure, Task.failed(failure).wrapResult().run().getException());
            Task<Result<Void>> result = Task.runAsync(() -> { throw new CompletionException(failure); }).wrapResult();
            assertTrue(result.test());
            assertSame(failure, result.getResult().getException());
        }
    }

    /// Observers preserve the source value, including a successful null result.
    @Test
    public void testWhenComplete() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        Task<Integer> result = Task.completed(21).whenComplete((value, failure) -> {
            assertNull(failure);
            assertEquals(21, value);
            calls.incrementAndGet();
        }).thenApply(value -> value * 2);
        assertTrue(result.test());
        assertEquals(42, result.getResult());
        assertNull(Task.<@Nullable String>completed(null).whenComplete((value, failure) -> {
            assertNull(value);
            assertNull(failure);
            calls.incrementAndGet();
        }).run());
        assertEquals(2, calls.get());
    }

    /// The source failure takes precedence when both the source and the observer fail.
    @Test
    public void testObserverFailure() throws Exception {
        IOException source = new IOException("source");
        IOException observer = new IOException("observer");
        Task<Integer> task = Task.<Integer>failed(source).whenCompleteAsync((value, failure) -> {
            assertNull(value);
            assertSame(source, failure);
            throw observer;
        });
        assertFalse(task.test());
        assertSame(source, task.getException());
        assertArrayEquals(new Throwable[]{observer}, source.getSuppressed());

        Task<Integer> failedObserver = Task.completed(1).whenComplete((value, failure) -> { throw observer; });
        assertSame(observer, assertThrows(IOException.class, failedObserver::run));
        Task<Integer> sameFailure = Task.<Integer>failed(source).whenComplete((value, failure) -> { throw source; });
        assertSame(source, assertThrows(IOException.class, sameFailure::run));
        assertEquals(1, source.getSuppressed().length);
    }

    /// A handler can recover a failure, transform a success or fail with its own exception.
    @Test
    public void testHandle() throws Exception {
        IOException source = new IOException("source");
        Task<Integer> recovered = Task.<String>failed(source).handle((value, failure) -> {
            assertNull(value);
            assertSame(source, failure);
            return 21;
        }).handleAsync((value, failure) -> value * 2);
        TaskExecutor executor = recovered.executor();
        assertTrue(executor.test());
        assertEquals(42, recovered.getResult());
        assertNull(executor.getException());
        for (Throwable cause : new Throwable[]{source, new AssertionError(), new CancellationException(), new Throwable()}) {
            assertSame(cause, Task.failed(cause).wrapResult().run().getException());
        }
        IOException replacement = new IOException("replacement");
        Task<?> failed = Task.failed(source).handle((value, failure) -> { throw replacement; });
        assertFalse(failed.test());
        assertSame(replacement, failed.getException());
    }

    /// Explicit executors receive both success and failure callbacks.
    @Test
    public void testCompletionExecutors() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Thread worker = executor.submit(Thread::currentThread).get(10, TimeUnit.SECONDS);
            AtomicReference<@Nullable Thread> observed = new AtomicReference<>();
            Task<Thread> task = Task.completed(1)
                    .whenCompleteAsync(executor, (value, failure) -> observed.set(Thread.currentThread()))
                    .thenCompose(Task.failed(new IOException()))
                    .handleAsync(executor, (value, failure) -> {
                        assertInstanceOf(IOException.class, failure);
                        return Thread.currentThread();
                    });
            assertTrue(task.test());
            assertSame(worker, observed.get());
            assertSame(worker, task.getResult());
        } finally {
            executor.shutdownNow();
        }
    }

    /// Cancellation of a child can be recovered, but cancellation of the executor still wins.
    @Test
    public void testHandleCancellation() {
        CancellationException cancelled = new CancellationException();
        Task<Integer> recovered = Task.failed(cancelled).handle((value, failure) -> {
            assertSame(cancelled, failure);
            return 1;
        });
        assertTrue(recovered.test());
        assertEquals(1, recovered.getResult());

        Task<Integer> source = Task.completed(1);
        Task<Integer> root = source.handle((value, failure) -> 2);
        TaskExecutor executor = root.executor();
        executor.addTaskListener(new TaskListener() {
            /// Cancels the execution as soon as the source becomes ready.
            @Override
            public void onReady(Task<?> task) {
                if (task == source)
                    executor.cancel();
            }
        });
        assertFalse(executor.test());
        assertInstanceOf(CancellationException.class, executor.getException());
    }

    /// A callback inside a stage passes the enclosing stage through to the source.
    @Test
    public void testCompletionStageInheritance() {
        Task<Integer> source = Task.supplyAsync(() -> 1);
        Task<Integer> observed = source.whenComplete((value, failure) -> assertNull(failure));
        assertTrue(observed.withStage("install").test());
        assertEquals("install", source.getInheritedStage());
        assertEquals("install", observed.getInheritedStage());
        assertNull(observed.getStage());
    }

    /// Success-only continuations run in order and skip a failed predecessor.
    @Test
    public void testDirectContinuations() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        int result = Task.completed(1)
                .thenCompose(value -> Task.completed(value + 1))
                .thenAccept(calls::set)
                .thenRun(calls::incrementAndGet)
                .thenSupply(calls::get)
                .run();
        assertEquals(3, result);
        assertFalse(Task.failed(new IOException()).thenRun(calls::incrementAndGet).test());
        assertEquals(3, calls.get());
    }

    @Test
    @EnabledIf("org.jackhuang.hmcl.JavaFXLauncher#isStarted")
    public void testThenAccept() {
        AtomicBoolean flag = new AtomicBoolean();
        Object obj = new Object();
        boolean result = Task.supplyAsync(() -> obj)
                .thenAcceptAsync(Schedulers.io(), o -> {
                    flag.set(true);
                    assertSame(obj, o);
                })
                .test();

        assertTrue(result, "Task does not succeed");
        assertTrue(flag.get(), "ThenAccept has not been executed");
    }

    /// A failed cleanup remains visible on the cancellation reported by the enclosing installation.
    @Test
    public void testCancelledTaskWithFailedCleanup() {
        CancellationException cancellation = new CancellationException();
        IOException cleanupFailure = new IOException("abort");
        TaskExecutor executor = Task.failed(cancellation)
                .whenCompleteAsync((value, failure) -> { throw cleanupFailure; })
                .withStagesHints("install")
                .executor();
        assertFalse(executor.test());
        assertSame(cancellation, executor.getException());
        assertArrayEquals(new Throwable[]{cleanupFailure}, cancellation.getSuppressed());
    }

    /// Cancellation during predecessor notification skips success callbacks but still runs cleanup.
    @Test
    public void testCancellationAfterPredecessorFinishes() {
        AtomicInteger calls = new AtomicInteger();
        for (var continuation : List.<Function<Task<Integer>, Task<?>>>of(
                source -> source.thenSupplyAsync(calls::incrementAndGet),
                source -> source.thenSupplyAsync("supplier", calls::incrementAndGet),
                source -> source.thenApply(value -> calls.incrementAndGet()),
                source -> source.thenAccept(value -> calls.incrementAndGet()),
                source -> source.thenRunAsync(calls::incrementAndGet),
                source -> source.thenComposeAsync(value -> Task.completed(calls.incrementAndGet())))) {
            Task<Integer> source = Task.completed(1);
            Task<?> next = continuation.apply(source);
            AtomicReference<@Nullable Throwable> observed = new AtomicReference<>();
            TaskExecutor executor = next.whenCompleteAsync((value, failure) -> observed.set(failure)).executor();
            executor.addTaskListener(new TaskListener() {
                /// Cancels after the source succeeds and before its continuation can start.
                @Override
                public void onFinished(Task<?> task) {
                    if (task == source)
                        executor.cancel();
                }
            });

            assertFalse(executor.test());
            assertEquals(0, calls.get());
            assertEquals(Task.TaskState.SUCCEEDED, source.getState());
            assertInstanceOf(CancellationException.class, observed.get());
            assertSame(observed.get(), executor.getException());
        }
    }

    /// A running task that detects cancellation reports the same cancellation to every observer.
    @Test
    public void testInterruptionDuringCancellation() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        InterruptedException interrupted = new InterruptedException("Asset check interrupted");
        Task<@Nullable Void> source = new Task<>() {
            /// Checks for cancellation after the test releases the running task.
            @Override
            public void execute() throws InterruptedException {
                started.countDown();
                resume.await();
                if (isCancelled())
                    throw interrupted;
            }
        };
        AtomicReference<@Nullable Throwable> observed = new AtomicReference<>();
        AtomicReference<@Nullable Throwable> reported = new AtomicReference<>();
        CompletableFuture<Boolean> stopped = new CompletableFuture<>();
        Task<?> root = source.whenCompleteAsync((value, failure) -> observed.set(failure));
        TaskExecutor executor = root.executor(new TaskListener() {
            /// Records the source failure before the completion callback runs.
            @Override
            public void onFailed(Task<?> task, Throwable failure) {
                if (task == source)
                    reported.set(failure);
            }

            /// Publishes the final outcome to the test thread.
            @Override
            public void onStop(boolean success, TaskExecutor executor) {
                stopped.complete(success);
            }
        });
        try {
            executor.start();
            assertTrue(started.await(10, TimeUnit.SECONDS));
            executor.cancel();
        } finally {
            resume.countDown();
        }
        assertFalse(stopped.get(10, TimeUnit.SECONDS));
        CancellationException cancellation = assertInstanceOf(CancellationException.class, source.getException());
        assertSame(cancellation, reported.get());
        assertSame(cancellation, observed.get());
        assertSame(cancellation, executor.getException());
        assertSame(cancellation, root.getException());
        assertSame(interrupted, cancellation.getCause());
    }

    /// Verifies that cancellation lets a running task finish but prevents its continuation from running.
    @Test
    public void testCancellation() throws InterruptedException, ExecutionException, TimeoutException {
        AtomicBoolean taskCompleted = new AtomicBoolean();
        AtomicBoolean continuationExecuted = new AtomicBoolean();
        CountDownLatch taskStarted = new CountDownLatch(1);
        CountDownLatch releaseTask = new CountDownLatch(1);
        CompletableFuture<Boolean> stopped = new CompletableFuture<>();
        Task<?> task = Task.runAsync(() -> {
            taskStarted.countDown();
            releaseTask.await();
            taskCompleted.set(true);
        }).thenRunAsync(() -> continuationExecuted.set(true));
        TaskExecutor executor = task.executor(new TaskListener() {
            /// Publishes the execution result to the waiting test thread.
            @Override
            public void onStop(boolean success, TaskExecutor taskExecutor) {
                stopped.complete(success);
            }
        });
        try {
            executor.start();
            assertTrue(taskStarted.await(30, TimeUnit.SECONDS), "Task should start before cancellation");
            executor.cancel();
        } finally {
            // Keep the task running until cancellation is requested, and release it even if setup fails.
            releaseTask.countDown();
        }

        assertFalse(stopped.get(30, TimeUnit.SECONDS), "Task should fail because we have cancelled it");
        assertInstanceOf(CancellationException.class, executor.getException(), "CancellationException should be recorded");
        assertInstanceOf(CancellationException.class, task.getException(), "CancellationException should be recorded");
        assertTrue(taskCompleted.get(), "Cancellation should not interrupt the running task");
        assertFalse(continuationExecuted.get(), "Continuation should not run after cancellation");
    }

    @Test
    public void testCompletableFutureCancellation() throws Throwable {
        AtomicBoolean flag = new AtomicBoolean(false);
        CountDownLatch latch = new CountDownLatch(1);
        CompletableFuture<?> task = CompletableFuture.runAsync(() -> {
            latch.countDown();
            System.out.println("Sleep");
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                e.printStackTrace();
            }
            // default executor cannot interrupt task.
            flag.getAndSet(true);
            System.out.println("End");
        }).thenComposeAsync(non -> {
            System.out.println("compose");
            return CompletableFuture.allOf(CompletableFuture.runAsync(() -> {
                System.out.println("No way!");
                try {
                    Thread.sleep(200);
                } catch (InterruptedException e) {
                    e.printStackTrace();
                }
                fail("Cannot reach here");
            }));
        });
        Lang.thread(() -> {
            try {
                latch.await();
                System.out.println("Main thread start waiting");
                Thread.sleep(100);
                System.out.println("Cancel");
                task.cancel(true);
            } catch (InterruptedException e) {
                fail(e);
            }
        });
        System.out.println("Start");
        try {
            task.get();
        } catch (CancellationException e) {
            System.out.println("Successfully cancelled");
        }
        //Assert.assertFalse("Task should fail because we have cancelled it", );
        Thread.sleep(4000);
        //Assert.assertNull("CancellationException should not be recorded.", executor.getException());
        //Assert.assertTrue("Thread.sleep cannot be interrupted", flag.get());
    }

    public void testRejectedExecutionException() {
        Schedulers.defaultScheduler();
        Schedulers.shutdown();

        Task<?> task = Task.runAsync(() -> {
            Thread.sleep(1000);
        });

        boolean result = task.test();

        assertFalse(result, "Task should fail since ExecutorService is shut down and RejectedExecutionException should be thrown");
        assertInstanceOf(RejectedExecutionException.class, task.getException(), "RejectedExecutionException should be recorded");
    }
}
