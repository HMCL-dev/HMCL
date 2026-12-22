// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.modpack;

import org.jackhuang.hmcl.game.DefaultGameInstance;
import org.jackhuang.hmcl.game.DefaultGameRepository;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/// Backs up an instance before updating it and attempts rollback on failure in the original layout.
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

    /// Backs up the instance, runs the update task, and restores the backup on failure
    /// while preserving the original update failure if rollback also fails.
    @Override
    public @Nullable Void execute(TaskExecutionContext context) throws Exception {
        FileUtils.copyDirectory(instance.getInstanceRoot(), backupFolder);
        context.checkCancellation();
        try {
            context.run(updateTask);
            // A child can publish success before a completion listener cancels the tree.
            context.checkCancellation();
            // Keep backup game version for further repair.
            return null;
        } catch (Exception | Error failure) {
            try {
                restoreBackup();
            } catch (Exception | Error rollbackFailure) {
                if (rollbackFailure != failure)
                    failure.addSuppressed(rollbackFailure);
            }
            throw failure;
        }
    }

    /// Restores the backup if the original layout is still active.
    /// If the layout has changed, retains the backup and leaves the replacement layout untouched.
    ///
    /// @throws IOException if the existing instance cannot be removed or the backup cannot be copied back
    /// @throws IllegalStateException if another repository draft prevents removal
    private void restoreBackup() throws IOException {
        DefaultGameRepository repository = instance.getRepository();
        if (!repository.removeInstanceFromDisk(instance.getId(), instance.getLayout())) {
            // Preserve the update failure when rollback no longer owns the active directory.
            if (repository.getLayout() != instance.getLayout())
                return;
            throw new IOException("Failed to remove instance before restoring backup: " + instance.getId());
        }

        FileUtils.copyDirectory(backupFolder, instance.getInstanceRoot());
        if (repository.getLayout() == instance.getLayout())
            repository.refresh();
    }
}
