// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.update;

import org.jackhuang.hmcl.addon.LocalAddonFile;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskListener;
import org.jackhuang.hmcl.task.TaskStage;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Verifies which tasks of an addon update are displayed as separate progress rows.
@NotNullByDefault
final class AddonUpdateTaskRowsTest {

    /// A check displays one row per addon and none for the task that groups them.
    @Test
    void showsOnlyAddonsWhileChecking() {
        assertEquals(List.of("example"),
                shownTasks(new AddonCheckUpdatesTask(new DownloadProvider(), "1.21.1", List.of(new ExampleAddon()))));
    }

    /// An update displays no row for the task that groups the downloads.
    @Test
    void hidesGroupingTaskWhileUpdating() {
        assertEquals(List.of(), shownTasks(new AddonUpdateTask(new DownloadProvider(), Path.of("mods"), List.of())));
    }

    /// Runs the task and returns the names of the tasks that are displayed as separate items.
    private static @Unmodifiable List<String> shownTasks(Task<?> root) {
        List<String> names = new CopyOnWriteArrayList<>();
        root.addTaskListener(new TaskListener() {
            /// Records the name of each displayed task.
            @Override
            public void onTaskStarted(Task<?> task, TaskStage.@Nullable Scope scope) {
                if (task.getSignificance().shouldShow())
                    names.add(task.getName() == null ? task.getClass().getSimpleName() : task.getName().text());
            }
        });
        assertTrue(root.test());
        return List.copyOf(names);
    }

    /// An addon without update restrictions, whose check finishes without any request.
    @NotNullByDefault
    private static final class ExampleAddon extends LocalAddonFile<ExampleAddon> {
        /// Returns a path that is never read.
        @Override
        public Path getFile() {
            return Path.of("example.jar");
        }

        /// Returns the name displayed for this addon.
        @Override
        public String getFileName() {
            return "example";
        }

        /// Does nothing because no file exists.
        @Override
        public void markDisabled() {
        }

        /// Does nothing because no file exists.
        @Override
        public void setOld(boolean old) {
        }

        /// Returns `false` because there are no old files.
        @Override
        public boolean keepOldFiles() {
            return false;
        }

        /// Does nothing because no file exists.
        @Override
        public void delete() {
        }
    }
}
