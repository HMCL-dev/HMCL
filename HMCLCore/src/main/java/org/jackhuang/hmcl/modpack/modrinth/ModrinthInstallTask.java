// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.modpack.modrinth;

import com.google.gson.JsonParseException;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.DefaultGameBuilder;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.download.InstallStage;
import org.jackhuang.hmcl.game.*;
import org.jackhuang.hmcl.modpack.*;
import org.jackhuang.hmcl.task.CacheFileTask;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.NetworkUtils;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Installs or updates a Modrinth modpack from an archive.
public class ModrinthInstallTask extends Task<@Nullable Void> {
    /// Supplies component and mod downloads.
    private final DefaultDependencyManager dependencyManager;
    /// Target game repository.
    private final DefaultGameRepository repository;
    /// Archive containing the overrides.
    private final Path zipFile;
    /// Modpack manifest used for completion.
    private final ModrinthManifest manifest;
    /// Target instance id.
    private final GameInstanceID instanceId;
    /// Existing instance selecting update mode, or `null` for a new installation.
    private final @Nullable DefaultGameInstance updateTarget;
    /// Optional remote icon URL supplied by the install source.
    private final @Nullable String iconUrl;
    /// Previous modpack configuration when updating, or `null` for a new installation.
    private final @Nullable ModpackConfiguration<ModrinthManifest> config;
    /// Keys of optional files the user chose not to install; `null` or empty means install all.
    private final @Nullable @Unmodifiable Set<String> excludedFiles;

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
    /// @throws IllegalArgumentException if an update target belongs to another repository or has
    ///                                  no compatible configuration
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
        this.repository = dependencyManager.getGameRepository();
        this.zipFile = zipFile;
        this.manifest = manifest;
        this.instanceId = instanceId;
        this.updateTarget = updateTarget;
        this.iconUrl = iconUrl;
        this.excludedFiles = excludedFiles == null ? null : Set.copyOf(excludedFiles);
        if (this.updateTarget != null) {
            dependencyManager.validateGameInstance(this.updateTarget);
        }

        Path json = repository.getLayout().getModpackConfigurationFile(instanceId);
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
    }

    /// Reserves the target, installs game components and overrides, reconciles metadata,
    /// and downloads missing Modrinth files.
    @Override
    public @Nullable Void execute(TaskExecutionContext context) throws Exception {
        // Open the builder outside the cleanup catch so rejecting an existing id never deletes it.
        DefaultGameBuilder builder = updateTarget == null
                ? dependencyManager.newGameBuilder(instanceId)
                : dependencyManager.newGameBuilder(updateTarget);
        try {
            @Nullable String iconExt = null;
            @Nullable Task<@Nullable Path> downloadIconTask = null;
            try (Closeable ignored = builder::abort) {
                builder.enableIsolation()
                        .component(GameComponentType.GAME, manifest.getGameVersion());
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

                Path run = repository.getLayout().getInstanceRoot(instanceId);
                Path json = repository.getLayout().getModpackConfigurationFile(instanceId);
                @Unmodifiable List<String> subDirectories = List.of("/client-overrides", "/overrides");
                List<Task<?>> tasks = new ArrayList<>(4);
                tasks.add(builder.buildAsync());
                tasks.add(new ModpackInstallTask<>(zipFile, run, subDirectories, any -> true, config).withStage(InstallStage.MODPACK));
                tasks.add(new MinecraftInstanceTask<>(zipFile, subDirectories, manifest, ModrinthModpackProvider.INSTANCE, manifest.getName(), manifest.getVersionId(), json).withStage(InstallStage.MODPACK));

                @Nullable WebURL iconUri = NetworkUtils.toWebURLOrNull(iconUrl);
                if (iconUri != null) {
                    String ext = FileUtils.getExtension(StringUtils.substringAfter(iconUri.getPath(), '/')).toLowerCase(Locale.ROOT);
                    if (Modpack.SUPPORTED_ICON_EXTS.contains(ext)) {
                        iconExt = ext;
                        DownloadProvider downloadProvider = dependencyManager.getDownloadProvider();
                        downloadIconTask = new CacheFileTask(downloadProvider.getDownloadCandidates(iconUrl));
                        tasks.add(downloadIconTask);
                    }
                }

                context.runAll(tasks);
            }

            DefaultGameInstance instance = repository.getInstance(instanceId);
            Path root = instance.getInstanceRoot();
            if (config != null) {
                // For update, remove mods not listed in new manifest.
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

            if (iconExt != null
                    && downloadIconTask != null
                    && Modpack.SUPPORTED_ICON_NAMES.stream().map(root::resolve).allMatch(Files::notExists)) {
                try {
                    @Nullable Path iconFile = downloadIconTask.resultNowOrNull();
                    if (iconFile != null) {
                        Files.copy(iconFile, root.resolve("icon." + iconExt));
                    }
                } catch (Exception e) {
                    LOG.warning("Failed to copy modpack icon", e);
                }
            }

            context.run(new ModrinthCompletionTask(dependencyManager, instance, manifest, excludedFiles));
            return null;
        } catch (Throwable failure) {
            if (updateTarget == null && !(failure instanceof ModpackCompletionException)) {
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
