// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.modpack.curse;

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
import org.jackhuang.hmcl.util.io.CompressingUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.NetworkUtils;
import org.jetbrains.annotations.Nullable;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Install a downloaded CurseForge modpack.
///
/// @author huangyuhui
public final class CurseInstallTask extends Task<@Nullable Void> implements ModpackUpdateTask.TrackedUpdate {
    /// Whether this execution has reserved the target instance and started mutating it.
    private volatile boolean instanceModified;

    private final DefaultDependencyManager dependencyManager;
    private final DefaultGameRepository repository;

    /// Layout used to prepare the archive and configuration destinations.
    private final DefaultGameRepositoryLayout layout;
    private final Path zipFile;
    private final Modpack modpack;
    private final CurseManifest manifest;
    private final GameInstanceID instanceId;

    /// Existing instance selecting update mode, or `null` for a new installation.
    private final @Nullable DefaultGameInstance updateTarget;

    /// Optional remote icon URL supplied by the install source.
    private final @Nullable String iconUrl;

    /// Previous modpack configuration when updating, or `null` for a new installation.
    private final @Nullable ModpackConfiguration<CurseManifest> config;

    /// Keys of optional files the user chose not to install; `null` or empty means install all.
    private final @Nullable Set<String> excludedFiles;

    /// Validated extension of the scheduled icon download, or `null` when no icon is scheduled.
    private @Nullable String iconExt;

    /// Scheduled icon download corresponding to [#iconExt], or `null` when absent.
    private @Nullable Task<@Nullable Path> downloadIconTask;
    private final List<Task<?>> dependents = new ArrayList<>(4);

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

        dependents.add(new ModpackInstallTask<>(zipFile, run, Collections.singletonList(manifest.overrides()), any -> true, config).withStage(InstallStages.MODPACK));
        dependents.add(new MinecraftInstanceTask<>(zipFile, Collections.singletonList(manifest.overrides()), manifest, CurseModpackProvider.INSTANCE, manifest.name(), manifest.version(), json).withStage(InstallStages.MODPACK));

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

    private Set<String> getNewOverridesMods() throws IOException {
        Set<String> result = new HashSet<>();
        String overridesDir = manifest.overrides();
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
                List<Task<?>> tasks = new ArrayList<>(dependents.size() + 1);
                tasks.add(builder.buildAsync());
                tasks.addAll(dependents);
                context.checkCancellation();
                instanceModified = true;
                context.runAll(tasks);
            }

            Path root = layout.getInstanceRoot(instanceId);
            if (config != null) {
                Set<String> newOverridesMods = getNewOverridesMods();
                Set<CurseManifestFile> newManifestFiles = manifest.files() != null ? new HashSet<>(manifest.files()) : Collections.emptySet();

                // For update, remove mods not listed in new manifest.
                // ModpackConfiguration stored in modpack.json preserves the raw
                // CurseForge manifest where fileName is missing. CurseCompletionTask
                // resolves those file names and writes the enriched manifest to
                // manifest.json, so read from there when available.
                Path oldManifestFile = root.resolve("manifest.json");
                @Nullable List<CurseManifestFile> oldFiles = config.getManifest().files();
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
            context.run(new CurseCompletionTask(dependencyManager, repository.getInstance(instanceId), manifest, excludedFiles));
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
