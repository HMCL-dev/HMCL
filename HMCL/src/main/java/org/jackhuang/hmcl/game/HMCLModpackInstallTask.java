// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.game;

import com.google.gson.JsonParseException;
import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.DefaultGameBuilder;
import org.jackhuang.hmcl.download.InstallStages;
import org.jackhuang.hmcl.modpack.MinecraftInstanceTask;
import org.jackhuang.hmcl.modpack.Modpack;
import org.jackhuang.hmcl.modpack.ModpackConfiguration;
import org.jackhuang.hmcl.modpack.ModpackInstallTask;
import org.jackhuang.hmcl.modpack.ModpackUpdateTask;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.io.CompressingUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;

/// Installs or updates an HMCL modpack by rebuilding its recognized game components.
@NotNullByDefault
public final class HMCLModpackInstallTask extends Task<@Nullable Void> implements ModpackUpdateTask.TrackedUpdate {
    /// Whether this execution has reserved the target instance and started mutating it.
    private volatile boolean instanceModified;
    private final Path zipFile;
    private final GameInstanceID instanceId;

    /// Existing instance selecting update mode, or `null` for a new installation.
    private final @Nullable DefaultGameInstance updateTarget;

    private final HMCLGameRepository repository;
    /// Layout used to prepare the archive and configuration destinations.
    private final DefaultGameRepositoryLayout layout;
    private final DefaultDependencyManager dependency;
    private final Modpack modpack;
    private final List<Task<?>> dependents = new ArrayList<>(4);
    /// Whether this execution reserved a previously absent instance root.
    private boolean newInstallationReserved;

    /// Creates a task that installs a new HMCL modpack instance.
    ///
    /// @param repository the target HMCL game repository
    /// @param zipFile    the HMCL modpack archive
    /// @param modpack    the parsed modpack metadata
    /// @param instanceId the id of the new instance
    public HMCLModpackInstallTask(
            HMCLGameRepository repository,
            Path zipFile,
            Modpack modpack,
            GameInstanceID instanceId) {
        this(repository, zipFile, modpack, instanceId, null);
    }

    /// Creates a task that updates an existing HMCL modpack instance.
    ///
    /// @param repository the target HMCL game repository
    /// @param zipFile    the HMCL modpack archive
    /// @param modpack    the parsed modpack metadata
    /// @param instance   the existing instance to update
    /// @throws IllegalArgumentException if `instance` belongs to another repository, has no
    ///                                  modpack configuration, or records another provider type
    public HMCLModpackInstallTask(
            HMCLGameRepository repository,
            Path zipFile,
            Modpack modpack,
            DefaultGameInstance instance) {
        this(repository, zipFile, modpack, instance.getId(), instance);
    }

    /// Creates an HMCL modpack task in the mode selected by `updateTarget`.
    ///
    /// @param repository   the target HMCL game repository
    /// @param zipFile      the HMCL modpack archive
    /// @param modpack      the parsed modpack metadata
    /// @param instanceId   the target instance id
    /// @param updateTarget the existing instance selecting update mode, or `null` for install
    /// @throws IllegalArgumentException if an update target belongs to another repository or has
    ///                                  no compatible configuration
    private HMCLModpackInstallTask(
            HMCLGameRepository repository,
            Path zipFile,
            Modpack modpack,
            GameInstanceID instanceId,
            @Nullable DefaultGameInstance updateTarget) {
        this.repository = repository;
        this.dependency = repository.getDependency();
        this.zipFile = zipFile;
        this.instanceId = instanceId;
        this.updateTarget = updateTarget;
        this.modpack = modpack;
        if (this.updateTarget != null) {
            dependency.validateGameInstance(this.updateTarget);
        }

        this.layout = repository.getLayout();
        Path run = layout.getInstanceRoot(this.instanceId);
        Path json = layout.getModpackConfigurationFile(this.instanceId);
        if (this.updateTarget != null && Files.notExists(json))
            throw new IllegalArgumentException("Instance " + instanceId + " is not a HMCL modpack. Cannot update this instance.");

        @Nullable ModpackConfiguration<Modpack> config = null;
        try {
            if (this.updateTarget != null && Files.exists(json)) {
                config = JsonUtils.fromJsonFile(json, ModpackConfiguration.typeOf(Modpack.class));

                if (config == null || !HMCLModpackProvider.INSTANCE.getName().equals(config.getType()))
                    throw new IllegalArgumentException("Instance " + instanceId + " is not a HMCL modpack. Cannot update this instance.");
            }
        } catch (JsonParseException | IOException ignore) {
        }

        dependents.add(new ModpackInstallTask<>(zipFile, run, List.of("/minecraft"), it -> !"pack.json".equals(it), config));
        dependents.add(new MinecraftInstanceTask<>(zipFile, List.of("/minecraft"), modpack, HMCLModpackProvider.INSTANCE, modpack.getName(), modpack.getVersion(), json).withStage(InstallStages.MODPACK));
    }

    /// Reads the legacy pack manifest and schedules one builder for all recognized components.
    ///
    /// The pack manifest is used only for component detection. The builder creates a new
    /// patch-structured manifest instead of attempting to mutate the legacy flattened manifest.
    @Override
    public @Nullable Void execute(TaskExecutionContext context) throws Exception {
        String json = CompressingUtils.readTextZipEntry(zipFile, "minecraft/pack.json");
        GameInstanceManifest originalManifest = JsonUtils.fromNonNullJson(json, GameInstanceManifest.class)
                .withId(instanceId)
                .withJar(null);
        GameComponentAnalyzer analyzer = GameComponentAnalyzer.analyze(originalManifest, null);

        try (DefaultGameBuilder builder = updateTarget == null
                ? dependency.newGameBuilder(instanceId)
                : dependency.newGameBuilder(updateTarget);
             Closeable cleanup = builder::abort) {
            builder.checkLayout(layout);
            newInstallationReserved = this.updateTarget == null;
            builder.enableIsolation();

            String gameVersion = modpack.getGameVersion();
            builder.component(GameComponentType.GAME, gameVersion);
            for (GameComponentAnalyzer.Mark mark : analyzer) {
                if (mark.componentType() == GameComponentType.GAME) {
                    continue;
                }

                @Nullable String componentVersion = mark.version();
                if (componentVersion != null) {
                    if (mark.componentType() == GameComponentType.OPTIFINE) {
                        Matcher matcher = GameComponentAnalyzer.OPTIFINE_VERSION_PATTERN.matcher(componentVersion);
                        if (matcher.matches()) {
                            componentVersion = matcher.group("optifine");
                        }
                    }
                    builder.component(mark.componentType(), componentVersion);
                }
            }
            Task<?> buildTask = builder.buildAsync();
            context.checkCancellation();
            instanceModified = true;
            context.runAll(dependents);
            context.run(buildTask);
        }
        return null;
    }

    /// Removes a newly reserved instance if installation fails or is cancelled.
    @Override
    protected void onFinished(@Nullable Throwable failure) {
        if (failure == null || !newInstallationReserved || repository.getLayout() != layout) {
            return;
        }
        boolean interrupted = Thread.interrupted();
        try {
            repository.removeInstanceFromDisk(this.instanceId);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /// {@inheritDoc}
    @Override
    public boolean hasModifiedInstance() {
        return instanceModified;
    }

}
