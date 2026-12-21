// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.modpack.mcbbs;

import com.google.gson.JsonParseException;
import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.GameBuilder;
import org.jackhuang.hmcl.download.InstallStage;
import org.jackhuang.hmcl.game.*;
import org.jackhuang.hmcl.modpack.MinecraftInstanceTask;
import org.jackhuang.hmcl.modpack.Modpack;
import org.jackhuang.hmcl.modpack.ModpackConfiguration;
import org.jackhuang.hmcl.modpack.ModpackGameInstallTask;
import org.jackhuang.hmcl.modpack.ModpackInstallTask;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/// Installs or updates a local MCBBS modpack using the mode selected at construction.
public final class McbbsModpackLocalInstallTask extends ModpackGameInstallTask {
    /// Modpack manifest used for completion.
    private final McbbsModpackManifest manifest;
    /// Produces the configuration consumed during completion.
    private final MinecraftInstanceTask<McbbsModpackManifest> instanceTask;
    /// Component build, override extraction, and metadata tasks run before completion.
    private final List<Task<?>> dependents = new ArrayList<>(4);

    /// Creates a task that installs a new MCBBS modpack instance.
    ///
    /// @param dependencyManager the dependency manager for the target repository
    /// @param zipFile           the MCBBS modpack archive
    /// @param modpack           the parsed modpack metadata
    /// @param manifest          the MCBBS manifest
    /// @param instanceId        the id of the new instance
    public McbbsModpackLocalInstallTask(
            DefaultDependencyManager dependencyManager,
            Path zipFile,
            Modpack modpack,
            McbbsModpackManifest manifest,
            GameInstanceID instanceId) {
        this(dependencyManager, zipFile, modpack, manifest, instanceId, null);
    }

    /// Creates a task that updates an existing MCBBS modpack instance.
    ///
    /// @param dependencyManager the dependency manager for the target repository
    /// @param zipFile           the MCBBS modpack archive
    /// @param modpack           the parsed modpack metadata
    /// @param manifest          the MCBBS manifest
    /// @param instance          the existing instance to update
    /// @throws IllegalArgumentException if `instance` belongs to another repository, has no
    ///                                  modpack configuration, or records another provider type
    public McbbsModpackLocalInstallTask(
            DefaultDependencyManager dependencyManager,
            Path zipFile,
            Modpack modpack,
            McbbsModpackManifest manifest,
            DefaultGameInstance instance) {
        this(dependencyManager, zipFile, modpack, manifest, instance.getId(), instance);
    }

    /// Creates an MCBBS installation task in the mode selected by `updateTarget`.
    ///
    /// @param dependencyManager the dependency manager for the target repository
    /// @param zipFile           the MCBBS modpack archive
    /// @param modpack           the parsed modpack metadata
    /// @param manifest          the MCBBS manifest
    /// @param instanceId        the target instance id
    /// @param updateTarget      the existing instance selecting update mode, or `null` for install
    /// @throws IllegalArgumentException if an update target has no compatible configuration
    private McbbsModpackLocalInstallTask(
            DefaultDependencyManager dependencyManager,
            Path zipFile,
            Modpack modpack,
            McbbsModpackManifest manifest,
            GameInstanceID instanceId,
            @Nullable DefaultGameInstance updateTarget) {
        super(dependencyManager, instanceId, updateTarget);
        this.manifest = manifest;
        Path run = layout.getInstanceRoot(instanceId);

        Path json = layout.getModpackConfigurationFile(instanceId);
        if (this.updateTarget != null && Files.notExists(json))
            throw new IllegalArgumentException("Instance " + instanceId + " is not a Mcbbs modpack. Cannot update this instance.");

        @Nullable ModpackConfiguration<McbbsModpackManifest> config = null;
        try {
            if (this.updateTarget != null && Files.exists(json)) {
                config = JsonUtils.fromJsonFile(json, ModpackConfiguration.typeOf(McbbsModpackManifest.class));

                if (config == null || !McbbsModpackProvider.INSTANCE.getName().equals(config.getType()))
                    throw new IllegalArgumentException("Instance " + instanceId + " is not a Mcbbs modpack. Cannot update this instance.");
            }
        } catch (JsonParseException | IOException ignore) {
        }

        dependents.add(new ModpackInstallTask<>(zipFile, run, Collections.singletonList("/overrides"), any -> true, config).withStage(InstallStage.MODPACK));
        instanceTask = new MinecraftInstanceTask<>(zipFile, Collections.singletonList("/overrides"), manifest,
                McbbsModpackProvider.INSTANCE, modpack.getName(), modpack.getVersion(), json);
        dependents.add(instanceTask.withStage(InstallStage.MODPACK));
    }

    /// Schedules the game build and archive installation in parallel.
    @Override
    protected Task<?> prepare(GameBuilder builder) {
        for (McbbsModpackManifest.Addon addon : manifest.getAddons()) {
            @Nullable GameComponentType componentType = GameComponentType.fromPatchId(addon.getId());
            if (componentType != null)
                builder.component(componentType, addon.getVersion());
        }
        dependents.add(0, builder.buildAsync());
        return Task.allOf(dependents);
    }

    /// Reconciles the installed metadata and downloads missing files for the built instance.
    @Override
    protected void complete(TaskExecutionContext context, DefaultGameInstance instance) throws Exception {
        GameInstanceManifest instanceManifest = instance.getManifest();
        @Nullable GameInstancePatch patch = updateTarget == null ? new GameInstancePatch(PATCH_NAME)
                : instanceManifest.getPatches().stream().filter(it -> PATCH_NAME.equals(it.id())).findFirst().orElse(null);
        var completion = new McbbsModpackCompletionTask(dependencyManager, instance, instanceTask.resultNow());
        if (patch == null) {
            context.run(completion);
            return;
        }

        GameInstanceManifest patched = instanceManifest.addPatch(patch.withLibraries(manifest.getLibraries()));
        context.runAll(List.of(completion, Task.runAsync(() -> {
            try (DefaultGameRepositoryDraft draft = repository.openDraft()) {
                if (draft.getBaseSnapshot().findInstance(instanceId) != instance)
                    throw new IllegalStateException("Game instance has changed: " + instanceId);
                draft.put(patched);
                rollbackTarget = draft.commit().getInstance(instanceId);
            }
        })));
    }

    /// Patch id used for libraries supplied by MCBBS packs.
    private static final String PATCH_NAME = "mcbbs";
}
