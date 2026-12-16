// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.jackhuang.hmcl.download.InstallStage;
import org.jackhuang.hmcl.game.GameComponentType;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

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
        assertEquals(7, task.getResult());
        assertNull(task.getStage());
    }

    /// Totals and completions accumulate only within the nearest stage.
    @Test
    void reportsStageDeltas() {
        Task<?> staged = new Task<@Nullable Void>() {
            /// Announces work in two batches.
            @Override
            public void execute() {
                addStageItems(2);
                completeStageItem();
                addStageItems(3);
                completeStageItem();
            }
        }.withStage(InstallStage.LIBRARIES);
        Task<?> unstaged = new Task<@Nullable Void>() {
            /// Unstaged reports are ignored, but invalid counts are still rejected.
            @Override
            public void execute() {
                addStageItems(10);
                completeStageItem();
                assertThrows(IllegalArgumentException.class, () -> addStageItems(-1));
            }
        };
        AtomicInteger completed = new AtomicInteger();
        AtomicInteger total = new AtomicInteger();
        TaskExecutor executor = Task.allOf(staged, unstaged).executor(new TaskListener() {
            /// Accumulates reported increments independently of the display.
            @Override
            public void onStageProgress(TaskStage stage, int completedDelta, int totalDelta) {
                assertEquals(InstallStage.LIBRARIES, stage);
                completed.addAndGet(completedDelta);
                total.addAndGet(totalDelta);
            }
        });
        assertTrue(executor.test());
        assertEquals(2, completed.get());
        assertEquals(5, total.get());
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
        AtomicInteger updates = new AtomicInteger();
        TaskExecutor executor = root.executor(new TaskListener() {
            /// Checks the stage visible at the time of the notification.
            @Override
            public void onStageProgress(TaskStage stage, int completedDelta, int totalDelta) {
                assertEquals(InstallStage.ASSETS, stage);
                assertEquals(0, totalDelta);
                updates.addAndGet(completedDelta);
            }
        });

        assertFalse(executor.test());
        assertInstanceOf(IOException.class, executor.getException());
        assertEquals(1, updates.get());
        assertEquals(42, item.getResult());
        assertNull(item.getStage());
        assertEquals(InstallStage.ASSETS, failed.getInheritedStage());
        assertEquals(InstallStage.MODPACK, root.getInheritedStage());
    }
}
