// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.modpack.modrinth;

import com.google.gson.JsonParseException;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.download.GameBuilder;
import org.jackhuang.hmcl.download.InstallStage;
import org.jackhuang.hmcl.game.*;
import org.jackhuang.hmcl.modpack.*;
import org.jackhuang.hmcl.task.CacheFileTask;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.NetworkUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Installs or updates a Modrinth pack in the layout selected for the installation or update target.
@NotNullByDefault
public class ModrinthInstallTask extends Task<@Nullable Void> {

    /// Builds the game and resolves missing pack files.
    private final DefaultDependencyManager dependencyManager;
    /// Repository in which the builder reserves the installation target.
    private final DefaultGameRepository repository;
    /// Index to persist before downloading missing files.
    private final ModrinthManifest manifest;
    /// Target id within the captured layout.
    private final GameInstanceID instanceId;

    /// Existing instance selecting update mode, or `null` for a new installation.
    private final @Nullable DefaultGameInstance updateTarget;

    /// Layout owning the installation files and failure cleanup; captured from the repository for installs or from the update target.
    private final DefaultGameRepositoryLayout layout;

    /// Previous modpack configuration when updating, or `null` for a new installation.
    private final @Nullable ModpackConfiguration<ModrinthManifest> config;

    /// Keys of optional files the user chose not to install; `null` or empty means install all.
    private final @Nullable @Unmodifiable Set<String> excludedFiles;

    /// Validated extension of the scheduled icon download, or `null` when no icon is scheduled.
    private @Nullable String iconExt;

    /// Scheduled icon download corresponding to [#iconExt], or `null` when absent.
    private @Nullable Task<Path> downloadIconTask;
    /// Builds and publishes the game instance before completion begins.
    private final Task<?> buildGameTask;
    /// Game build, override extraction, configuration, and optional icon download.
    private final List<Task<?>> dependents = new ArrayList<>(4);
    /// Completion work scheduled after the index is written.
    private final List<Task<?>> dependencies = new ArrayList<>(1);

    /// Creates a task that installs a new Modrinth modpack instance.
    ///
    /// @param dependencyManager the dependency manager for the target repository
    /// @param zipFile           the Modrinth modpack archive
    /// @param modpack           the parsed modpack metadata
    /// @param manifest          the Modrinth index
    /// @param instanceId        the id of the new instance
    /// @param iconUrl           the optional icon URL, or `null`
    /// @param excludedFiles   keys of optional files the user chose not to install; `null` or empty means
    ///                          install all files. When non-null, must not contain `null` elements.
    /// @throws IllegalStateException if the manifest declares an unsupported mod loader, the target
    ///                               cannot be reserved in the captured layout, or another repository draft is open
    public ModrinthInstallTask(
            DefaultDependencyManager dependencyManager,
            Path zipFile,
            Modpack modpack,
            ModrinthManifest manifest,
            GameInstanceID instanceId,
            @Nullable String iconUrl,
            @Nullable Set<String> excludedFiles) {
        this(dependencyManager, zipFile, modpack, manifest, instanceId, null, iconUrl, excludedFiles);
    }

    /// Creates a task that updates an existing Modrinth modpack instance.
    ///
    /// @param dependencyManager the dependency manager for the target repository
    /// @param zipFile           the Modrinth modpack archive
    /// @param modpack           the parsed modpack metadata
    /// @param manifest          the Modrinth index
    /// @param instance          the existing instance to update
    /// @param iconUrl           the optional icon URL, or `null`
    /// @param excludedFiles   keys of optional files the user chose not to install; `null` or empty means
    ///                          install all files. When non-null, must not contain `null` elements.
    /// @throws IllegalArgumentException if `instance` belongs to another repository, has no
    ///                                  modpack configuration, or records another provider type
    /// @throws IllegalStateException    if the manifest declares an unsupported mod loader,
    ///                                  `instance` is not the exact currently published object, or
    ///                                  another repository draft is open
    public ModrinthInstallTask(
            DefaultDependencyManager dependencyManager,
            Path zipFile,
            Modpack modpack,
            ModrinthManifest manifest,
            DefaultGameInstance instance,
            @Nullable String iconUrl,
            @Nullable Set<String> excludedFiles) {
        this(dependencyManager, zipFile, modpack, manifest, instance.getId(), instance, iconUrl, excludedFiles);
    }

    /// Creates a Modrinth installation task in the mode selected by `updateTarget`.
    ///
    /// @param dependencyManager the dependency manager for the target repository
    /// @param zipFile           the Modrinth modpack archive
    /// @param modpack           the parsed modpack metadata
    /// @param manifest          the Modrinth index
    /// @param instanceId        the target instance id
    /// @param updateTarget      the existing instance selecting update mode, or `null` for install
    /// @param iconUrl           the optional icon URL, or `null`
    /// @param excludedFiles   keys of optional files the user chose not to install; `null` or empty means
    ///                          install all files. When non-null, must not contain `null` elements.
    /// @throws IllegalArgumentException if an update target has no compatible configuration
    /// @throws IllegalStateException    if the manifest declares an unsupported mod loader, the
    ///                                  target cannot be reserved, an update target is not the exact
    ///                                  published object, or another draft is open
    private ModrinthInstallTask(
            DefaultDependencyManager dependencyManager,
            Path zipFile,
            Modpack modpack,
            ModrinthManifest manifest,
            GameInstanceID instanceId,
            @Nullable DefaultGameInstance updateTarget,
            @Nullable String iconUrl,
            @Nullable Set<String> excludedFiles) {
        this.dependencyManager = dependencyManager;
        this.manifest = manifest;
        this.instanceId = instanceId;
        this.updateTarget = updateTarget;
        this.excludedFiles = excludedFiles == null ? null : Set.copyOf(excludedFiles);
        this.repository = dependencyManager.getGameRepository();
        if (this.updateTarget != null) {
            dependencyManager.validateGameInstance(this.updateTarget);
        }
        this.layout = updateTarget == null ? repository.getLayout() : updateTarget.getLayout();

        Path json = layout.getModpackConfigurationFile(instanceId);
        if (this.updateTarget != null && Files.notExists(json))
            throw new IllegalArgumentException("Instance " + instanceId + " is not a Modrinth modpack. Cannot update this instance.");

        @Nullable ModpackConfiguration<ModrinthManifest> config = null;
        try {
            if (this.updateTarget != null && Files.exists(json)) {
                config = JsonUtils.fromJsonFile(json, ModpackConfiguration.typeOf(ModrinthManifest.class));

                if (config == null || !ModrinthModpackProvider.INSTANCE.getName().equals(config.getType()))
                    throw new IllegalArgumentException("Instance " + instanceId + " is not a Modrinth modpack. Cannot update this instance.");
            }
        } catch (JsonParseException | IOException ignore) {
        }
        this.config = config;

        @Unmodifiable List<String> subDirectories = List.of("/client-overrides", "/overrides");
        dependents.add(new ModpackInstallTask<>(zipFile, layout.getInstanceRoot(instanceId), subDirectories, any -> true, config).withStage(InstallStage.MODPACK));
        dependents.add(new MinecraftInstanceTask<>(zipFile, subDirectories, manifest, ModrinthModpackProvider.INSTANCE, manifest.getName(), manifest.getVersionId(), json).withStage(InstallStage.MODPACK));

        @Nullable WebURL iconUri = NetworkUtils.toWebURLOrNull(iconUrl);
        if (iconUri != null) {
            String ext = FileUtils.getExtension(StringUtils.substringAfter(iconUri.getPath(), '/')).toLowerCase(Locale.ROOT);
            if (Modpack.SUPPORTED_ICON_EXTS.contains(ext)) {
                iconExt = ext;

                DownloadProvider downloadProvider = dependencyManager.getDownloadProvider();
                dependents.add(downloadIconTask = new CacheFileTask(downloadProvider.getDownloadCandidates(iconUrl)));
            }
        }

        try (GameBuilder builder = this.updateTarget == null
                ? dependencyManager.newGameBuilder(instanceId)
                : dependencyManager.newGameBuilder(this.updateTarget)) {
            if (repository.getLayout() != layout)
                throw new IllegalStateException("Game directory changed before modpack installation");
            builder.enableIsolation();
            builder.component(GameComponentType.GAME, manifest.getGameVersion());
            for (Map.Entry<String, String> modLoader : manifest.getDependencies().entrySet()) {
                switch (modLoader.getKey()) {
                    case "minecraft":
                        break;
                    case "forge":
                        builder.component(GameComponentType.FORGE, modLoader.getValue());
                        break;
                    case "neoforge":
                    // https://github.com/HMCL-dev/HMCL/pull/5170
                    case "neo-forge":
                        builder.component(GameComponentType.NEO_FORGE, modLoader.getValue());
                        break;
                    case "fabric-loader":
                        builder.component(GameComponentType.FABRIC, modLoader.getValue());
                        break;
                    case "quilt-loader":
                        builder.component(GameComponentType.QUILT, modLoader.getValue());
                        break;
                    default:
                        throw new IllegalStateException("Unsupported mod loader " + modLoader.getKey());
                }
            }
            this.buildGameTask = builder.buildAsync();
            dependents.add(0, this.buildGameTask);
        }

        if (updateTarget == null) {
            onDone().register(event -> {
                if (event.isFailed() && !(getException() instanceof ModpackCompletionException)) {
                    cleanupFailedInstallation();
                }
            });
        }
    }

    /// Removes an incomplete new installation only if it still owns the instance entry in its layout.
    private void cleanupFailedInstallation() {
        if (repository.getLayout() != layout)
            return;

        if (buildGameTask.resultNowOrNull() instanceof DefaultGameInstance installed) {
            try (DefaultGameRepositoryDraft cleanup = repository.openDraft()) {
                DefaultGameRepositorySnapshot base = cleanup.getBaseSnapshot();
                if (base.getLayout() != layout || base.findInstance(instanceId) != installed)
                    return;
                cleanup.remove(instanceId);
                cleanup.commit();
            } catch (IOException | IllegalStateException e) {
                LOG.warning("Failed to remove incomplete Modrinth installation " + instanceId, e);
            }
            return;
        }

        try {
            repository.removeInstanceFromDisk(instanceId, layout);
        } catch (IllegalStateException e) {
            LOG.warning("Failed to remove incomplete Modrinth installation " + instanceId, e);
        }
    }

    /// Returns the tasks that prepare the instance before the index is written.
    @Override
    public Collection<Task<?>> getDependents() {
        return dependents;
    }

    /// Returns the completion tasks scheduled by [#execute()].
    @Override
    public Collection<Task<?>> getDependencies() {
        return dependencies;
    }

    /// Writes the index and schedules completion for the instance registered by the game builder.
    ///
    /// @throws IllegalStateException if the repository layout has been replaced
    /// @throws NoSuchGameInstanceException if the built instance is no longer registered
    /// @throws IOException if the index or installed files cannot be updated
    @Override
    public void execute() throws Exception {
        DefaultGameRepositorySnapshot snapshot = repository.getSnapshot();
        if (snapshot.getLayout() != layout)
            throw new IllegalStateException("Game directory changed before modpack installation");
        DefaultGameInstance instance = snapshot.getInstance(instanceId);
        Path root = instance.getInstanceRoot();
        if (config != null) {
            // For update, remove mods not listed in new manifest
            for (ModrinthManifest.File oldManifestFile : config.getManifest().getFiles()) {
                Path oldFile = root.resolve(oldManifestFile.path());
                if (!Files.exists(oldFile)) continue;
                if (manifest.getFiles().stream().noneMatch(oldManifestFile::equals)) {
                    Files.deleteIfExists(oldFile);
                }
            }
        }

        Files.createDirectories(root);
        JsonUtils.writeToJsonFile(root.resolve("modrinth.index.json"), manifest);

        @Nullable String iconExtension = iconExt;
        @Nullable Task<Path> iconTask = downloadIconTask;
        if (iconExtension != null
                && iconTask != null
                && Modpack.SUPPORTED_ICON_NAMES.stream().map(root::resolve).allMatch(Files::notExists)) {
            try {
                Files.copy(iconTask.resultNow(), root.resolve("icon." + iconExtension));
            } catch (Exception e) {
                LOG.warning("Failed to copy modpack icon", e);
            }
        }

        dependencies.add(new ModrinthCompletionTask(dependencyManager, instance, manifest, excludedFiles));
    }
}
