// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.modpack;

import org.jackhuang.hmcl.game.DefaultGameInstance;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/// Runs a modpack update with an instance-directory backup and rollback on failure.
@NotNullByDefault
public class ModpackUpdateTask extends Task<@Nullable Void> {

    /// The fixed pre-update instance snapshot.
    private final DefaultGameInstance instance;

    /// The task that applies the modpack update after the backup is created.
    private final Task<?> updateTask;

    /// Creates an update task that backs up and restores a registered instance as one operation.
    ///
    /// @param instance   the registered instance to update
    /// @param updateTask the task that performs the update
    public ModpackUpdateTask(DefaultGameInstance instance, Task<?> updateTask) {
        this.instance = instance;
        this.updateTask = updateTask;
    }

    /// Copies the instance directory into the backup directory, runs the update task,
    /// and restores the backup if the update fails.
    @Override
    public @Nullable Void execute(TaskExecutionContext context) throws Exception {
        checkTarget();
        Path backup = Files.createDirectories(instance.getLayout().getBaseDirectory().resolve("backup"));
        Path backupFolder = Files.createTempDirectory(backup, instance.getId() + "-");
        try {
            FileUtils.copyDirectory(instance.getInstanceRoot(), backupFolder);
            context.checkCancellation();
            checkTarget();
        } catch (Throwable failure) {
            try {
                FileUtils.deleteDirectory(backupFolder);
            } catch (IOException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }

        try {
            context.run(updateTask);
            // Keep backup game version for further repair.
            return null;
        } catch (Throwable failure) {
            try {
                if (!instance.getRepository().removeInstanceFromDisk(instance.getId()))
                    throw new IOException("Failed to remove instance before restoring backup: " + instance.getId());
                FileUtils.copyDirectory(backupFolder, instance.getInstanceRoot());
                instance.getRepository().refresh();
            } catch (IOException | RuntimeException rollbackFailure) {
                rollbackFailure.addSuppressed(failure);
                throw rollbackFailure;
            }
            throw failure;
        }
    }

    /// Rejects an update queued for a removed or replaced instance before entering rollback scope.
    private void checkTarget() {
        if (instance.getRepository().getSnapshot().findInstance(instance.getId()) != instance)
            throw new IllegalStateException("Game instance has changed: " + instance.getId());
    }
}
