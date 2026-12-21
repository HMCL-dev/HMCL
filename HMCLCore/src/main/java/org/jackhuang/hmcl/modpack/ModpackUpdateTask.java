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

    /// A randomly named backup directory that was unused when this task was created.
    private final Path backupFolder;

    /// Creates an update task that backs up and restores a registered instance as one operation.
    ///
    /// @param instance   the registered instance to update
    /// @param updateTask the task that performs the update
    public ModpackUpdateTask(DefaultGameInstance instance, Task<?> updateTask) {
        this.instance = instance;
        this.updateTask = updateTask;

        Path backup = instance.getLayout().getBaseDirectory().resolve("backup");
        while (true) {
            int num = (int) (Math.random() * 10000000);
            Path candidate = backup.resolve(instance.getId() + "-" + num);
            if (!Files.exists(candidate)) {
                backupFolder = candidate;
                break;
            }
        }
    }

    /// Copies the current instance directory, then runs the update. If a builder-based installer
    /// cannot reserve the target, its untouched directory is left in place. Otherwise a failed
    /// update triggers restoration, with any restoration failure suppressed on the update failure.
    @Override
    public @Nullable Void execute(TaskExecutionContext context) throws Exception {
        if (instance.getRepository().getSnapshot().findInstance(instance.getId()) != instance)
            throw new IllegalStateException("Game instance has changed: " + instance.getId());
        FileUtils.copyDirectory(instance.getInstanceRoot(), backupFolder);
        context.checkCancellation();
        try {
            context.run(updateTask);
            // Keep backup game version for further repair.
            return null;
        } catch (Throwable failure) {
            if (updateTask instanceof ModpackGameInstallTask install && !install.hasInstallationStarted())
                throw failure;
            try {
                if (!instance.getRepository().removeInstanceFromDisk(instance.getId())) {
                    throw new IOException("Failed to remove instance before restoring backup: " + instance.getId());
                }
                FileUtils.copyDirectory(backupFolder, instance.getInstanceRoot());
                instance.getRepository().refresh();
            } catch (Exception rollbackFailure) {
                failure.addSuppressed(rollbackFailure);
            }
            throw failure;
        }
    }
}
