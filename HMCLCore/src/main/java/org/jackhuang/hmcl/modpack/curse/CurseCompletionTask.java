// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.modpack.curse;

import com.google.gson.JsonParseException;
import org.jackhuang.hmcl.addon.RemoteAddon;
import org.jackhuang.hmcl.addon.mod.ModManager;
import org.jackhuang.hmcl.addon.repository.CurseForgeRemoteAddonRepository;
import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.game.DefaultGameInstance;
import org.jackhuang.hmcl.modpack.ModpackCompletionException;
import org.jackhuang.hmcl.task.FileDownloadTask;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Completes missing files for an installed CurseForge modpack.
@NotNullByDefault
public final class CurseCompletionTask extends Task<Void> {

    /// The dependency manager used to resolve and download remote files.
    private final DefaultDependencyManager dependency;

    /// The fixed registered instance completed by this task.
    private final DefaultGameInstance instance;

    /// The mod manager associated with [#instance].
    private final ModManager modManager;

    /// The manifest supplied by the caller or loaded from disk, if available.
    private @Nullable CurseManifest manifest;

    /// Keys of optional files the user chose not to install; `null` means install all.
    private @Nullable Set<String> excludedFiles;

    /// Limits downloads to previously excluded keys; `null` preserves normal full completion.
    private final @Nullable @Unmodifiable Set<String> filesToDownload;

    /// Download tasks produced during [#execute()].
    private List<Task<?>> dependencies = List.of();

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
        this(dependencyManager, instance, manifest, excludedFiles, null);
    }

    /// Runs normal completion with an optional download-key restriction.
    public CurseCompletionTask(DefaultDependencyManager dependencyManager, DefaultGameInstance instance,
                               @Nullable CurseManifest manifest, @Nullable Set<String> excludedFiles,
                               @Nullable Set<String> filesToDownload) {
        dependencyManager.validateGameInstance(instance);
        this.dependency = dependencyManager;
        this.instance = instance;
        this.modManager = instance.getModManager();
        this.manifest = manifest;
        this.excludedFiles = excludedFiles == null ? null : Set.copyOf(excludedFiles);
        this.filesToDownload = filesToDownload == null ? null : Set.copyOf(filesToDownload);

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

        setStage("hmcl.modpack.download");
        setSignificance(TaskSignificance.MODERATE);
    }

    @Override
    public Collection<Task<?>> getDependencies() {
        return dependencies;
    }

    @Override
    public boolean isRelyingOnDependencies() {
        return false;
    }

    @Override
    public void execute() throws Exception {
        if (manifest == null)
            return;

        Path root = instance.getInstanceRoot();

        // Because in China, Curse is too difficult to visit,
        // if failed, ignore it and retry next time.
        int filesToProcess = filesToDownload == null
                ? manifest.files().size()
                : (int) manifest.files().stream().filter(file -> filesToDownload.contains(file.key())).count();
        CurseManifest newManifest = manifest.setFiles(
                manifest.files().parallelStream()
                        .map(file -> {
                            if (filesToDownload != null && !filesToDownload.contains(file.key()))
                                return file;
                            updateProgress(finished.incrementAndGet(), filesToProcess);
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
        int filesToDownloadCount = (int) newManifest.files().stream()
                .filter(f -> f.fileName() != null)
                .filter(f -> excludedFiles == null || !excludedFiles.contains(f.key()))
                .filter(f -> filesToDownload == null || filesToDownload.contains(f.key()))
                .count();
        dependencies = newManifest.files()
                .stream().parallel()
                .filter(f -> f.fileName() != null)
                .filter(f -> excludedFiles == null || !excludedFiles.contains(f.key()))
                .filter(f -> filesToDownload == null || filesToDownload.contains(f.key()))
                .flatMap(f -> {
                    try {
                        Path path = guessFilePath(f, dependency.getDownloadProvider(), resourcePacksRoot, shaderPacksRoot);
                        if (path == null) {
                            return Stream.empty();
                        }

                        var task = new FileDownloadTask(f.url(), path, f.getIntegrityCheck());
                        task.setCacheRepository(dependency.getCacheRepository());
                        task.setCaching(true);
                        return Stream.<Task<?>>of(task.withCounter("hmcl.modpack.download"));
                    } catch (IOException e) {
                        LOG.warning("Could not query api.curseforge.com for mod: " + f.projectID() + ", " + f.fileID(), e);
                        return Stream.empty(); // Ignore this file.
                    } finally {
                        updateProgress(finished.incrementAndGet(), filesToDownloadCount);
                    }
                })
                .toList();

        if (!dependencies.isEmpty()) {
            getProperties().put("total", dependencies.size());
            notifyPropertiesChanged();
        }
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
        Path path = resolveFilePath(file, downloadProvider, modManager.getDirectory(), resourcePacksRoot, shaderPacksRoot);
        if (path.getParent().equals(modManager.getDirectory())) {
            return modManager.hasSimpleMod(path.getFileName().toString()) ? null : path;
        }
        return Files.exists(path) ? null : path;
    }

    /// Resolves a CurseForge file's destination by its project class, even if it already exists.
    /// Reuses queried addon metadata when available.
    private static Path resolveFilePath(CurseManifestFile file, DownloadProvider downloadProvider,
                                       Path modsRoot, Path resourcePacksRoot, Path shaderPacksRoot) throws IOException {
        @Nullable String fileName = file.fileName();
        if (StringUtils.isBlank(fileName))
            throw new IOException("Unresolved CurseForge file name: " + file.key());
        @Nullable RemoteAddon mod = file.remoteAddon();
        if (mod == null)
            mod = CurseForgeRemoteAddonRepository.getInstance().getAddonById(downloadProvider, Integer.toString(file.projectID()));
        int classID = ((CurseForgeRemoteAddonRepository.CurseAddon) mod.data()).classId();
        return switch (classID) {
            case 12, 6945 -> resourcePacksRoot.resolve(fileName); // 12: Resource pack, 6945: Data pack
            case 6552 -> shaderPacksRoot.resolve(fileName); // 6552: Shader pack
            default -> modsRoot.resolve(fileName);
        };
    }

    @Override
    public boolean doPostExecute() {
        return true;
    }

    @Override
    public void postExecute() throws Exception {
        // Let this task fail if the curse manifest has not been completed.
        // But continue other downloads.
        if (notFound.get())
            throw new ModpackCompletionException(new FileNotFoundException());
        if (!allNameKnown.get() || !isDependenciesSucceeded())
            throw new ModpackCompletionException();
    }
}
