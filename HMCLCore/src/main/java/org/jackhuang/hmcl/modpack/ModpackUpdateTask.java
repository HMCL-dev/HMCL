// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.modpack;

import org.jackhuang.hmcl.game.DefaultGameInstance;
import org.jackhuang.hmcl.game.DefaultGameRepository;
import org.jackhuang.hmcl.game.DefaultGameRepositoryDraft;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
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
    /// @throws IllegalArgumentException if the installer targets a different instance
    /// @throws IllegalStateException if the installer is already submitted or assigned to another update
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
        if (updateTask instanceof ModpackInstaller<?> installer)
            installer.requestBackup(instance, backupFolder);
    }

    /// Runs the update with a backup. A [ModpackInstaller] creates its backup after reserving
    /// and validating the target. Other tasks are backed up before submission.
    /// If the update fails after writes may have started, attempts to restore the backup
    /// only while the original instance or the installer's own replacement is current.
    /// Any distinct rollback failure is suppressed on the update failure.
    ///
    /// @throws IllegalStateException if the instance is no longer current before backup
    @Override
    public @Nullable Void execute(TaskExecutionContext context) throws Exception {
        if (instance.getRepository().getSnapshot().findInstance(instance.getId()) != instance) {
            throw new IllegalStateException("Game instance has changed: " + instance.getId());
        }
        if (!(updateTask instanceof ModpackInstaller<?>)) {
            FileUtils.copyDirectoryPreservingLinks(instance.getInstanceRoot(), backupFolder);
            context.checkCancellation();
        }
        try {
            context.run(updateTask);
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

    /// Restores the backup directory and refreshes the repository.
    ///
    /// @throws IOException if the existing instance cannot be removed or the backup cannot be copied back
    /// @throws IllegalStateException if a replacement instance or an active draft prevents removal
    private void restoreBackup() throws IOException {
        DefaultGameRepository repository = instance.getRepository();
        @Nullable DefaultGameInstance target = updateTask instanceof ModpackInstaller<?> installer
                ? installer.rollbackTarget() : instance;
        if (target == null)
            return;
        ModpackInstaller.removeIfCurrent(target);

        // Removal releases its draft. Refuse to merge the backup into a newly claimed root.
        try (DefaultGameRepositoryDraft draft = repository.openDraft()) {
            Path root = instance.getInstanceRoot();
            if (draft.getBaseSnapshot().hasInstance(instance.getId())
                    || !root.equals(draft.getBaseSnapshot().getLayout().getInstanceRoot(instance.getId()))
                    || !Files.notExists(root, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("Game instance has changed: " + instance.getId());
            }
            FileUtils.copyDirectoryPreservingLinks(backupFolder, root);
        }
        repository.refresh();
    }
}
