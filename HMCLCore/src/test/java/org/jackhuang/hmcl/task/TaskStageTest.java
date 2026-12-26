// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.jackhuang.hmcl.download.InstallStage;
import org.jackhuang.hmcl.game.GameComponentType;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

import static org.junit.jupiter.api.Assertions.*;

/// Verifies stage identity, grouping hints and progress attribution.
@NotNullByDefault
final class TaskStageTest {
    /// A hint and a task can identify the same stage independently by component type and exact version.
    @Test
    void componentIdentity() {
        TaskStage stage = new InstallStage.Component(GameComponentType.FORGE, "build:1");
        assertEquals(stage, new InstallStage.Component(GameComponentType.FORGE, "build:1"));
        assertNotEquals(stage, new InstallStage.Component(GameComponentType.FORGE, "build:2"));
        assertNotEquals(stage, new InstallStage.Component(GameComponentType.FABRIC, "build:1"));
        assertNotEquals(stage, new TaskStage.Simple("hmcl.install.forge"));
    }

    /// Neither a caller nor a listener can change a declared grouping or row order.
    @Test
    void snapshotsHintsAndGroups() {
        var grouped = new ArrayList<TaskStage>(List.of(InstallStage.LIBRARIES, InstallStage.ASSETS));
        TaskStage.Hint download = new TaskStage.Hint(InstallStage.MODPACK_DOWNLOAD, grouped);
        var hints = new ArrayList<>(List.of(new TaskStage.Hint(InstallStage.MODPACK), download));
        Task<Integer> task = Task.completed(7).withStageHints(hints);
        grouped.clear();
        hints.clear();

        assertEquals(List.of(new TaskStage.Hint(InstallStage.MODPACK), download), task.getStageHints());
        assertEquals(List.of(InstallStage.LIBRARIES, InstallStage.ASSETS), download.groupedStages());
        assertThrows(UnsupportedOperationException.class, task.getStageHints()::clear);
        assertThrows(UnsupportedOperationException.class, download.groupedStages()::clear);
        assertTrue(task.test());
        assertEquals(7, task.resultNow());
        assertNull(task.getStage());
    }

    /// Only positive totals and completions in a stage produce notifications.
    @Test
    void reportsStageDeltas() {
        Task<?> staged = new Task<@Nullable Void>() {
            /// Announces work in two batches with an empty batch between them.
            @Override
            public @Nullable Void execute(TaskExecutionContext context) {
                context.addStageItems(2);
                context.completeStageItem();
                context.addStageItems(0);
                context.addStageItems(3);
                context.completeStageItem();
                return null;
            }
        }.withStage(InstallStage.LIBRARIES);
        Task<?> unstaged = new Task<@Nullable Void>() {
            /// Unstaged reports are ignored, but invalid counts are still rejected.
            @Override
            public @Nullable Void execute(TaskExecutionContext context) {
                context.addStageItems(10);
                context.completeStageItem();
                assertThrows(IllegalArgumentException.class, () -> context.addStageItems(-1));
                return null;
            }
        };
        /// An increment attributed to a stage.
        ///
        /// @param stage the credited stage
        /// @param completed the increase in completed items
        /// @param total the increase in total items
        record Delta(TaskStage stage, int completed, int total) {}
        var deltas = new ConcurrentLinkedQueue<Delta>();
        Task<?> root = Task.allOf(staged, unstaged).addTaskListener(new TaskListener() {
            /// Records each notification in delivery order.
            @Override
            public void onStageProgress(TaskStage.Scope scope, int completedDelta, int totalDelta) {
                deltas.add(new Delta(scope.stage(), completedDelta, totalDelta));
            }
        });
        assertTrue(root.test());
        assertEquals(List.of(new Delta(InstallStage.LIBRARIES, 0, 2),
                new Delta(InstallStage.LIBRARIES, 1, 0),
                new Delta(InstallStage.LIBRARIES, 0, 3),
                new Delta(InstallStage.LIBRARIES, 1, 0)), List.copyOf(deltas));
    }

    /// Only successful items report progress, and a nested stage takes precedence over its parent.
    @Test
    void countsItemsInNearestStage() {
        Task<Integer> item = Task.completed(42).withCounter();
        Task<Integer> failed = Task.<Integer>failed(new IOException()).withCounter();
        Task<?> root = Task.allOf(item, failed)
                .withStage(InstallStage.ASSETS)
                .withStageHints(InstallStage.ASSETS, InstallStage.LIBRARIES)
                .withStage(InstallStage.MODPACK);
        var completed = new ConcurrentLinkedQueue<TaskStage>();
        root.addTaskListener(new TaskListener() {
            /// Records the stage credited for each completed item.
            @Override
            public void onStageProgress(TaskStage.Scope scope, int completedDelta, int totalDelta) {
                for (int i = 0; i < completedDelta; i++)
                    completed.add(scope.stage());
            }
        });

        assertFalse(root.test());
        assertInstanceOf(IOException.class, root.exceptionNow());
        assertEquals(List.of(InstallStage.ASSETS), List.copyOf(completed));
        assertEquals(42, item.resultNow());
        assertNull(item.getStage());
        assertEquals(InstallStage.MODPACK, root.getStage());
    }

    /// A task owns its declared stage from the running notification onward. Children on other
    /// workers inherit it, even when an enclosing task uses the same identifier.
    @Test
    void stagesBelongToTasksAcrossWorkerPools() {
        TaskStage download = new TaskStage.Simple("download");
        Task<Integer> leaf = Task.supplyAsync(Schedulers.io(), () -> 1);
        Task<Integer> nested = task(null, download, context -> {
            context.addStageItems(2);
            IOException failure = new IOException("Download failed");
            assertSame(failure, assertThrows(IOException.class, () -> context.run(Task.failed(failure).withCounter())));
            return context.run(leaf.withCounter());
        });
        Task<Integer> sibling = Task.completed(7);
        Task<Integer> outer = task(context -> {
            context.run(nested);
            return context.run(sibling);
        }).withStage(download);
        Task<Integer> root = task(context -> {
            context.addStageItems(1);
            context.completeStageItem();
            return context.run(outer);
        });
        List<StageProgress> progress = new ArrayList<>();
        StageEvents events = new StageEvents() {
            /// Records the effective stage and both increments in dispatch order.
            @Override
            public void onStageProgress(TaskStage.Scope scope, int completedDelta, int totalDelta) {
                progress.add(new StageProgress(scope, completedDelta, totalDelta));
            }
        };

        root.addTaskListener(events);
        assertTrue(root.test());
        assertEquals(7, root.resultNow());
        assertEquals(2, events.started.size());
        TaskStage.Scope first = events.started.get(0);
        TaskStage.Scope second = events.started.get(1);
        assertSame(outer, first.task());
        assertSame(nested, second.task());
        assertEquals(download, first.stage());
        assertEquals(download, second.stage());
        assertNull(first.parent());
        assertSame(first, second.parent());
        assertSame(first, events.running.get(outer));
        assertSame(second, events.running.get(nested));
        assertSame(second, events.running.get(leaf));
        assertSame(first, events.running.get(sibling));
        assertTrue(events.running.containsKey(root));
        assertNull(events.running.get(root));
        assertEquals(List.of(new StageProgress(second, 0, 2), new StageProgress(second, 1, 0)), progress);
        assertEquals(List.of(second, first), events.finished);
        assertEquals(Arrays.asList(null, null), events.failures);
    }

    /// A recovered child failure or rejected submission closes its own stage and lets the parent succeed.
    @Test
    void recoversFromFailedStages() {
        IOException exception = new IOException("Download failed");
        RejectedExecutionException rejection = new RejectedExecutionException("Worker unavailable");
        Task<?> failed = Task.failed(exception).withStage(new TaskStage.Simple("checked"));
        Task<?> rejected = task(command -> {
            throw rejection;
        }, new TaskStage.Simple("rejected"), context -> fail("Unexpected execution"));
        Task<Integer> root = task(null, new TaskStage.Simple("outer"), context -> {
            assertSame(exception, assertThrows(IOException.class, () -> context.run(failed)));
            assertSame(rejection, assertThrows(RejectedExecutionException.class, () -> context.run(rejected)));
            return 42;
        });

        StageEvents events = new StageEvents();
        root.addTaskListener(events);
        assertTrue(root.test());
        assertEquals(42, root.resultNow());
        assertEquals(List.of(root, failed, rejected), events.started.stream().map(TaskStage.Scope::task).toList());
        assertFalse(events.running.containsKey(rejected));
        assertEquals(List.of(events.started.get(1), events.started.get(2), events.started.get(0)), events.finished);
        assertEquals(Arrays.asList(exception, rejection, null), events.failures);
    }

    /// A root cancelled before dispatch still reports the start and cancellation of its stage.
    @Test
    void closesStageOfPreCancelledRoot() {
        StageEvents events = new StageEvents();
        Task<?> root = task(null, new TaskStage.Simple("cancelled"), context -> fail("Unexpected execution"));
        root.addTaskListener(events);
        root.cancel();
        CancellationException failure = assertThrows(CancellationException.class, root::run);
        assertEquals(1, events.started.size());
        assertSame(root, events.started.get(0).task());
        assertTrue(events.running.isEmpty());
        assertEquals(List.of(new TaskCompletion(root, events.started.get(0), failure)), events.completions);
        assertEquals(events.started, events.finished);
        assertEquals(List.of(failure), events.failures);
    }

    /// Fresh decorators can stage and count a completed result after its executor has shut down.
    @Test
    void decoratesCompletedSourceAfterExecutorShutdown() throws Exception {
        ExecutorService original = Executors.newSingleThreadExecutor();
        Task<Integer> source = task(original, new TaskStage.Simple("original"), context -> 42);
        try {
            assertEquals(42, source.run());
        } finally {
            original.shutdownNow();
        }

        Task<Integer> counted = source.withCounter();
        Task<Integer> staged = counted.withStage(new TaskStage.Simple("current"));
        Task<Integer> parent = task(Runnable::run, null, context -> context.run(staged));
        List<StageProgress> progress = new ArrayList<>();
        StageEvents events = new StageEvents() {
            /// Records counted items in the new stage.
            @Override
            public void onStageProgress(TaskStage.Scope scope, int completedDelta, int totalDelta) {
                progress.add(new StageProgress(scope, completedDelta, totalDelta));
            }
        };
        assertEquals(42, parent.addTaskListener(events).run());
        assertEquals(List.of(staged), events.started.stream().map(TaskStage.Scope::task).toList());
        assertEquals(events.started, events.finished);
        assertEquals(List.of(new StageProgress(events.started.get(0), 1, 0)), progress);
    }

    /// Cancelling a decorator before dispatch leaves its source available for a later submission.
    @Test
    void preCancelledDecoratorLeavesSourceUnsubmitted() throws Exception {
        Task<Integer> source = Task.completed(42);
        Task<Integer> root = source.withCounter();
        root.cancel();

        assertThrows(CancellationException.class, root::run);
        assertEquals(Task.State.NEW, source.getState());
        assertEquals(42, source.run());
    }

    /// Hints declared during execution follow root hints and precede the staged task they describe.
    @Test
    void announcesNestedHintsWhenDispatched() {
        TaskStage.Hint check = new TaskStage.Hint(new TaskStage.Simple("check"));
        TaskStage.Hint install = new TaskStage.Hint(new TaskStage.Simple("install"), List.of(new TaskStage.Simple("download")));
        TaskStage.Hint runtime = new TaskStage.Hint(new TaskStage.Simple("runtime"));
        Task<Integer> root = task(context ->
                context.run(Task.completed(42).withStage(runtime.stage()).withStageHints(runtime)))
                .withStageHints(check, install);
        List<TaskStage.Hint> declarations = new ArrayList<>();
        List<TaskStage.Hint> atStageStart = new ArrayList<>();
        root.addTaskListener(new TaskListener() {
            /// Preserves declaration order across callbacks.
            @Override
            public void onStagesDeclared(@Unmodifiable List<TaskStage.Hint> hints) {
                declarations.addAll(hints);
            }

            /// Records which declarations are already visible at stage entry.
            @Override
            public void onStageStarted(TaskStage.Scope scope) {
                atStageStart.addAll(declarations);
            }
        });
        assertTrue(root.test());
        assertEquals(List.of(check, install, runtime), declarations);
        assertEquals(declarations, atStageStart);
    }

    /// One incremental progress notification for an executing stage.
    ///
    /// @param scope the stage scope receiving the update
    /// @param completedDelta the increase in completed items
    /// @param totalDelta the increase in total items
    @NotNullByDefault
    private record StageProgress(TaskStage.Scope scope, int completedDelta, int totalDelta) {}

    /// The task, effective stage and outcome delivered together at completion.
    ///
    /// @param task the completed task
    /// @param scope the effective stage scope, or `null` outside a stage
    /// @param failure the recorded failure, or `null` on success
    @NotNullByDefault
    private record TaskCompletion(Task<?> task, TaskStage.@Nullable Scope scope, @Nullable Throwable failure) {}

    /// Records stage events from tests that dispatch one child at a time.
    @NotNullByDefault
    private static class StageEvents extends TaskListener {
        /// The effective stage reported when each task body starts.
        private final Map<Task<?>, TaskStage.@Nullable Scope> running = new HashMap<>();

        /// Task outcomes in completion order, including failures before body entry.
        private final List<TaskCompletion> completions = new ArrayList<>();

        /// Stages in dispatch order.
        private final List<TaskStage.Scope> started = new ArrayList<>();

        /// Stages in completion order.
        private final List<TaskStage.Scope> finished = new ArrayList<>();

        /// Outcomes in completion order, with null denoting success.
        private final List<@Nullable Throwable> failures = new ArrayList<>();

        /// Records the stage associated with the task's running body.
        @Override
        public void onTaskStarted(Task<?> task, TaskStage.@Nullable Scope scope) {
            running.put(task, scope);
        }

        /// Records the terminal notification and the original failure.
        @Override
        public void onTaskFinished(Task<?> task, TaskStage.@Nullable Scope scope, @Nullable Throwable failure) {
            completions.add(new TaskCompletion(task, scope, failure));
        }

        /// Records the identity of the new stage.
        @Override
        public void onStageStarted(TaskStage.Scope scope) {
            started.add(scope);
        }

        /// Records the stage identity and cause from the terminal notification.
        @Override
        public void onStageFinished(TaskStage.Scope scope, @Nullable Throwable failure) {
            finished.add(scope);
            failures.add(failure);
        }
    }

    /// Creates a task inheriting its executor and stage.
    private static <T extends @Nullable Object> Task<T> task(Body<T> body) {
        return task(null, null, body);
    }

    /// Creates a task declaring the given stage, or inheriting its parent's when null.
    private static <T extends @Nullable Object> Task<T> task(@Nullable Executor executor, @Nullable TaskStage stage, Body<T> body) {
        return new Task<>() {
            /// Returns the test task's stage declaration.
            @Override
            public @Nullable TaskStage getStage() {
                return stage;
            }

            /// Returns the test task's executor preference.
            @Override
            protected @Nullable Executor getExecutor() {
                return executor;
            }

            /// Invokes the test body on the selected worker.
            @Override
            public T execute(TaskExecutionContext context) throws Exception {
                return body.execute(context);
            }
        };
    }

    /// A checked operation performed in a task's context.
    @FunctionalInterface
    @NotNullByDefault
    private interface Body<T extends @Nullable Object> {
        /// Returns the test task's result.
        T execute(TaskExecutionContext context) throws Exception;
    }
}
