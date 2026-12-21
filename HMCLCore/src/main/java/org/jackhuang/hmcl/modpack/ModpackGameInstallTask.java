// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.modpack;

import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.DefaultGameBuilder;
import org.jackhuang.hmcl.download.GameBuilder;
import org.jackhuang.hmcl.game.DefaultGameInstance;
import org.jackhuang.hmcl.game.DefaultGameRepository;
import org.jackhuang.hmcl.game.DefaultGameRepositoryDraft;
import org.jackhuang.hmcl.game.DefaultGameRepositoryLayout;
import org.jackhuang.hmcl.game.GameInstanceID;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.Closeable;
import java.io.IOException;
import java.util.Objects;

/// Builds an isolated game instance and completes the modpack against the published instance.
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
    protected final DefaultGameRepositoryLayout layout;
    /// The instance eligible for cleanup, or `null` before writes or publication of a new instance.
    /// A completion step that commits another manifest must record its own successor here.
    protected @Nullable DefaultGameInstance rollbackTarget;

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

    /// Removes only the expected instance, checking its identity under the same draft as the removal.
    static void removeInstance(DefaultGameInstance instance) throws IOException {
        try (DefaultGameRepositoryDraft draft = instance.getRepository().openDraft()) {
            if (draft.getBaseSnapshot().findInstance(instance.getId()) != instance)
                throw new IllegalStateException("Game instance has changed: " + instance.getId());
            draft.remove(instance.getId());
            draft.commit();
        }
    }

    /// Reserves the target before any archive writes and releases the draft even if the build
    /// task never starts. Attempts to remove a failed new installation unless the target has
    /// changed or the format supports retrying completion. Cleanup failures are suppressed.
    ///
    /// @throws IllegalStateException if the layout changed or the target cannot be reserved
    @Override
    public final @Nullable Void execute(TaskExecutionContext context) throws Exception {
        DefaultGameBuilder builder = updateTarget == null
                ? dependencyManager.newGameBuilder(instanceId)
                : dependencyManager.newGameBuilder(updateTarget);
        boolean started = false;
        // close() alone cannot release a draft transferred to a skipped build task.
        try (Closeable cleanup = builder::abort) {
            if (repository.getLayout() != layout)
                throw new IllegalStateException("Game directory changed before modpack installation");
            Task<?> installation = prepare(builder.enableIsolation());
            context.checkCancellation();
            started = true;
            try {
                context.run(installation);
            } finally {
                // A sibling can fail after the build has already published its instance.
                rollbackTarget = builder.isCommitted() ? builder.getCommittedInstance() : updateTarget;
            }

            DefaultGameInstance instance = Objects.requireNonNull(builder.getCommittedInstance(), "Build did not commit");
            if (repository.getSnapshot().findInstance(instanceId) != instance)
                throw new IllegalStateException("Game instance has changed: " + instanceId);
            complete(context, instance);
            return null;
        } catch (Throwable failure) {
            if (started && updateTarget == null && !keepFailedInstallation(failure))
                cleanupInstallation(failure);
            throw failure;
        }
    }

    /// Removes the published instance or files left by archive tasks after the draft was aborted.
    private void cleanupInstallation(Throwable failure) {
        try {
            if (rollbackTarget != null) {
                removeInstance(rollbackTarget);
            } else if (repository.getLayout() == layout && !repository.hasInstance(instanceId)
                    && !repository.removeInstanceFromDisk(instanceId)) {
                failure.addSuppressed(new IOException("Failed to remove incomplete instance " + instanceId));
            }
        } catch (Exception cleanupFailure) {
            failure.addSuppressed(cleanupFailure);
        }
    }

    /// Configures the builder and returns the task that builds the game and installs archive files.
    ///
    /// @implSpec Implementations must defer all writes to the instance directory to the returned task.
    protected abstract Task<?> prepare(GameBuilder builder) throws Exception;

    /// Finishes installation using the instance committed by the builder.
    protected void complete(TaskExecutionContext context, DefaultGameInstance instance) throws Exception {
    }

    /// Returns whether a failed new installation should remain available for repair.
    protected boolean keepFailedInstallation(Throwable failure) {
        return false;
    }
}
