// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.modpack;

import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.DefaultGameBuilder;
import org.jackhuang.hmcl.download.GameBuilder;
import org.jackhuang.hmcl.game.DefaultGameInstance;
import org.jackhuang.hmcl.game.DefaultGameRepository;
import org.jackhuang.hmcl.game.DefaultGameRepositoryLayout;
import org.jackhuang.hmcl.game.GameInstanceID;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.Closeable;
import java.io.IOException;

/// Installs an isolated modpack using a game builder reserved for the duration of the installation.
@NotNullByDefault
public abstract class ModpackGameInstallTask extends Task<@Nullable Void> {
    /// Supplies the game builder and download services.
    protected final DefaultDependencyManager dependencyManager;
    /// Repository containing the target instance.
    protected final DefaultGameRepository repository;
    /// Target of the installation or update.
    protected final GameInstanceID instanceId;
    /// Exact instance to replace, or `null` for a new installation.
    protected final @Nullable DefaultGameInstance updateTarget;
    /// Layout used to prepare archive destinations.
    private final DefaultGameRepositoryLayout layout;
    /// Whether the installer was allowed to start writing the target directory.
    private boolean installationStarted;

    /// Captures the destination without opening a repository draft.
    ///
    /// @throws IllegalArgumentException if the update target belongs to another repository or has a different id
    protected ModpackGameInstallTask(DefaultDependencyManager dependencyManager, GameInstanceID instanceId,
                                     @Nullable DefaultGameInstance updateTarget) {
        this.dependencyManager = dependencyManager;
        this.repository = dependencyManager.getGameRepository();
        this.instanceId = instanceId;
        this.updateTarget = updateTarget;
        this.layout = repository.getLayout();
        if (updateTarget != null) {
            dependencyManager.validateGameInstance(updateTarget);
            if (!instanceId.equals(updateTarget.getId()))
                throw new IllegalArgumentException("Mismatched modpack update target");
        }
    }

    /// Returns whether the installation entered the phase that may require restoring a backup.
    final boolean hasInstallationStarted() {
        return installationStarted;
    }

    /// Reserves the target before any archive writes and releases the draft even if the build
    /// task never starts. An unsuccessful new installation is removed unless the format
    /// supports retrying the failed completion step. Cleanup failures are suppressed.
    ///
    /// @throws IllegalStateException if the layout changed or the target cannot be reserved
    @Override
    public final @Nullable Void execute(TaskExecutionContext context) throws Exception {
        DefaultGameBuilder builder = updateTarget == null
                ? dependencyManager.newGameBuilder(instanceId)
                : dependencyManager.newGameBuilder(updateTarget);
        // close() alone cannot release a draft transferred to a skipped build task.
        try (Closeable cleanup = builder::abort) {
            if (repository.getLayout() != layout)
                throw new IllegalStateException("Game directory changed before modpack installation");
            context.checkCancellation();
            installationStarted = true;
            install(context, builder.enableIsolation());
            return null;
        } catch (Throwable failure) {
            if (installationStarted && updateTarget == null && !keepFailedInstallation(failure)
                    && repository.getLayout() == layout) {
                try {
                    if (!repository.removeInstanceFromDisk(instanceId))
                        failure.addSuppressed(new IOException("Failed to remove incomplete instance " + instanceId));
                } catch (Exception cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
            }
            throw failure;
        }
    }

    /// Installs this format's components and files into the reserved target.
    ///
    /// @implSpec Implementations must wait for all tasks using the builder before returning or throwing.
    protected abstract void install(TaskExecutionContext context, GameBuilder builder) throws Exception;

    /// Returns whether a failed new installation should remain available for repair.
    protected boolean keepFailedInstallation(Throwable failure) {
        return false;
    }
}
