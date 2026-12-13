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

/// Runs a modpack update with an instance-directory backup and rollback on failure.
@NotNullByDefault
public class ModpackUpdateTask extends Task<@Nullable Void> {

    /// Reports whether an update task has begun mutating the target instance on disk.
    public interface TrackedUpdate {
        /// Returns `true` once this task has reserved the target instance and started mutating it.
        boolean hasModifiedInstance();
    }

    /// The fixed pre-update instance snapshot.
    private final DefaultGameInstance instance;

    /// The task that applies the modpack update after the backup is created.
    private final Task<?> updateTask;

    /// A randomly named backup directory that was unused when this task was created.
    private final Path backupFolder;

    /// Whether the pre-update backup directory was created and still requires rollback on failure.
    private boolean backupCreated;

    /// Whether rollback or backup cleanup has already run for a failure.
    private boolean rolledBack;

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

    /// Copies the instance directory into the backup directory, runs the update task,
    /// and restores the backup if the update fails after modifying the instance.
    @Override
    public @Nullable Void execute(TaskExecutionContext context) throws Exception {
        DefaultGameRepository repository = instance.getRepository();
        @Nullable DefaultGameInstance current = repository.getSnapshot().findInstance(instance.getId());
        if (current == null) {
            throw new IllegalStateException("Game instance no longer exists: " + instance.getId());
        }
        if (current != instance) {
            throw new IllegalStateException("Game instance has changed: " + instance.getId());
        }

        FileUtils.copyDirectory(instance.getInstanceRoot(), backupFolder);
        backupCreated = true;
        if (context.isCancelled()) {
            rolledBack = true;
            FileUtils.deleteDirectoryQuietly(backupFolder);
            context.checkCancellation();
        }
        try {
            context.run(updateTask);
            // Keep backup game version for further repair.
            return null;
        } catch (Throwable failure) {
            try {
                rollback();
            } catch (Throwable restoreFailure) {
                if (restoreFailure instanceof Error) {
                    if (restoreFailure != failure) {
                        restoreFailure.addSuppressed(failure);
                    }
                    throw restoreFailure;
                }
                IOException wrapped = new IOException(
                        "Failed to restore modpack backup from " + backupFolder, restoreFailure);
                if (failure != restoreFailure) {
                    wrapped.addSuppressed(failure);
                }
                throw wrapped;
            }
            throw failure;
        }
    }

    /// Restores the backup if cancellation occurred after [#execute(TaskExecutionContext)] returned.
    @Override
    protected void onFinished(@Nullable Throwable failure) throws IOException {
        if (failure == null || !backupCreated || rolledBack) {
            return;
        }
        try {
            rollback();
        } catch (IOException restoreFailure) {
            throw new IOException(
                    "Failed to restore modpack backup from " + backupFolder, restoreFailure);
        }
    }

    /// Removes the unused backup or restores it to the original instance root, isolating thread interruption.
    private void rollback() throws IOException {
        rolledBack = true;
        if (updateTask.getState() == State.SUCCEEDED) {
            // The update already published successfully; retain the backup instead of reverting it.
            return;
        }
        boolean modified = updateTask instanceof TrackedUpdate tracked
                ? tracked.hasModifiedInstance()
                : updateTask.getState() != State.NEW;
        if (!modified) {
            FileUtils.deleteDirectoryQuietly(backupFolder);
            return;
        }
        DefaultGameRepository repository = instance.getRepository();
        boolean interrupted = Thread.interrupted();
        try {
            if (repository.getLayout() != instance.getLayout()) {
                throw new IOException("Game directory has changed before restoring backup: " + instance.getId());
            }
            // Restore backup
            if (!repository.removeInstanceFromDisk(instance.getId())) {
                throw new IOException("Failed to remove instance before restoring backup: " + instance.getId());
            }

            FileUtils.copyDirectory(backupFolder, instance.getInstanceRoot());
            repository.refresh();
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
