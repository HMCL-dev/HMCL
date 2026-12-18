// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download;

import org.jackhuang.hmcl.download.game.GameDownloadTask;
import org.jackhuang.hmcl.game.*;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.task.TaskStage;
import org.jetbrains.annotations.Contract;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/// Installs a new game instance or replaces an existing instance in an exclusive
/// [GameRepositoryDraft], then publishes the completed instance once.
///
/// The build task opens an exclusive draft when it starts. It rejects a changed repository
/// layout and, for updates, a target that is no longer the exact published instance.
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

    /// Layout used to resolve paths by tasks configured alongside this builder.
    private final DefaultGameRepositoryLayout layout;

    /// Whether this builder has produced a task.
    private boolean built;

    /// Whether instance isolation was requested for this build.
    protected boolean isolationEnabled;

    /// Configures an installation or replacement without reserving the instance.
    ///
    /// @param updateTarget the expected published instance, or null for a new installation
    protected DefaultGameBuilder(DefaultDependencyManager dependencyManager, GameInstanceID instanceId,
                                 @Nullable DefaultGameInstance updateTarget) {
        this.dependencyManager = dependencyManager;
        this.instanceId = instanceId;
        this.updateTarget = updateTarget;
        this.layout = dependencyManager.getGameRepository().getLayout();
    }

    /// Returns the dependency manager used by this builder.
    ///
    /// @return the dependency manager
    public DefaultDependencyManager getDependencyManager() {
        return dependencyManager;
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
    @Override
    public Task<DefaultGameInstance> buildAsync() {
        return buildAsync(List.of());
    }

    /// Creates a build task that also runs independent file preparation tasks inside the reservation.
    /// The caller must leave submission of the preparation tasks to this build. Preparation can run
    /// concurrently with component installation. All admitted tasks finish
    /// before the draft commits or closes. Aborting removes a newly reserved root, but changes
    /// to an existing instance's files require a separate backup.
    ///
    /// @param preparation tasks to run after reservation, copied in iteration order
    /// @return a task yielding the published instance
    /// @throws IllegalStateException if no game version was configured or a task was already created
    public Task<DefaultGameInstance> buildAsync(List<? extends Task<?>> preparation) {
        checkOpen();
        @Nullable Object game = components.get(GameComponentType.GAME);
        if (game == null)
            throw new IllegalStateException("GameBuilder.gameVersion must be set");
        String gameVersion = game instanceof ComponentRemoteVersion remote
                ? remote.getGameVersion().toString() : (String) game;
        @Unmodifiable List<Task<?>> files = List.copyOf(preparation);
        var hints = new ArrayList<TaskStage.Hint>();

        components.forEach((componentType, version) -> {
            String componentVersion = version instanceof ComponentRemoteVersion remoteVersion
                    ? remoteVersion.getSelfVersion()
                    : (String) version;
            hints.add(new TaskStage.Hint(new InstallStage.Component(componentType, componentVersion)));

            if (componentType == GameComponentType.GAME) {
                hints.add(new TaskStage.Hint(InstallStage.LIBRARIES));
                hints.add(new TaskStage.Hint(InstallStage.ASSETS));
            }
        });

        @Unmodifiable List<TaskStage.Hint> stageHints = List.copyOf(hints);
        built = true;
        return new Task<DefaultGameInstance>() {
            /// Declares the component, library, and asset rows for this build.
            @Override
            public @Unmodifiable List<TaskStage.Hint> getStageHints() {
                return stageHints;
            }

            /// Reserves the target before any file writes and closes the draft on every exit.
            @Override
            public DefaultGameInstance execute(TaskExecutionContext context) throws Exception {
                try (DefaultGameRepositoryDraft draft = dependencyManager.getGameRepository().openDraft()) {
                    GameInstanceManifest initial = reserve(draft);
                    Task<GameInstanceManifest> install = installComponents(initial, gameVersion);
                    GameInstanceManifest manifest;
                    if (files.isEmpty()) {
                        manifest = context.run(install);
                    } else {
                        List<Task<?>> tasks = new ArrayList<>(files.size() + 1);
                        tasks.add(install);
                        tasks.addAll(files);
                        context.runAll(tasks);
                        manifest = install.resultNow();
                    }

                    GameInstanceManifest resolved = draft.getBaseSnapshot().resolve(manifest);
                    Path minecraftJar = context.run(new GameDownloadTask(dependencyManager, resolved)
                            .withStage(new InstallStage.Component(GameComponentType.GAME, gameVersion)));
                    draft.put(resolved.withPatches(manifest.patches()));
                    draft.putPrimaryJar(instanceId, minecraftJar);
                    context.checkCancellation();
                    DefaultGameInstance instance = draft.commit().getInstance(instanceId);
                    onInstanceCommitted(instance);
                    return instance;
                }
            }
        }.setSignificance(Task.Significance.MODERATE);
    }

    /// Validates the target against the draft's snapshot and reserves its root for new installations.
    private GameInstanceManifest reserve(DefaultGameRepositoryDraft draft) throws IOException {
        DefaultGameRepositorySnapshot snapshot = draft.getBaseSnapshot();
        if (snapshot.getLayout() != layout)
            throw new IllegalStateException("Game directory has changed");
        @Nullable DefaultGameInstance current = snapshot.findInstance(instanceId);
        if (updateTarget == null) {
            if (current != null)
                throw new IllegalStateException("Game instance already exists: " + instanceId);
        } else if (current == null) {
            throw new IllegalStateException("Game instance no longer exists: " + instanceId);
        } else if (current != updateTarget) {
            throw new IllegalStateException("Game instance has changed: " + instanceId);
        }
        GameInstanceManifest initial = new GameInstanceManifest(instanceId);
        draft.put(initial);
        return initial;
    }

    /// Creates the component chain in patch order, starting with the base game.
    private Task<GameInstanceManifest> installComponents(GameInstanceManifest initial, String gameVersion) {
        Path runDirectory = isolationEnabled
                ? layout.getInstanceRoot(instanceId)
                : updateTarget != null ? updateTarget.getRunDirectory() : layout.getBaseDirectory();
        Path modsDirectory = runDirectory.resolve("mods");
        Task<GameInstanceManifest> install = components.get(GameComponentType.GAME) instanceof ComponentRemoteVersion remote
                ? dependencyManager.installUnpublishedComponentAsync(initial, modsDirectory, remote)
                : dependencyManager.installUnpublishedComponentAsync(initial, modsDirectory, gameVersion, GameComponentType.GAME, gameVersion);
        for (Map.Entry<GameComponentType, Object> entry : components.entrySet()) {
            GameComponentType type = entry.getKey();
            if (type == GameComponentType.GAME)
                continue;
            Object version = entry.getValue();
            install = install.thenComposeAsync(manifest -> version instanceof ComponentRemoteVersion remote
                    ? dependencyManager.installUnpublishedComponentAsync(manifest, modsDirectory, remote)
                    : dependencyManager.installUnpublishedComponentAsync(manifest, modsDirectory, gameVersion, type, (String) version));
        }
        return install;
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
        if (built)
            throw new IllegalStateException("GameBuilder has already created its build task");
    }
}
