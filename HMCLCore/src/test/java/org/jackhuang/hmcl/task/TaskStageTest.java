// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.jackhuang.hmcl.download.InstallStages;
import org.jackhuang.hmcl.game.GameComponentType;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/// Verifies stage identity, grouping hints and progress attribution.
@NotNullByDefault
final class TaskStageTest {
    /// A component's patch ID and exact version determine the stage used by both hints and tasks.
    @Test
    void componentIdentity() {
        for (GameComponentType type : GameComponentType.ALL) {
            TaskStage stage = InstallStages.component(type, "build:1");
            assertEquals(new TaskStage("hmcl.install." + type.getPatchId(), "build:1"), stage);
            assertSame(type, InstallStages.componentType(stage));
            assertNotEquals(InstallStages.component(type, "build:2"), stage);
        }
        assertNull(InstallStages.componentType(InstallStages.ASSETS));
        assertNull(InstallStages.componentType(InstallStages.MODPACK_DOWNLOAD));
        assertNotEquals(new TaskStage("a:b"), new TaskStage("a", "b"));
    }

    /// Neither a caller nor a listener can change a declared grouping or row order.
    @Test
    void snapshotsHintsAndGroups() {
        var grouped = new ArrayList<>(List.of(InstallStages.LIBRARIES, InstallStages.ASSETS));
        TaskStage.Hint download = new TaskStage.Hint(InstallStages.MODPACK_DOWNLOAD, grouped);
        var hints = new ArrayList<>(List.of(new TaskStage.Hint(InstallStages.MODPACK), download));
        Task<Integer> task = Task.completed(7).withStageHints(hints);
        grouped.clear();
        hints.clear();

        assertEquals(List.of(new TaskStage.Hint(InstallStages.MODPACK), download), task.getStageHints());
        assertEquals(List.of(InstallStages.LIBRARIES, InstallStages.ASSETS), download.groupedStages());
        assertThrows(UnsupportedOperationException.class, task.getStageHints()::clear);
        assertThrows(UnsupportedOperationException.class, download.groupedStages()::clear);
        assertTrue(task.test());
        assertEquals(7, task.getResult());
        assertNull(task.getStage());
    }

    /// Only successful items report progress, and a nested stage takes precedence over its parent.
    @Test
    void countsItemsInNearestStage() {
        Task<Integer> item = Task.completed(42).withCounter();
        Task<Integer> failed = Task.<Integer>failed(new IOException()).withCounter();
        Task<?> root = Task.allOf(item, failed)
                .withStage(InstallStages.ASSETS)
                .withStageHints(InstallStages.ASSETS, InstallStages.LIBRARIES)
                .withStage(InstallStages.MODPACK);
        AtomicInteger updates = new AtomicInteger();
        TaskExecutor executor = root.executor(new TaskListener() {
            /// Checks the stage visible at the time of the notification.
            @Override
            public void onPropertiesUpdate(Task<?> task) {
                assertSame(item, task);
                assertEquals(InstallStages.ASSETS, task.getInheritedStage());
                updates.incrementAndGet();
            }
        });

        assertFalse(executor.test());
        assertInstanceOf(IOException.class, executor.getException());
        assertEquals(1, updates.get());
        assertEquals(42, item.getResult());
        assertNull(item.getStage());
        assertEquals(InstallStages.ASSETS, failed.getInheritedStage());
        assertEquals(InstallStages.MODPACK, root.getInheritedStage());
    }
}
