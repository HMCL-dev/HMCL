// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;

import static org.junit.jupiter.api.Assertions.*;

/// Verifies the legacy task hooks while their callers migrate to execution contexts.
@NotNullByDefault
final class TaskCompatibilityTest {
    /// Each hook can select the next batch and read results from the preceding batch.
    @Test
    void runsDynamicallySelectedChildrenInOrder() throws Exception {
        List<String> calls = new ArrayList<>();
        List<Task<?>> before = new ArrayList<>();
        List<Task<?>> after = new ArrayList<>();

        /// Forwards a child result and refines it after the child completes.
        @NotNullByDefault
        class Pipeline extends Task<String> {
            /// {@inheritDoc}
            @Override
            public boolean doPreExecute() {
                return true;
            }

            /// {@inheritDoc}
            @Override
            public void preExecute() {
                calls.add("pre");
                before.add(Task.runAsync(() -> calls.add("before")));
            }

            /// {@inheritDoc}
            @Override
            public List<Task<?>> getDependents() {
                calls.add("dependents");
                return before;
            }

            /// {@inheritDoc}
            @Override
            public void execute() {
                assertTrue(isDependentsSucceeded());
                calls.add("execute");
                after.add(Task.supplyAsync(() -> {
                    calls.add("after");
                    return "child";
                }).storeTo(this::setResult));
            }

            /// {@inheritDoc}
            @Override
            public List<Task<?>> getDependencies() {
                calls.add("dependencies");
                return after;
            }

            /// {@inheritDoc}
            @Override
            public boolean doPostExecute() {
                return true;
            }

            /// {@inheritDoc}
            @Override
            public void postExecute() {
                assertTrue(isDependenciesSucceeded());
                calls.add("post");
                setResult(getResult() + " result");
            }
        }

        Task<String> task = new Pipeline();
        assertEquals("child result", task.run());
        assertEquals("child result", task.resultNow());
        assertEquals(List.of("pre", "dependents", "before", "execute", "dependencies", "after", "post"), calls);
    }

    /// Legacy result consumers see each provisional write without an extra notification at publication.
    @Test
    void forwardsProvisionalResults() throws Exception {
        List<@Nullable Integer> values = new ArrayList<>();
        Task<Integer> task = new Task<Integer>() {
            /// Supplies an intermediate value before finalizing the result.
            @Override
            public void execute() {
                setResult(1);
                setResult(2);
            }
        }.storeTo(values::add);

        assertEquals(2, task.run());
        assertEquals(3, values.size());
        assertNull(values.get(0));
        assertEquals(List.of(1, 2), values.subList(1, 3));
    }

    /// A required predecessor stops the body. An optional one exposes its failure for recovery.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void handlesPredecessorFailure(boolean required) throws Exception {
        IOException failure = new IOException();

        /// Recovers from a failed lookup when permitted.
        @NotNullByDefault
        class Lookup extends Task<String> {
            /// {@inheritDoc}
            @Override
            public @Unmodifiable List<Task<?>> getDependents() {
                return List.of(Task.failed(failure));
            }

            /// {@inheritDoc}
            @Override
            public boolean isRelyingOnDependents() {
                return required;
            }

            /// {@inheritDoc}
            @Override
            public void execute() {
                assertFalse(required);
                assertFalse(isDependentsSucceeded());
                assertSame(failure, getException());
                setResult("fallback");
            }
        }

        Task<String> task = new Lookup();
        if (required)
            assertSame(failure, assertThrows(IOException.class, task::run));
        else
            assertEquals("fallback", task.run());
    }

    /// Post-execution sees a failed batch even when its failure must be propagated.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void runsPostHookAfterSuccessorFailure(boolean required) throws Exception {
        IOException failure = new IOException();
        List<Boolean> outcomes = new ArrayList<>();

        /// Records the result of the second batch during cleanup.
        @NotNullByDefault
        class Cleanup extends Task<@Nullable Void> {
            /// {@inheritDoc}
            @Override
            public void execute() {
            }

            /// {@inheritDoc}
            @Override
            public @Unmodifiable List<Task<?>> getDependencies() {
                return List.of(Task.failed(failure));
            }

            /// {@inheritDoc}
            @Override
            public boolean isRelyingOnDependencies() {
                return required;
            }

            /// {@inheritDoc}
            @Override
            public boolean doPostExecute() {
                return true;
            }

            /// {@inheritDoc}
            @Override
            public void postExecute() {
                outcomes.add(isDependenciesSucceeded());
            }
        }

        Task<?> task = new Cleanup();
        if (required)
            assertSame(failure, assertThrows(IOException.class, task::run));
        else
            assertNull(task.run());
        assertEquals(List.of(false), outcomes);
    }

    /// A legacy child reports to its enclosing stage and can see cancellation before its state is final.
    @Test
    void propagatesProgressAndCancellationAcrossTheBridge() {
        List<Boolean> cleanup = new ArrayList<>();
        Task<?> skipped = Task.runAsync(() -> fail("Cancelled successor ran"));
        Task<?> child = new Task<@Nullable Void>() {
            /// Reports one item and checks the cancellation requested by the progress listener.
            @Override
            public void execute() {
                addStageItems(2);
                completeStageItem();
                updateProgress(1, 2);
                assertTrue(isExecutionCancelled());
                assertFalse(isCancelled());
            }

            /// {@inheritDoc}
            @Override
            public @Unmodifiable List<Task<?>> getDependencies() {
                return List.of(skipped);
            }

            /// {@inheritDoc}
            @Override
            public boolean doPostExecute() {
                return true;
            }

            /// Records whether the second batch ran successfully.
            @Override
            public void postExecute() {
                cleanup.add(isDependenciesSucceeded());
            }
        };
        TaskStage stage = new TaskStage.Simple("install");
        Task<?> root = child.withStage(stage);
        List<TaskStage> stages = new ArrayList<>();
        root.addTaskListener(new TaskListener() {
            /// Records the stage for both the announced total and the completed item.
            @Override
            public void onStageProgress(TaskStage.Scope scope, int completedDelta, int totalDelta) {
                stages.add(scope.stage());
            }

            /// Requests cancellation while the old body is still running.
            @Override
            public void onTaskProgress(Task<?> task, double fraction) {
                if (task == child && fraction == 0.5)
                    root.cancel();
            }
        });

        assertThrows(CancellationException.class, root::run);
        assertTrue(child.isCancelled());
        assertEquals(Task.State.NEW, skipped.getState());
        assertEquals(List.of(stage, stage), stages);
        assertEquals(List.of(false), cleanup);
    }

    /// Cancellation before dispatch still notifies cleanup exactly once with the recorded failure.
    @Test
    void notifiesCleanupWhenCancelledBeforeSubmission() {
        List<@Nullable Exception> failures = new ArrayList<>();
        Task<?> task = Task.runAsync(() -> fail("Cancelled task ran"));
        task.onDone().register(event -> failures.add(event.isFailed() ? event.getTask().getException() : null));
        task.cancel();
        CancellationException cancellation = assertThrows(CancellationException.class, task::run);
        assertSame(cancellation, assertThrows(CancellationException.class, task::run));
        assertEquals(List.of(cancellation), failures);
    }
}
