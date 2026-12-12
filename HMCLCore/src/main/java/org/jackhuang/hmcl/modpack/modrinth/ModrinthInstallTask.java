// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.modpack.modrinth;

import com.google.gson.JsonParseException;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.DefaultGameBuilder;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.download.InstallStages;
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

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

public class ModrinthInstallTask extends Task<@Nullable Void> implements ModpackUpdateTask.TrackedUpdate {
    /// Whether this execution has reserved the target instance and started mutating it.
    private volatile boolean instanceModified;

    private final DefaultDependencyManager dependencyManager;
    private final DefaultGameRepository repository;

    /// Layout used to prepare the archive and configuration destinations.
    private final DefaultGameRepositoryLayout layout;
    private final Path zipFile;
    private final Modpack modpack;
    private final ModrinthManifest manifest;
    private final GameInstanceID instanceId;

    /// Existing instance selecting update mode, or `null` for a new installation.
    private final @Nullable DefaultGameInstance updateTarget;

    /// Optional remote icon URL supplied by the install source.
    private final @Nullable String iconUrl;

    /// Previous modpack configuration when updating, or `null` for a new installation.
    private final @Nullable ModpackConfiguration<ModrinthManifest> config;

    /// Keys of optional files the user chose not to install; `null` or empty means install all.
    private final @Nullable Set<String> excludedFiles;

    /// Validated extension of the scheduled icon download, or `null` when no icon is scheduled.
    private @Nullable String iconExt;

    /// Scheduled icon download corresponding to [#iconExt], or `null` when absent.
    private @Nullable Task<@Nullable Path> downloadIconTask;
    private final List<Task<?>> dependents = new ArrayList<>(4);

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
    ///                               cannot be reserved, or another repository draft is open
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
        this.zipFile = zipFile;
        this.modpack = modpack;
        this.manifest = manifest;
        this.instanceId = instanceId;
        this.updateTarget = updateTarget;
        this.iconUrl = iconUrl;
        this.excludedFiles = excludedFiles == null ? null : Set.copyOf(excludedFiles);
        this.repository = dependencyManager.getGameRepository();
        if (this.updateTarget != null) {
            dependencyManager.validateGameInstance(this.updateTarget);
        }
        this.layout = repository.getLayout();
        Path run = layout.getInstanceRoot(instanceId);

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

        List<String> subDirectories = Arrays.asList("/client-overrides", "/overrides");
        dependents.add(new ModpackInstallTask<>(zipFile, run, subDirectories, any -> true, config).withStage(InstallStages.MODPACK));
        dependents.add(new MinecraftInstanceTask<>(zipFile, subDirectories, manifest, ModrinthModpackProvider.INSTANCE, manifest.getName(), manifest.getVersionId(), json).withStage(InstallStages.MODPACK));

        @Nullable WebURL iconUri = NetworkUtils.toWebURLOrNull(iconUrl);
        if (iconUri != null) {
            String ext = FileUtils.getExtension(StringUtils.substringAfter(iconUri.getPath(), '/')).toLowerCase(Locale.ROOT);
            if (Modpack.SUPPORTED_ICON_EXTS.contains(ext)) {
                iconExt = ext;

                DownloadProvider downloadProvider = dependencyManager.getDownloadProvider();
                dependents.add(downloadIconTask = new CacheFileTask(downloadProvider.getDownloadCandidates(iconUrl)));
            }
        }
    }

    @Override
    public @Nullable Void execute(TaskExecutionContext context) throws Exception {
        boolean newInstallationReserved = false;
        try {
            try (DefaultGameBuilder builder = this.updateTarget == null
                    ? dependencyManager.newGameBuilder(instanceId)
                    : dependencyManager.newGameBuilder(this.updateTarget);
                 Closeable cleanup = builder::abort) {
                builder.checkLayout(layout);
                newInstallationReserved = this.updateTarget == null;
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
                List<Task<?>> tasks = new ArrayList<>(dependents.size() + 1);
                tasks.add(builder.buildAsync());
                tasks.addAll(dependents);
                context.checkCancellation();
                instanceModified = true;
                context.runAll(tasks);
            }

            Path root = layout.getInstanceRoot(instanceId);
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
            @Nullable Task<@Nullable Path> iconTask = downloadIconTask;
            if (iconExtension != null
                    && iconTask != null
                    && Modpack.SUPPORTED_ICON_NAMES.stream().map(root::resolve).allMatch(Files::notExists)) {
                try {
                    @Nullable Path iconFile = iconTask.resultNowOrNull();
                    if (iconFile != null) {
                        Files.copy(iconFile, root.resolve("icon." + iconExtension));
                    }
                } catch (Exception e) {
                    LOG.warning("Failed to copy modpack icon", e);
                }
            }

            // The game builder runs as a dependent and registers the instance before this phase.
            context.run(new ModrinthCompletionTask(dependencyManager, repository.getInstance(instanceId), manifest, excludedFiles));
            return null;
        } catch (Throwable ex) {
            if (newInstallationReserved && repository.getLayout() == layout && !(ex instanceof ModpackCompletionException)) {
                try {
                    repository.removeInstanceFromDisk(instanceId);
                } catch (Throwable cleanupFailure) {
                    ex.addSuppressed(cleanupFailure);
                }
            }
            throw ex;
        }
    }

    /// {@inheritDoc}
    @Override
    public boolean hasModifiedInstance() {
        return instanceModified;
    }
}
