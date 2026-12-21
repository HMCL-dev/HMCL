// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.modpack.curse;

import com.google.gson.JsonParseException;
import org.jackhuang.hmcl.addon.RemoteAddon;
import org.jackhuang.hmcl.addon.mod.ModManager;
import org.jackhuang.hmcl.addon.repository.CurseForgeRemoteAddonRepository;
import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.download.InstallStage;
import org.jackhuang.hmcl.game.DefaultGameInstance;
import org.jackhuang.hmcl.modpack.ModpackCompletionException;
import org.jackhuang.hmcl.task.FileDownloadTask;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.task.TaskProgress;
import org.jackhuang.hmcl.task.TaskStage;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Completes missing files for an installed CurseForge modpack.
@NotNullByDefault
public final class CurseCompletionTask extends Task<@Nullable Void> {

    /// The dependency manager used to resolve and download remote files.
    private final DefaultDependencyManager dependency;

    /// The fixed registered instance completed by this task.
    private final DefaultGameInstance instance;

    /// The mod manager associated with [#instance].
    private final ModManager modManager;

    /// The manifest supplied by the caller or loaded from disk, if available.
    private @Nullable CurseManifest manifest;

    /// Keys of optional files the user chose not to install; `null` means install all.
    private @Nullable @Unmodifiable Set<String> excludedFiles;

    /// Whether every manifest file name could be resolved.
    private final AtomicBoolean allNameKnown = new AtomicBoolean(true);

    /// The number of manifest entries processed in the current phase.
    private final AtomicInteger finished = new AtomicInteger(0);

    /// Whether a manifest entry refers to a deleted remote file.
    private final AtomicBoolean notFound = new AtomicBoolean(false);

    /// Creates a task that completes the installed CurseForge modpack.
    ///
    /// @param dependencyManager the dependency manager
    /// @param instance          the registered instance to complete
    public CurseCompletionTask(DefaultDependencyManager dependencyManager, DefaultGameInstance instance) {
        this(dependencyManager, instance, null, null);
    }

    /// Creates a task that completes the installed CurseForge modpack using an optional manifest.
    ///
    /// @param dependencyManager the dependency manager
    /// @param instance          the registered instance to complete
    /// @param manifest          the CurseForge manifest, or `null` to read it from disk
    /// @param excludedFiles     keys of optional files the user chose not to install; `null` means install all.
    ///                          When non-null, must not contain `null` elements.
    public CurseCompletionTask(
            DefaultDependencyManager dependencyManager,
            DefaultGameInstance instance,
            @Nullable CurseManifest manifest,
            @Nullable Set<String> excludedFiles) {
        dependencyManager.validateGameInstance(instance);
        this.dependency = dependencyManager;
        this.instance = instance;
        this.modManager = instance.getModManager();
        this.manifest = manifest;
        this.excludedFiles = excludedFiles == null ? null : Set.copyOf(excludedFiles);

        if (manifest == null)
            try {
                Path root = instance.getInstanceRoot();
                Path manifestFile = root.resolve("manifest.json");
                if (Files.exists(manifestFile))
                    this.manifest = JsonUtils.fromJsonFile(manifestFile, CurseManifest.class);
                Path excludedFile = root.resolve("excluded.json");
                if (Files.exists(excludedFile)) {
                    this.excludedFiles = Set.copyOf(Objects.requireNonNull(
                            JsonUtils.fromJsonFile(excludedFile, JsonUtils.listTypeOf(String.class))));
                } else {
                    this.excludedFiles = null;
                }
            } catch (Exception e) {
                LOG.warning("Unable to read CurseForge modpack manifest.json", e);
            }

        setSignificance(Task.Significance.MODERATE);
    }

    /// Returns the stage shared by this task and its counted items.
    @Override
    public TaskStage getStage() {
        return InstallStage.MODPACK_DOWNLOAD;
    }

    /// Resolves file metadata and downloads missing files for the original layout.
    ///
    /// @throws IllegalStateException if the layout has changed before completion or download dispatch
    /// @throws ModpackCompletionException if file names remain unresolved or a download fails
    @Override
    public @Nullable Void execute(TaskExecutionContext context) throws Exception {
        if (manifest == null)
            return null;

        checkLayout();
        TaskProgress progress = context.progress();
        Path root = instance.getInstanceRoot();

        // Because in China, Curse is too difficult to visit,
        // if failed, ignore it and retry next time.
        CurseManifest newManifest = manifest.setFiles(
                manifest.files().parallelStream()
                        .map(file -> {
                            progress.update(finished.incrementAndGet(), manifest.files().size());
                            if (StringUtils.isBlank(file.fileName()) || file.url() == null) {
                                try {
                                    RemoteAddon.File remoteFile = CurseForgeRemoteAddonRepository.getInstance().getAddonFile(Integer.toString(file.projectID()), Integer.toString(file.fileID()));
                                    return file
                                            .withFileName(remoteFile.filename())
                                            .withURL(remoteFile.url())
                                            .withHashes(remoteFile.hashes());
                                } catch (FileNotFoundException fof) {
                                    LOG.warning("Could not query api.curseforge.com for deleted mods: " + file.projectID() + ", " + file.fileID(), fof);
                                    notFound.set(true);
                                    return file;
                                } catch (IOException | JsonParseException e) {
                                    LOG.warning("Unable to fetch the file name projectID=" + file.projectID() + ", fileID=" + file.fileID(), e);
                                    allNameKnown.set(false);
                                    return file;
                                }
                            } else {
                                return file;
                            }
                        })
                        .toList());
        context.checkCancellation();
        checkLayout();
        JsonUtils.writeToJsonFile(root.resolve("manifest.json"), newManifest);
        if (excludedFiles != null) {
            JsonUtils.writeToJsonFile(
                    root.resolve("excluded.json"),
                    List.copyOf(excludedFiles));
        }

        Path versionRoot = instance.getInstanceRoot();
        Path resourcePacksRoot = versionRoot.resolve("resourcepacks");
        Path shaderPacksRoot = versionRoot.resolve("shaderpacks");
        finished.set(0);
        @Unmodifiable List<Task<?>> dependencies = newManifest.files()
                .stream().parallel()
                .filter(f -> f.fileName() != null)
                .filter(f -> excludedFiles == null || !excludedFiles.contains(f.key()))
                .flatMap(f -> {
                    try {
                        @Nullable Path path = guessFilePath(f, dependency.getDownloadProvider(), resourcePacksRoot, shaderPacksRoot);
                        if (path == null) {
                            return Stream.empty();
                        }

                        var task = new FileDownloadTask(f.url(), path, f.getIntegrityCheck());
                        task.setCacheRepository(dependency.getCacheRepository());
                        task.setCaching(true);
                        return Stream.<Task<?>>of(task.withCounter());
                    } catch (IOException e) {
                        LOG.warning("Could not query api.curseforge.com for mod: " + f.projectID() + ", " + f.fileID(), e);
                        return Stream.empty(); // Ignore this file.
                    } finally {
                        progress.update(finished.incrementAndGet(), newManifest.files().size());
                    }
                })
                .toList();

        // The mod manager can resolve paths through the repository's current run directory.
        context.checkCancellation();
        checkLayout();
        context.addStageItems(dependencies.size());

        boolean dependenciesSucceeded = context.tryRunAll(dependencies);

        // Let this task fail if the curse manifest has not been completed.
        // But continue other downloads.
        if (notFound.get())
            throw new ModpackCompletionException(new FileNotFoundException());
        if (!allNameKnown.get() || !dependenciesSucceeded)
            throw new ModpackCompletionException();
        return null;
    }

    /// Rejects a replacement game directory, including one whose instances have not been loaded yet.
    private void checkLayout() {
        if (instance.getRepository().getLayout() != instance.getLayout())
            throw new IllegalStateException("Game directory changed before CurseForge completion");
    }

    /// Returns the destination for a missing CurseForge file based on its project class.
    ///
    /// @param file              the manifest file
    /// @param downloadProvider  the download provider used for CurseForge requests
    /// @param resourcePacksRoot the resource-pack directory
    /// @param shaderPacksRoot   the shader-pack directory
    /// @return the destination, or `null` when the file already exists
    /// @throws IOException if CurseForge metadata cannot be read
    private @Nullable Path guessFilePath(CurseManifestFile file, DownloadProvider downloadProvider, Path resourcePacksRoot, Path shaderPacksRoot) throws IOException {
        RemoteAddon mod = CurseForgeRemoteAddonRepository.getInstance().getAddonById(downloadProvider, Integer.toString(file.projectID()));
        int classID = ((CurseForgeRemoteAddonRepository.CurseAddon) mod.data()).classId();
        String fileName = file.fileName();
        return switch (classID) {
            case 12,       // Resource pack
                 6945 -> { // Data pack
                Path path = resourcePacksRoot.resolve(fileName);
                yield Files.exists(path) ? null : path;
            }
            case 6552 -> { // Shader pack
                Path path = shaderPacksRoot.resolve(fileName);
                yield Files.exists(path) ? null : path;
            }
            default -> {
                if (modManager.hasSimpleMod(fileName)) {
                    yield null;
                }
                yield modManager.getSimpleModPath(fileName);
            }
        };
    }
}
