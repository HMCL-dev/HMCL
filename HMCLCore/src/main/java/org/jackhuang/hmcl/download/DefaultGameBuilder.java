// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download;

import org.jackhuang.hmcl.download.game.GameDownloadTask;
import org.jackhuang.hmcl.game.*;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.task.TaskSignificance;
import org.jackhuang.hmcl.task.TaskStage;
import org.jetbrains.annotations.Contract;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/// Installs a new game instance or replaces an existing instance in an exclusive
/// [GameRepositoryDraft], then publishes the completed instance once.
///
/// Each builder receives a target already reserved by its dependency manager in an exclusive
/// draft. An update requires the supplied snapshot-bound instance to remain the exact currently
/// published object when the manager creates the builder.
///
/// Replacement starts from an empty manifest with the target id and installs only the configured
/// components. It retains the existing run directory unless isolation is explicitly enabled.
///
/// Shared libraries, assets, and download caches may remain after failure. The instance manifest
/// and primary JAR enter the instance tree only when the draft commits.
@NotNullByDefault
public class DefaultGameBuilder extends GameBuilder {

    /// Dependency manager used for component installation and repository access.
    private final DefaultDependencyManager dependencyManager;

    /// Id of the instance to create or replace.
    private final GameInstanceID instanceId;

    /// Existing instance selecting update mode, or `null` for a new installation.
    private final @Nullable DefaultGameInstance updateTarget;

    /// Exclusive repository draft retained until the build task takes ownership or this builder closes.
    private final DefaultGameRepositoryDraft draft;

    /// Empty manifest reserved in the draft for the target instance.
    private final GameInstanceManifest initialManifest;

    /// Whether ownership of [#draft] has been transferred to the task returned by [#buildAsync()].
    private boolean draftTransferred;

    /// Whether instance isolation was requested for this build.
    protected boolean isolationEnabled;

    /// Creates a builder around a target already reserved by its dependency manager.
    ///
    /// @param dependencyManager the dependency manager for the target repository
    /// @param instanceId        the id of the reserved instance and `initialManifest`
    /// @param updateTarget      the exact update target retained by the draft, or `null` for install
    /// @param draft             the open draft containing `initialManifest`; it must belong to
    ///                          `dependencyManager`
    /// @param initialManifest   the empty target manifest retained by `draft`; its id must equal
    ///                          `instanceId`
    protected DefaultGameBuilder(
            DefaultDependencyManager dependencyManager,
            GameInstanceID instanceId,
            @Nullable DefaultGameInstance updateTarget,
            DefaultGameRepositoryDraft draft,
            GameInstanceManifest initialManifest) {
        this.dependencyManager = dependencyManager;
        this.instanceId = instanceId;
        this.updateTarget = updateTarget;
        this.draft = draft;
        this.initialManifest = initialManifest;
    }

    /// Returns the dependency manager used by this builder.
    ///
    /// @return the dependency manager
    public DefaultDependencyManager getDependencyManager() {
        return dependencyManager;
    }

    /// Rejects paths prepared for a layout other than the one reserved by this builder.
    public void checkLayout(GameRepositoryLayout layout) {
        if (draft.getBaseSnapshot().getLayout() != layout) {
            throw new IllegalStateException("Game directory has changed: " + instanceId);
        }
    }

    /// Returns whether the draft committed, even if the build task was subsequently cancelled.
    public boolean isCommitted() {
        return draft.isCommitted();
    }

    /// {@inheritDoc}
    @Override
    @Contract("-> this")
    public DefaultGameBuilder enableIsolation() {
        checkOpen();
        isolationEnabled = true;
        return this;
    }

    /// {@inheritDoc}
    ///
    /// Installs the configured game and optional loaders into the draft reserved by this builder,
    /// resolves the launch view, and commits it with the original patches once. Failure or
    /// cancellation aborts the transferred draft.
    ///
    /// @return the build task
    /// @throws IllegalStateException if the configured game version is absent, the builder is
    ///                               closed, or this method has already returned a task
    @Override
    public Task<?> buildAsync() {
        checkOpen();
        try {
            @Nullable String gameVersion = (String) components.get(GameComponentType.GAME);
            if (gameVersion == null)
                throw new IllegalStateException("GameBuilder.gameVersion must be set");

            var hints = new ArrayList<TaskStage.Hint>();

            components.forEach((componentType, version) -> {
                hints.add(new TaskStage.Hint(InstallStages.component(
                        componentType,
                        version instanceof ComponentRemoteVersion remoteVersion
                                ? remoteVersion.getSelfVersion()
                                : (String) version)));

                if (componentType == GameComponentType.GAME) {
                    hints.add(new TaskStage.Hint(InstallStages.LIBRARIES));
                    hints.add(new TaskStage.Hint(InstallStages.ASSETS));
                }
            });

            DefaultGameRepository repository = dependencyManager.getGameRepository();
            Path runDirectory = isolationEnabled
                    ? repository.getLayout().getInstanceRoot(instanceId)
                    : updateTarget != null
                            ? updateTarget.getRunDirectory()
                            : repository.getBaseDirectory();
            Path modsDirectory = runDirectory.resolve("mods");

            Task<GameInstanceManifest> libraryTask = dependencyManager.installUnpublishedComponentAsync(
                    initialManifest, modsDirectory, gameVersion, GameComponentType.GAME, gameVersion);

            for (Map.Entry<GameComponentType, Object> entry : components.entrySet()) {
                GameComponentType componentType = entry.getKey();
                if (componentType == GameComponentType.GAME)
                    continue;

                if (entry.getValue() instanceof ComponentRemoteVersion remoteVersion) {
                    libraryTask = libraryTask.thenComposeAsync(manifest ->
                            dependencyManager.installUnpublishedComponentAsync(
                                    manifest, modsDirectory, remoteVersion));
                } else if (entry.getValue() instanceof String version) {
                    libraryTask = libraryTask.thenComposeAsync(manifest ->
                            dependencyManager.installUnpublishedComponentAsync(
                                    manifest, modsDirectory, gameVersion, componentType, version));
                } else {
                    throw new AssertionError("Unexpected version type: " + entry.getValue().getClass());
                }
            }

            Task<GameInstanceManifest> componentsTask = libraryTask;
            @Unmodifiable List<TaskStage.Hint> stageHints = List.copyOf(hints);
            Task<DefaultGameInstance> buildTask = new Task<DefaultGameInstance>() {
                /// Declares the component, library, and asset stage rows for this build.
                @Override
                public @Unmodifiable List<TaskStage.Hint> getStageHints() {
                    return stageHints;
                }

                /// Installs configured components, downloads the client JAR, and commits the draft.
                @Override
                public DefaultGameInstance execute(TaskExecutionContext context) throws Exception {
                    try {
                        GameInstanceManifest manifest = context.run(componentsTask);
                        GameInstanceManifest resolved = draft.getBaseSnapshot().resolve(manifest);
                        Path minecraftJar = context.run(new GameDownloadTask(dependencyManager, resolved)
                                .withStage(InstallStages.component(GameComponentType.GAME, gameVersion)));
                        draft.put(resolved.withPatches(manifest.patches()));
                        draft.putPrimaryJar(instanceId, minecraftJar);
                        context.checkCancellation();
                        DefaultGameInstance instance = draft.commit().getInstance(instanceId);
                        onInstanceCommitted(instance);
                        return instance;
                    } catch (Throwable failure) {
                        DefaultDependencyManager.abortDraftAfterFailure(draft, failure);
                        throw failure;
                    }
                }

                /// Releases the transferred draft if this build task finishes before its body starts.
                @Override
                protected void onFinished(@Nullable Throwable failure) {
                    if (!draft.isOpen()) {
                        return;
                    }
                    if (failure != null) {
                        DefaultDependencyManager.abortDraftAfterFailure(draft, failure);
                    } else {
                        try {
                            draft.abort();
                        } catch (IOException e) {
                            throw new UncheckedIOException("Cannot abort game builder draft", e);
                        }
                    }
                }
            }.setSignificance(TaskSignificance.MODERATE);
            draftTransferred = true;
            return buildTask;
        } catch (RuntimeException | Error failure) {
            DefaultDependencyManager.abortDraftAfterFailure(draft, failure);
            throw failure;
        }
    }

    /// {@inheritDoc}
    ///
    /// @throws UncheckedIOException if reserved instance files cannot be cleaned up
    @Override
    public void close() {
        if (draftTransferred || !draft.isOpen()) {
            return;
        }

        try {
            draft.abort();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot abort game builder draft", e);
        }
    }

    /// Aborts this builder's open draft, including after ownership has passed to its build task.
    ///
    /// If [#buildAsync()] has returned a task, the caller must ensure its executor has stopped
    /// before invoking this method. This operation does not cancel or wait for task execution.
    /// It has no effect if the draft has already committed or aborted, and does not undo a
    /// committed installation. Subsequent calls have no effect after cleanup has completed or
    /// failed. Shared download caches are retained.
    ///
    /// @throws IOException if reserved instance files cannot be removed; draft exclusivity is
    ///                     released even in this case
    public void abort() throws IOException {
        if (draft.isOpen()) {
            draft.abort();
        }
    }

    /// Performs repository-specific initialization after an instance is committed.
    ///
    /// This method is invoked after the repository has published the committed snapshot and before
    /// the build task completes. The default implementation does nothing. An unchecked exception
    /// prevents the task from completing successfully but does not roll back the committed instance.
    ///
    /// @param instance the committed instance from the published snapshot
    protected void onInstanceCommitted(DefaultGameInstance instance) {
    }

    /// {@inheritDoc}
    @Override
    protected final void checkOpen() {
        if (draftTransferred) {
            throw new IllegalStateException("GameBuilder has already created its build task");
        }
        if (!draft.isOpen()) {
            throw new IllegalStateException("GameBuilder is closed");
        }
    }

}
