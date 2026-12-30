// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.game;

import com.google.gson.JsonParseException;
import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.DefaultGameBuilder;
import org.jackhuang.hmcl.download.InstallStage;
import org.jackhuang.hmcl.modpack.MinecraftInstanceTask;
import org.jackhuang.hmcl.modpack.Modpack;
import org.jackhuang.hmcl.modpack.ModpackConfiguration;
import org.jackhuang.hmcl.modpack.ModpackInstallTask;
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
import java.util.List;
import java.util.regex.Matcher;

/// Installs or updates an HMCL modpack by rebuilding its recognized game components.
@NotNullByDefault
public final class HMCLModpackInstallTask extends Task<@Nullable Void> {
    /// Archive containing the legacy manifest and overrides.
    private final Path zipFile;
    /// Target id used to normalize the legacy manifest.
    private final GameInstanceID instanceId;
    /// Existing instance selecting update mode, or `null` for a new installation.
    private final @Nullable DefaultGameInstance updateTarget;
    /// Target HMCL game repository.
    private final HMCLGameRepository repository;
    /// Dependency manager used to create the game builder.
    private final DefaultDependencyManager dependency;
    /// Metadata for the selected pack.
    private final Modpack modpack;
    /// Previous modpack configuration when updating, or `null` for a new installation.
    private final @Nullable ModpackConfiguration<Modpack> config;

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

        Path json = repository.getLayout().getModpackConfigurationFile(this.instanceId);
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
        this.config = config;
    }

    /// Reads the legacy pack manifest, reserves the target, extracts overrides, and installs
    /// all recognized components.
    ///
    /// The pack manifest is used only for component detection. The builder creates a new
    /// patch-structured manifest instead of attempting to mutate the legacy flattened manifest.
    @Override
    public @Nullable Void execute(TaskExecutionContext context) throws Exception {
        String packJson = CompressingUtils.readTextZipEntry(zipFile, "minecraft/pack.json");
        GameInstanceManifest originalManifest = JsonUtils.fromNonNullJson(packJson, GameInstanceManifest.class)
                .withId(instanceId)
                .withJar(null);
        GameComponentAnalyzer analyzer = GameComponentAnalyzer.analyze(originalManifest, null);

        // Open the builder outside the cleanup catch so rejecting an existing id never deletes it.
        DefaultGameBuilder builder = updateTarget == null
                ? dependency.newGameBuilder(instanceId)
                : dependency.newGameBuilder(updateTarget);
        try {
            // Reserve the draft before extracting overrides so draft.put does not see a pre-created root.
            try (Closeable ignored = builder::abort) {
                builder.enableIsolation();
                builder.component(GameComponentType.GAME, modpack.getGameVersion());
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

                DefaultGameRepositoryLayout layout = repository.getLayout();
                Path run = layout.getInstanceRoot(instanceId);
                Path json = layout.getModpackConfigurationFile(instanceId);
                context.runAll(List.of(
                        new ModpackInstallTask<>(zipFile, run, List.of("/minecraft"), it -> !"pack.json".equals(it), config),
                        new MinecraftInstanceTask<>(zipFile, List.of("/minecraft"), modpack, HMCLModpackProvider.INSTANCE,
                                modpack.getName(), modpack.getVersion(), json).withStage(InstallStage.MODPACK)));
                context.run(buildTask);
            }
            return null;
        } catch (Throwable failure) {
            if (updateTarget == null) {
                try {
                    repository.removeInstanceFromDisk(instanceId);
                } catch (Exception cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
            }
            throw failure;
        }
    }
}
