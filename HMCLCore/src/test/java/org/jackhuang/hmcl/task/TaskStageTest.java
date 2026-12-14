// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.jackhuang.hmcl.download.InstallStage;
import org.jackhuang.hmcl.game.GameComponentType;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;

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
}
