// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.modpack.curse;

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
import org.jackhuang.hmcl.util.io.CompressingUtils;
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

/// Installs or updates a CurseForge modpack in the layout selected for the installation or update target.
///
/// @author huangyuhui
@NotNullByDefault
public final class CurseInstallTask extends Task<@Nullable Void> {

    /// Resolves the game components and missing pack files.
    private final DefaultDependencyManager dependencyManager;
    /// Repository in which the builder reserves the instance.
    private final DefaultGameRepository repository;
    /// Layout owning the installation files and failure cleanup; captured from the repository for installs or from the update target.
    private final DefaultGameRepositoryLayout layout;
    /// Archive containing the overrides.
    private final Path zipFile;
    /// Manifest to persist and complete after the game build.
    private final CurseManifest manifest;
    /// Installation target within the captured layout.
    private final GameInstanceID instanceId;

    /// Existing instance selecting update mode, or `null` for a new installation.
    private final @Nullable DefaultGameInstance updateTarget;

    /// Previous modpack configuration when updating, or `null` for a new installation.
    private final @Nullable ModpackConfiguration<CurseManifest> config;

    /// Keys of optional files the user chose not to install; `null` or empty means install all.
    private final @Nullable @Unmodifiable Set<String> excludedFiles;

    /// Validated extension of the scheduled icon download, or `null` when no icon is scheduled.
    private @Nullable String iconExt;

    /// Scheduled icon download corresponding to [#iconExt], or `null` when absent.
    private @Nullable Task<Path> downloadIconTask;
    /// Builds and publishes the game instance before completion begins.
    private final Task<?> buildGameTask;
    /// Game build, overrides, configuration, and optional icon download.
    private final List<Task<?>> dependents = new ArrayList<>(4);
    /// Completion work scheduled after the manifest is written.
    private final List<Task<?>> dependencies = new ArrayList<>(1);

    /// Creates a task that installs a new CurseForge modpack instance.
    ///
    /// @param dependencyManager the dependency manager for the target repository
    /// @param zipFile           the CurseForge modpack archive
    /// @param modpack           the parsed modpack metadata
    /// @param manifest          the CurseForge manifest
    /// @param instanceId        the id of the new instance
    /// @param iconUrl           the optional icon URL, or `null`
    /// @param excludedFiles   keys of optional files the user chose not to install; `null` or empty means
    ///                          install all files. When non-null, must not contain `null` elements.
    /// @throws IllegalStateException if the target cannot be reserved or another repository draft
    ///                               is open
    public CurseInstallTask(
            DefaultDependencyManager dependencyManager,
            Path zipFile,
            Modpack modpack,
            CurseManifest manifest,
            GameInstanceID instanceId,
            @Nullable String iconUrl,
            @Nullable Set<String> excludedFiles) {
        this(dependencyManager, zipFile, modpack, manifest, instanceId, null, iconUrl, excludedFiles);
    }

    /// Creates a task that updates an existing CurseForge modpack instance.
    ///
    /// @param dependencyManager the dependency manager for the target repository
    /// @param zipFile           the CurseForge modpack archive
    /// @param modpack           the parsed modpack metadata
    /// @param manifest          the CurseForge manifest
    /// @param instance          the existing instance to update
    /// @param iconUrl           the optional icon URL, or `null`
    /// @param excludedFiles   keys of optional files the user chose not to install; `null` or empty means
    ///                          install all files. When non-null, must not contain `null` elements.
    /// @throws IllegalArgumentException if `instance` belongs to another repository, has no
    ///                                  modpack configuration, or records another provider type
    /// @throws IllegalStateException    if `instance` is not the exact currently published object
    ///                                  or another repository draft is open
    public CurseInstallTask(
            DefaultDependencyManager dependencyManager,
            Path zipFile,
            Modpack modpack,
            CurseManifest manifest,
            DefaultGameInstance instance,
            @Nullable String iconUrl,
            @Nullable Set<String> excludedFiles) {
        this(dependencyManager, zipFile, modpack, manifest, instance.getId(), instance, iconUrl, excludedFiles);
    }

    /// Creates a CurseForge installation task in the mode selected by `updateTarget`.
    ///
    /// @param dependencyManager the dependency manager for the target repository
    /// @param zipFile           the CurseForge modpack archive
    /// @param modpack           the parsed modpack metadata
    /// @param manifest          the CurseForge manifest
    /// @param instanceId        the target instance id
    /// @param updateTarget      the existing instance selecting update mode, or `null` for install
    /// @param iconUrl           the optional icon URL, or `null`
    /// @param excludedFiles   keys of optional files the user chose not to install; `null` or empty means
    ///                          install all files. When non-null, must not contain `null` elements.
    /// @throws IllegalArgumentException if an update target has no compatible configuration
    /// @throws IllegalStateException    if the target cannot be reserved, an update target is not
    ///                                  the exact published object, or another draft is open
    private CurseInstallTask(
            DefaultDependencyManager dependencyManager,
            Path zipFile,
            Modpack modpack,
            CurseManifest manifest,
            GameInstanceID instanceId,
            @Nullable DefaultGameInstance updateTarget,
            @Nullable String iconUrl,
            @Nullable Set<String> excludedFiles) {
        this.dependencyManager = dependencyManager;
        this.zipFile = zipFile;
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
            throw new IllegalArgumentException("Instance " + instanceId + " is not a Curse modpack. Cannot update this instance.");

        @Nullable ModpackConfiguration<CurseManifest> config = null;
        try {
            if (this.updateTarget != null && Files.exists(json)) {
                config = JsonUtils.fromJsonFile(json, ModpackConfiguration.typeOf(CurseManifest.class));

                if (config == null || !CurseModpackProvider.INSTANCE.getName().equals(config.getType()))
                    throw new IllegalArgumentException("Instance " + instanceId + " is not a Curse modpack. Cannot update this instance.");
            }
        } catch (JsonParseException | IOException ignore) {
        }
        this.config = config;

        @Unmodifiable List<String> overrides = Collections.singletonList(manifest.overrides());
        dependents.add(new ModpackInstallTask<>(zipFile, layout.getInstanceRoot(instanceId), overrides, any -> true, config).withStage(InstallStage.MODPACK));
        dependents.add(new MinecraftInstanceTask<>(zipFile, overrides, manifest, CurseModpackProvider.INSTANCE, manifest.name(), manifest.version(), json).withStage(InstallStage.MODPACK));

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
                throw new IllegalStateException("Game directory changed before CurseForge installation");
            builder.enableIsolation()
                    .component(GameComponentType.GAME, manifest.minecraft().gameVersion());
            for (CurseManifestModLoader modLoader : manifest.minecraft().modLoaders()) {
                if (modLoader.id().startsWith("forge-")) {
                    builder.component(GameComponentType.FORGE, modLoader.id().substring("forge-".length()));
                } else if (modLoader.id().startsWith("fabric-")) {
                    builder.component(GameComponentType.FABRIC, modLoader.id().substring("fabric-".length()));
                } else if (modLoader.id().startsWith("neoforge-")) {
                    builder.component(GameComponentType.NEO_FORGE, modLoader.id().substring("neoforge-".length()));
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
                LOG.warning("Failed to remove incomplete CurseForge installation " + instanceId, e);
            }
            return;
        }

        try {
            repository.removeInstanceFromDisk(instanceId, layout);
        } catch (IllegalStateException e) {
            LOG.warning("Failed to remove incomplete CurseForge installation " + instanceId, e);
        }
    }

    /// Returns the tasks that prepare the instance before the manifest is written.
    @Override
    public Collection<Task<?>> getDependents() {
        return dependents;
    }

    /// Returns the completion tasks scheduled by [#execute()].
    @Override
    public Collection<Task<?>> getDependencies() {
        return dependencies;
    }

    /// Collects mod paths supplied by the new overrides so the update preserves them.
    private Set<String> getNewOverridesMods() throws IOException {
        Set<String> result = new HashSet<>();
        @Nullable String overridesDir = manifest.overrides();
        if (StringUtils.isBlank(overridesDir)) {
            return result;
        }

        String pathPrefix = StringUtils.addSuffix(FileUtils.normalizePath(overridesDir), "/");
        try (var reader = CompressingUtils.openZipFile(zipFile)) {
            for (var entry : reader.getEntries()) {
                String normalizedPath = FileUtils.normalizePath(entry.getName());
                if (!normalizedPath.startsWith(pathPrefix)) {
                    continue;
                }
                String relativePath = normalizedPath.substring(pathPrefix.length());
                if (relativePath.startsWith("mods/") && !entry.isDirectory()) {
                    result.add(relativePath);
                }
            }
        }
        return result;
    }

    /// Reconciles installed mods and schedules completion for the instance published by the builder.
    ///
    /// @throws IllegalStateException if the repository has changed layouts
    /// @throws NoSuchGameInstanceException if the built instance is no longer registered
    /// @throws IOException if the archive cannot be read or installed files cannot be updated
    @Override
    public void execute() throws Exception {
        DefaultGameRepositorySnapshot snapshot = repository.getSnapshot();
        if (snapshot.getLayout() != layout)
            throw new IllegalStateException("Game directory changed before CurseForge installation");
        DefaultGameInstance instance = snapshot.getInstance(instanceId);
        Path root = instance.getInstanceRoot();
        if (config != null) {
            Set<String> newOverridesMods = getNewOverridesMods();
            Set<CurseManifestFile> newManifestFiles = manifest.files() != null ? new HashSet<>(manifest.files()) : Collections.emptySet();

            // For update, remove mods not listed in new manifest.
            // ModpackConfiguration stored in modpack.json preserves the raw
            // CurseForge manifest where fileName is missing. CurseCompletionTask
            // resolves those file names and writes the enriched manifest to
            // manifest.json, so read from there when available.
            Path oldManifestFile = root.resolve("manifest.json");
            @Nullable @Unmodifiable List<CurseManifestFile> oldFiles = config.getManifest().files();
            if (Files.exists(oldManifestFile)) {
                try {
                    @Nullable CurseManifest oldManifest = JsonUtils.fromJsonFile(oldManifestFile, CurseManifest.class);
                    if (oldManifest != null) {
                        oldFiles = oldManifest.files();
                    }
                } catch (IOException | JsonParseException ignored) {
                }
            }
            if (oldFiles == null) {
                oldFiles = Collections.emptyList();
            }
            for (CurseManifestFile oldCurseManifestFile : oldFiles) {
                if (StringUtils.isBlank(oldCurseManifestFile.fileName())) continue;
                String relativePath = "mods/" + oldCurseManifestFile.fileName();
                Path oldFile = root.resolve(relativePath);
                if (Files.notExists(oldFile)) continue;
                if (!newManifestFiles.contains(oldCurseManifestFile) && !newOverridesMods.contains(relativePath))
                    Files.deleteIfExists(oldFile);
            }
        }

        Files.createDirectories(root);
        JsonUtils.writeToJsonFile(root.resolve("manifest.json"), manifest);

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

        dependencies.add(new CurseCompletionTask(dependencyManager, instance, manifest, excludedFiles));
    }
}
