// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.modpack.server;

import com.google.gson.JsonParseException;
import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.DefaultGameBuilder;
import org.jackhuang.hmcl.game.*;
import org.jackhuang.hmcl.modpack.ModpackConfiguration;
import org.jackhuang.hmcl.modpack.ModpackUpdateTask;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jetbrains.annotations.Nullable;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;

/// Installs or updates a remote server modpack using the mode selected at construction.
public class ServerModpackRemoteInstallTask extends Task<@Nullable Void> implements ModpackUpdateTask.TrackedUpdate {
    /// Whether this execution has reserved the target instance and started mutating it.
    private volatile boolean instanceModified;

    private final GameInstanceID instanceId;

    /// Existing instance selecting update mode, or `null` for a new installation.
    private final @Nullable DefaultGameInstance updateTarget;

    private final DefaultDependencyManager dependency;
    private final DefaultGameRepository repository;

    /// Layout captured when this installation or update task was created.
    private final DefaultGameRepositoryLayout layout;
    private final ServerModpackManifest manifest;

    /// Whether this execution reserved a previously absent instance root.
    private boolean newInstallationReserved;

    /// Creates a task that installs a new remote server modpack instance.
    ///
    /// @param dependencyManager the dependency manager for the target repository
    /// @param manifest          the remote server modpack manifest
    /// @param instanceId        the id of the new instance
    /// @throws IllegalStateException if the target cannot be reserved or another repository draft
    ///                               is open
    public ServerModpackRemoteInstallTask(
            DefaultDependencyManager dependencyManager,
            ServerModpackManifest manifest,
            GameInstanceID instanceId) {
        this(dependencyManager, manifest, instanceId, null);
    }

    /// Creates a task that updates an existing remote server modpack instance.
    ///
    /// @param dependencyManager the dependency manager for the target repository
    /// @param manifest          the remote server modpack manifest
    /// @param instance          the existing instance to update
    /// @throws IllegalArgumentException if `instance` belongs to another repository, has no
    ///                                  modpack configuration, or records another provider type
    /// @throws IllegalStateException    if `instance` is not the exact currently published object
    ///                                  or another repository draft is open
    public ServerModpackRemoteInstallTask(
            DefaultDependencyManager dependencyManager,
            ServerModpackManifest manifest,
            DefaultGameInstance instance) {
        this(dependencyManager, manifest, instance.getId(), instance);
    }

    /// Creates a remote server modpack task in the mode selected by `updateTarget`.
    ///
    /// @param dependencyManager the dependency manager for the target repository
    /// @param manifest          the remote server modpack manifest
    /// @param instanceId        the target instance id
    /// @param updateTarget      the existing instance selecting update mode, or `null` for install
    /// @throws IllegalArgumentException if an update target has no compatible configuration
    /// @throws IllegalStateException    if the target cannot be reserved, an update target is not
    ///                                  the exact published object, or another draft is open
    private ServerModpackRemoteInstallTask(
            DefaultDependencyManager dependencyManager,
            ServerModpackManifest manifest,
            GameInstanceID instanceId,
            @Nullable DefaultGameInstance updateTarget) {
        this.instanceId = instanceId;
        this.updateTarget = updateTarget;
        this.dependency = dependencyManager;
        this.repository = dependencyManager.getGameRepository();
        if (this.updateTarget != null) {
            dependencyManager.validateGameInstance(this.updateTarget);
        }
        this.manifest = manifest;
        this.layout = repository.getLayout();

        Path json = layout.getModpackConfigurationFile(instanceId);
        if (this.updateTarget != null && Files.notExists(json))
            throw new IllegalArgumentException("Instance " + instanceId + " is not a Server modpack. Cannot update this instance.");

        try {
            if (this.updateTarget != null && Files.exists(json)) {
                @Nullable ModpackConfiguration<ServerModpackManifest> config = JsonUtils.fromJsonFile(json, ModpackConfiguration.typeOf(ServerModpackManifest.class));

                if (config == null || !MODPACK_TYPE.equals(config.getType()))
                    throw new IllegalArgumentException("Instance " + instanceId + " is not a Server modpack. Cannot update this instance.");
            }
        } catch (JsonParseException | IOException ignore) {
        }
    }

    @Override
    public @Nullable Void execute(TaskExecutionContext context) throws Exception {
        try (DefaultGameBuilder builder = this.updateTarget == null
                ? dependency.newGameBuilder(instanceId)
                : dependency.newGameBuilder(this.updateTarget);
             Closeable cleanup = builder::abort) {
            builder.checkLayout(layout);
            newInstallationReserved = this.updateTarget == null;
            builder.enableIsolation();
            for (ServerModpackManifest.Addon addon : manifest.getAddons()) {
                @Nullable GameComponentType componentType = GameComponentType.fromPatchId(addon.getId());
                if (componentType != null)
                    builder.component(componentType, addon.getVersion());
            }
            Task<?> buildTask = builder.buildAsync();
            context.checkCancellation();
            instanceModified = true;
            context.run(buildTask);
        }
        DefaultGameInstance installed = repository.getInstance(instanceId);
        if (installed.getLayout() != layout) {
            throw new IllegalStateException("Game directory has changed: " + instanceId);
        }
        context.run(new ServerModpackCompletionTask(
                dependency,
                installed,
                new ModpackConfiguration<>(manifest, MODPACK_TYPE, manifest.getName(), manifest.getVersion(), Collections.emptyList())));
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
            repository.removeInstanceFromDisk(instanceId);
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

    public static final String MODPACK_TYPE = "Server";
}
