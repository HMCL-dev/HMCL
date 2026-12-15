// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util;

import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskListener;
import org.jackhuang.hmcl.task.TaskName;
import org.jackhuang.hmcl.task.TaskStage;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/// Tests task names, continuations, and failure reporting.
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

    /// Naming a factory task or continuation leaves its executor and visibility unchanged.
    @Test
    public void testTaskNameOverrides() {
        AtomicBoolean dispatched = new AtomicBoolean();
        Executor executor = command -> {
            dispatched.set(true);
            command.run();
        };
        for (Task<?> task : List.of(
                Task.supplyAsync(executor, () -> 1),
                Task.runAsync(executor, () -> {}),
                Task.composeAsync(executor, () -> Task.completed(1)),
                Task.completed(1).thenApplyAsync(executor, value -> value + 1),
                Task.completed(1).thenAcceptAsync(executor, value -> {}),
                Task.completed(1).thenRunAsync(executor, () -> {}),
                Task.completed(1).thenSupplyAsync(executor, () -> 2))) {
            assertInstanceOf(TaskName.CallSite.class, task.getName());
            task.setName("custom");
            assertEquals(new TaskName.Simple("custom"), task.getName());
            assertEquals(Task.Significance.MODERATE, task.getSignificance());
            assertTrue(task.test());
            assertTrue(dispatched.getAndSet(false));
        }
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

    /// A fatal failure from an adapted future reaches the root, its observers, and the uncaught handler.
    @Test
    public void reportsFatalChildFailure() {
        OutOfMemoryError error = new OutOfMemoryError("Child failed");
        Task<?> child = Task.fromCompletableFuture(CompletableFuture.failedFuture(error));
        List<@Nullable Throwable> observed = new ArrayList<>();
        Task<?> root = Task.allOf(child).whenComplete((result, failure) -> observed.add(failure));
        List<Boolean> finished = new ArrayList<>();
        root.addTaskListener(new TaskListener() {
            /// Records the root outcome delivered to listeners.
            @Override
            public void onExecutionFinished(Task<?> task, boolean success) {
                finished.add(success);
            }
        });

        AtomicReference<@Nullable Throwable> uncaught = new AtomicReference<>();
        Thread.@Nullable UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        try {
            Thread.setDefaultUncaughtExceptionHandler((thread, failure) -> uncaught.set(failure));
            assertFalse(root.test());
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous);
        }
        assertEquals(List.of(error), observed);
        assertEquals(List.of(false), finished);
        assertSame(error, root.exceptionNow());
        assertSame(error, uncaught.get());
    }

    /// Completion listeners run before the uncaught runtime exception handler.
    @Test
    public void notifiesExecutionFinishedBeforeUncaughtExceptionHandler() {
        IllegalStateException failure = new IllegalStateException("Unexpected failure");
        Task<?> root = Task.failed(failure);
        List<String> events = new ArrayList<>();
        root.addTaskListener(new TaskListener() {
            /// Records execution completion before uncaught failure reporting.
            @Override
            public void onExecutionFinished(Task<?> task, boolean success) {
                assertSame(root, task);
                assertFalse(success);
                events.add("finished");
            }
        });

        try {
            Task.setUncaughtExceptionHandler((thread, cause) -> {
                assertSame(failure, cause);
                events.add("uncaught");
            });
            assertFalse(root.test());
        } finally {
            Task.setUncaughtExceptionHandler(null);
        }
        assertEquals(List.of("finished", "uncaught"), events);
    }

    /// Completion listeners run before the default uncaught exception handler for fatal errors.
    @Test
    public void notifiesExecutionFinishedBeforeFatalUncaughtHandler() {
        AssertionError error = new AssertionError("Fatal failure");
        Task<?> root = Task.failed(error);
        List<String> events = new ArrayList<>();
        root.addTaskListener(new TaskListener() {
            /// Records execution completion before fatal error reporting.
            @Override
            public void onExecutionFinished(Task<?> task, boolean success) {
                assertSame(root, task);
                assertFalse(success);
                events.add("finished");
            }
        });

        Thread.@Nullable UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        try {
            Thread.setDefaultUncaughtExceptionHandler((thread, cause) -> {
                assertSame(error, cause);
                events.add("uncaught");
            });
            assertFalse(root.test());
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous);
        }
        assertEquals(List.of("finished", "uncaught"), events);
    }

    /// A wrapper without a cause remains a failure through synchronous and asynchronous execution.
    @Test
    public void testWrapperWithoutCause() throws Exception {
        for (Exception failure : new Exception[]{new CompletionException(null), new ExecutionException(null)}) {
            assertSame(failure, Task.failed(failure).wrapResult().run().getException());
            Task<Result<@Nullable Void>> result = Task.runAsync(() -> { throw new CompletionException(failure); }).wrapResult();
            assertTrue(result.test());
            assertSame(failure, result.resultNow().getException());
        }
    }

    /// Adapting a cancelled future preserves the original cancellation and its suppressed failures.
    @Test
    public void testFutureCancellation() {
        CancellationException cancellation = new CancellationException();
        cancellation.addSuppressed(new IOException("cleanup"));
        Task<?> task = Task.fromCompletableFuture(CompletableFuture.failedFuture(cancellation));
        assertSame(cancellation, assertThrows(CancellationException.class, task::run));
        assertTrue(task.isCancelled());
    }

    /// A missing child fails when passed directly or when its factory runs.
    @Test
    public void rejectsMissingComposedChild() {
        @Nullable Task<String> missing = null;
        assertThrows(NullPointerException.class, () -> Task.completed(1).thenCompose(missing));
        assertThrows(NullPointerException.class, Task.completed(1).thenCompose(() -> missing)::run);
        assertThrows(NullPointerException.class, Task.completed(1).thenComposeAsync(value -> missing)::run);
        assertThrows(NullPointerException.class, Task.composeAsync(() -> missing)::run);
    }

    /// A required child can itself complete successfully with a null result.
    @Test
    public void acceptsNullChildResults() throws Exception {
        Task<@Nullable String> task = Task.composeAsync(() -> Task.completed(null));
        assertNull(task.thenCompose(Task::completed).run());
    }

    /// Skipping a child publishes a null result and allows the next continuation to run.
    @Test
    public void skipsAbsentComposedChildren() {
        Task<@Nullable String> source = Task.composeOptionalAsync(() -> null);
        Task<@Nullable String> composed = source.thenComposeOptionalAsync(value -> {
            assertNull(value);
            return null;
        });
        Task<Boolean> continued = composed.thenApply(value -> value == null);
        assertTrue(continued.test());
        assertEquals(Boolean.TRUE, continued.resultNow());
    }

    /// Optional composition forwards the result or failure of a selected child.
    @Test
    public void forwardsOptionalChildOutcome() throws Exception {
        assertEquals("present", Task.composeOptionalAsync(() -> Task.completed("present"))
                .thenComposeOptional(Task::completed).run());

        IOException failure = new IOException();
        AtomicBoolean dispatched = new AtomicBoolean();
        Task<?> failed = Task.completed(1).thenComposeOptionalAsync(command -> {
            dispatched.set(true);
            command.run();
        }, value -> Task.failed(failure));
        assertFalse(failed.test());
        assertTrue(dispatched.get());
        assertSame(failure, failed.exceptionNow());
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

    /// Completion observers preserve the source value for downstream continuations, including null.
    @Test
    public void testWhenCompletePreservesResult() throws Exception {
        StringBuilder value = new StringBuilder("result");
        Task<StringBuilder> observed = Task.completed(value).whenComplete((result, failure) -> {
            assertSame(value, result);
            assertNull(failure);
            value.append('!');
        });
        assertEquals("result!", observed.thenApply(StringBuilder::toString).run());
        assertSame(value, observed.resultNow());

        Task<@Nullable String> nullable = Task.<@Nullable String>completed(null).whenComplete((result, failure) -> {
            assertNull(result);
            assertNull(failure);
        });
        assertNull(nullable.run());
    }

    /// A callback failure is suppressed when the source failed and propagates when the source succeeded.
    @Test
    public void testWhenComplete() {
        AssertionError source = new AssertionError("source");
        IOException callback = new IOException("callback");
        Task<?> failedCallback = Task.completed(1).thenAcceptAsync(Schedulers.io(), value -> { throw source; });
        Task<?> observed = failedCallback.whenCompleteAsync(Schedulers.io(), (value, failure) -> {
            assertNull(value);
            assertSame(source, failure);
            throw callback;
        });
        assertSame(source, assertThrows(AssertionError.class, observed::run));
        assertArrayEquals(new Throwable[]{callback}, source.getSuppressed());

        IOException sourceException = new IOException("source");
        AssertionError callbackError = new AssertionError("callback");
        Task<?> failedCleanup = Task.failed(sourceException).whenComplete((value, failure) -> { throw callbackError; });
        assertSame(sourceException, assertThrows(IOException.class, failedCleanup::run));
        assertArrayEquals(new Throwable[]{callbackError}, sourceException.getSuppressed());

        Task<?> rethrown = Task.failed(callback).whenComplete((value, failure) -> { throw callback; });
        assertSame(callback, assertThrows(IOException.class, rethrown::run));
        assertEquals(0, callback.getSuppressed().length);

        Task<?> successfulSource = Task.completed(1).whenComplete((value, failure) -> {
            assertEquals(1, value);
            assertNull(failure);
            throw callback;
        });
        assertSame(callback, assertThrows(IOException.class, successfulSource::run));
    }

    /// Cancellation at predecessor completion skips the success callback but still runs the observer.
    @Test
    public void testCancellationAfterPredecessorFinishes() {
        AtomicInteger calls = new AtomicInteger();
        for (var continuation : List.<Function<Task<Integer>, Task<?>>>of(
                source -> source.thenSupplyAsync(calls::incrementAndGet),
                source -> source.thenSupplyAsync(calls::incrementAndGet)
                        .setName("supplier").setSignificance(Task.Significance.MAJOR),
                source -> source.thenApply(value -> calls.incrementAndGet()),
                source -> source.thenAccept(value -> calls.incrementAndGet()),
                source -> source.thenRunAsync(calls::incrementAndGet),
                source -> source.thenComposeAsync(value -> Task.completed(calls.incrementAndGet())))) {
            Task<Integer> source = Task.completed(1);
            AtomicReference<@Nullable Throwable> observed = new AtomicReference<>();
            Task<?> root = continuation.apply(source)
                    .whenCompleteAsync((value, failure) -> observed.set(failure));
            root.addTaskListener(new TaskListener() {
                /// Cancels after the source publishes its value and before its continuation resumes.
                @Override
                public void onTaskFinished(Task<?> task, TaskStage.@Nullable Scope scope, @Nullable Throwable failure) {
                    if (task == source)
                        root.cancel();
                }
            });
            assertFalse(root.test());
            assertEquals(1, source.resultNow());
            assertEquals(0, calls.get());
            assertInstanceOf(CancellationException.class, observed.get());
            assertSame(observed.get(), root.exceptionNow());
        }
    }

    /// A failing completion observer leaves its failure attached to the original cancellation.
    @Test
    public void testCancelledTaskWithFailedCleanup() {
        CancellationException cancellation = new CancellationException();
        IOException cleanupFailure = new IOException("abort");
        Task<?> root = Task.failed(cancellation)
                .whenCompleteAsync((value, failure) -> { throw cleanupFailure; })
                .withStageHints(new TaskStage.Simple("install"));
        assertFalse(root.test());
        assertSame(cancellation, root.exceptionNow());
        assertArrayEquals(new Throwable[]{cleanupFailure}, cancellation.getSuppressed());
    }

    /// A handler can transform a success, return null, or recover from a child failure.
    @Test
    public void testHandleOutcome() throws Exception {
        assertEquals("42", Task.completed(42).handle((value, failure) -> {
            assertNull(failure);
            return String.valueOf(value);
        }).run());
        assertEquals("empty", Task.completed(null).handle((value, failure) -> {
            assertNull(value);
            assertNull(failure);
            return "empty";
        }).run());
        assertNull(Task.completed(42).handle((value, failure) -> null).run());

        for (Throwable cause : List.of(new IOException(), new AssertionError(), new CancellationException())) {
            assertEquals("recovered", Task.failed(cause).handle((value, failure) -> {
                assertNull(value);
                assertSame(cause, failure);
                return "recovered";
            }).run());
        }
    }

    /// A throwing handler determines the failure and is never called again with its own exception.
    @Test
    public void testHandleFailure() {
        IOException cause = new IOException("Source failed");
        IOException callbackFailure = new IOException("Handler failed");
        for (Task<Integer> source : List.of(Task.completed(42), Task.<Integer>failed(cause))) {
            AtomicInteger calls = new AtomicInteger();
            Task<?> handled = source.handle((value, failure) -> {
                calls.incrementAndGet();
                throw callbackFailure;
            });
            assertSame(callbackFailure, assertThrows(IOException.class, handled::run));
            assertEquals(1, calls.get());
        }
    }

    /// A handler cannot recover from root cancellation, and a pre-cancelled root skips the handler.
    @Test
    public void testHandleRootCancellation() {
        Task<?> skipped = Task.completed(1).handle((value, failure) -> fail("Unexpected handler"));
        skipped.cancel();
        assertThrows(CancellationException.class, skipped::run);

        Task<Integer> source = Task.completed(1);
        Task<Integer> root = source.handle((value, failure) -> 2);
        root.addTaskListener(new TaskListener() {
            /// Cancels the whole tree while the source is running.
            @Override
            public void onTaskStarted(Task<?> task, TaskStage.@Nullable Scope scope) {
                if (task == source)
                    root.cancel();
            }
        });
        assertThrows(CancellationException.class, root::run);
        assertTrue(source.isCancelled());
        assertTrue(root.isCancelled());
    }

    /// Wrapping a failed task preserves the original throwable without reporting an uncaught failure.
    @Test
    public void testWrapResultPreservesFailure() {
        AtomicReference<@Nullable Throwable> uncaught = new AtomicReference<>();
        Thread.@Nullable UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        try {
            Thread.setDefaultUncaughtExceptionHandler((thread, failure) -> uncaught.set(failure));
            for (Throwable source : List.of(new IOException(), new AssertionError(), new CancellationException(), new Throwable())) {
                Task<Result<Object>> recovered = Task.failed(source).wrapResult();
                assertTrue(recovered.test());
                assertSame(source, recovered.resultNow().getException());
                assertNull(recovered.exceptionNowOrNull());
                assertNull(uncaught.get());
            }
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous);
        }
    }
}
