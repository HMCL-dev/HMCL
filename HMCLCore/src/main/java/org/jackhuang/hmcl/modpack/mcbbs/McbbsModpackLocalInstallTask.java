// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.modpack.mcbbs;

import com.google.gson.JsonParseException;
import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.DefaultGameBuilder;
import org.jackhuang.hmcl.download.InstallStage;
import org.jackhuang.hmcl.game.*;
import org.jackhuang.hmcl.modpack.MinecraftInstanceTask;
import org.jackhuang.hmcl.modpack.Modpack;
import org.jackhuang.hmcl.modpack.ModpackConfiguration;
import org.jackhuang.hmcl.modpack.ModpackInstallTask;
import org.jackhuang.hmcl.modpack.ModpackInstaller;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jetbrains.annotations.Nullable;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/// Installs or updates a local MCBBS modpack using the mode selected at construction.
public final class McbbsModpackLocalInstallTask extends ModpackInstaller<@Nullable Void> {
    /// Archive containing the overrides.
    private final Path zipFile;
    /// Parsed modpack metadata.
    private final Modpack modpack;
    /// Modpack manifest used for completion.
    private final McbbsModpackManifest manifest;
    /// Previous modpack configuration when updating, or `null` for a new installation.
    private final @Nullable ModpackConfiguration<McbbsModpackManifest> config;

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
    /// @throws IllegalArgumentException if an update target belongs to another repository or has
    ///                                  no compatible configuration
    private McbbsModpackLocalInstallTask(
            DefaultDependencyManager dependencyManager,
            Path zipFile,
            Modpack modpack,
            McbbsModpackManifest manifest,
            GameInstanceID instanceId,
            @Nullable DefaultGameInstance updateTarget) {
        super(dependencyManager, instanceId, updateTarget);
        this.zipFile = zipFile;
        this.modpack = modpack;
        this.manifest = manifest;

        Path json = repository.getLayout().getModpackConfigurationFile(instanceId);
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
        this.config = config;
    }

    /// Reserves the target, installs game components and overrides, patches libraries,
    /// and completes remote MCBBS files.
    @Override
    public @Nullable Void execute(TaskExecutionContext context) throws Exception {
        DefaultGameBuilder builder = newGameBuilder();
        MinecraftInstanceTask<McbbsModpackManifest> instanceTask;
        try (Closeable ignored = builder::abort) {
            builder.enableIsolation();
            for (McbbsModpackManifest.Addon addon : manifest.getAddons()) {
                @Nullable GameComponentType componentType = GameComponentType.fromPatchId(addon.getId());
                if (componentType != null)
                    builder.component(componentType, addon.getVersion());
            }

            Path run = repository.getLayout().getInstanceRoot(instanceId);
            Path json = repository.getLayout().getModpackConfigurationFile(instanceId);
            instanceTask = new MinecraftInstanceTask<>(zipFile, Collections.singletonList("/overrides"), manifest,
                    McbbsModpackProvider.INSTANCE, modpack.getName(), modpack.getVersion(), json);
            context.runAll(List.of(
                    prepareBuild(context, builder),
                    new ModpackInstallTask<>(zipFile, run, Collections.singletonList("/overrides"), any -> true, config).withStage(InstallStage.MODPACK),
                    instanceTask.withStage(InstallStage.MODPACK)));
        }

        DefaultGameInstance instance = getInstalledInstance();
        GameInstanceManifest instanceManifest = instance.getManifest();
        @Nullable GameInstancePatch patch = updateTarget == null ? new GameInstancePatch(PATCH_NAME)
                : instanceManifest.getPatches().stream().filter(it -> PATCH_NAME.equals(it.id())).findFirst().orElse(null);

        List<Task<?>> completionTasks = new ArrayList<>(2);
        if (patch != null) {
            GameInstanceManifest patched = instanceManifest.addPatch(patch.withLibraries(manifest.getLibraries()));
            completionTasks.add(Task.runAsync(() -> {
                try (DefaultGameRepositoryDraft draft = repository.openDraft()) {
                    if (draft.getBaseSnapshot().findInstance(instanceId) != instance)
                        throw new IllegalStateException("Game instance has changed: " + instanceId);
                    draft.put(patched);
                    recordCommit(draft.commit().getInstance(instanceId));
                }
            }));
        }
        completionTasks.add(new McbbsModpackCompletionTask(dependencyManager, instance, instanceTask.resultNow()));
        context.runAll(completionTasks);
        return null;
    }

    /// Patch id used for libraries supplied by MCBBS packs.
    private static final String PATCH_NAME = "mcbbs";
}
