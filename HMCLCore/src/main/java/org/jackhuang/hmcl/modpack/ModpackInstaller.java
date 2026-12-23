// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.modpack;

import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.DefaultGameBuilder;
import org.jackhuang.hmcl.game.DefaultGameInstance;
import org.jackhuang.hmcl.game.DefaultGameRepository;
import org.jackhuang.hmcl.game.DefaultGameRepositoryDraft;
import org.jackhuang.hmcl.game.GameInstanceID;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;

/// Installs a modpack into a reserved instance and tracks which instance may be removed on failure.
///
/// @param <T> the installation result
@NotNullByDefault
public abstract class ModpackInstaller<T extends @Nullable Object> extends Task<T> {
    /// Supplies component and mod downloads.
    protected final DefaultDependencyManager dependencyManager;
    /// Repository containing the target instance.
    protected final DefaultGameRepository repository;
    /// Id reserved for this installation.
    protected final GameInstanceID instanceId;
    /// Existing instance to update, or `null` for a new installation.
    protected final @Nullable DefaultGameInstance updateTarget;
    /// Backup requested by an enclosing update task, or `null` for a standalone installer.
    private @Nullable Path backupFolder;
    /// Instance whose files may have changed, or `null` before an update starts or a new build commits.
    private @Nullable DefaultGameInstance installedInstance;

    /// Selects a new or existing instance without reserving it.
    ///
    /// @throws IllegalArgumentException if the update target belongs to a different repository or id
    protected ModpackInstaller(DefaultDependencyManager dependencyManager, GameInstanceID instanceId,
                               @Nullable DefaultGameInstance updateTarget) {
        this.dependencyManager = dependencyManager;
        this.repository = dependencyManager.getGameRepository();
        this.instanceId = instanceId;
        this.updateTarget = updateTarget;
        if (updateTarget != null) {
            dependencyManager.validateGameInstance(updateTarget);
            if (!updateTarget.getId().equals(instanceId))
                throw new IllegalArgumentException("Mismatched update target: " + instanceId);
        }
    }

    /// Requests a backup while the installer holds the target's draft, before the first write.
    final void requestBackup(DefaultGameInstance instance, Path folder) {
        if (instance != updateTarget)
            throw new IllegalArgumentException("Mismatched update target: " + instance.getId());
        if (getState() != State.NEW || backupFolder != null)
            throw new IllegalStateException("Installer already submitted or assigned to an update");
        backupFolder = folder;
    }

    /// Reserves the selected instance in an exclusive draft. The caller must release the
    /// draft even if cancellation prevents the build task from starting.
    protected final DefaultGameBuilder newGameBuilder() {
        return updateTarget == null
                ? dependencyManager.newGameBuilder(instanceId)
                : dependencyManager.newGameBuilder(updateTarget);
    }

    /// Creates the build task and prepares for writes only after the builder accepts the configuration.
    /// The caller must abort the builder if the task cannot be run.
    protected final Task<?> prepareBuild(TaskExecutionContext context, DefaultGameBuilder builder) throws IOException {
        Task<?> build = builder.buildAsync(this::recordCommit);
        beginInstallation(context);
        return build;
    }

    /// Arms cleanup immediately before writes. The caller must hold the draft for the validated target.
    /// A failed or cancelled backup leaves rollback disabled.
    protected final void beginInstallation(TaskExecutionContext context) throws IOException {
        context.checkCancellation();
        if (updateTarget != null) {
            if (backupFolder != null) {
                FileUtils.copyDirectoryPreservingLinks(updateTarget.getInstanceRoot(), backupFolder);
                context.checkCancellation();
            }
            installedInstance = updateTarget;
        } else {
            // The executor can observe cancellation after execute returns.
            Path root = repository.getLayout().getInstanceRoot(instanceId);
            onDone().register(event -> {
                if (event.isFailed())
                    cleanupFailedInstall(root, exceptionNow());
            });
        }
    }

    /// Returns whether to retain a new installation after the given failure.
    protected boolean keepFailedInstallation(Throwable failure) {
        return false;
    }

    /// Removes a failed new installation without masking its failure or deleting a replacement.
    private void cleanupFailedInstall(Path root, Throwable failure) {
        if (keepFailedInstallation(failure))
            return;
        try {
            if (installedInstance != null) {
                removeIfCurrent(installedInstance);
            } else {
                // Overrides may finish writing after a sibling aborts the build draft.
                try (DefaultGameRepositoryDraft draft = repository.openDraft()) {
                    if (!draft.getBaseSnapshot().hasInstance(instanceId)
                            && root.equals(draft.getBaseSnapshot().getLayout().getInstanceRoot(instanceId))) {
                        FileUtils.deleteDirectory(root);
                    }
                }
            }
        } catch (Exception cleanupFailure) {
            if (cleanupFailure != failure)
                failure.addSuppressed(cleanupFailure);
        }
    }

    /// Records the instance returned by this installation's own draft commit.
    protected final void recordCommit(DefaultGameInstance instance) {
        installedInstance = instance;
    }

    /// Returns the instance published by the build if it is still current.
    ///
    /// @throws IllegalStateException if no instance was recorded or the instance has changed
    protected final DefaultGameInstance getInstalledInstance() {
        @Nullable DefaultGameInstance current = repository.getSnapshot().findInstance(instanceId);
        if (current == null || current != installedInstance)
            throw new IllegalStateException("Game instance has changed: " + instanceId);
        return current;
    }

    /// Returns the instance to restore, or `null` if the installer never reached the write phase.
    final @Nullable DefaultGameInstance rollbackTarget() {
        return installedInstance;
    }

    /// Removes only the specified instance, checking its identity under the removal draft.
    ///
    /// @throws IllegalStateException if another writer replaced the instance or holds a draft
    /// @throws IOException if the removal cannot be committed
    static void removeIfCurrent(DefaultGameInstance instance) throws IOException {
        try (DefaultGameRepositoryDraft draft = instance.getRepository().openDraft()) {
            GameInstanceID id = instance.getId();
            if (draft.getBaseSnapshot().findInstance(id) != instance)
                throw new IllegalStateException("Game instance has changed: " + id);
            draft.remove(id);
            draft.commit();
        }
    }
}
