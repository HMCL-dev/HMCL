// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.modpack.multimc;

import com.google.gson.JsonParseException;
import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.InstallStages;
import org.jackhuang.hmcl.download.game.GameAssetDownloadTask;
import org.jackhuang.hmcl.download.game.GameDownloadTask;
import org.jackhuang.hmcl.download.game.GameLibrariesTask;
import org.jackhuang.hmcl.download.game.LibraryDownloadTask;
import org.jackhuang.hmcl.game.*;
import org.jackhuang.hmcl.modpack.MinecraftInstanceTask;
import org.jackhuang.hmcl.modpack.Modpack;
import org.jackhuang.hmcl.modpack.ModpackConfiguration;
import org.jackhuang.hmcl.modpack.ModpackInstallTask;
import org.jackhuang.hmcl.modpack.ModpackUpdateTask;
import org.jackhuang.hmcl.task.GetTask;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.util.Lang;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.io.CompressingUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.util.*;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// A task transforming MultiMC Modpack Scheme to Official Launcher Scheme.
/// The transforming process contains 7 stage:
///
///   - General Setup: Compute checksum and copy 'overrides' files.
///   - Load Components: Parse all local Json-Patch and prepare to fetch others from Internet.
///   - Resolve Json-Patch: Fetch remote Json-Patch and their dependencies.
///   - Build Artifact: Transform Json-Patch to Official Scheme lossily, without original structure.
///   - Copy Embedded Files: Copy embedded libraries and icon.
///   - Assemble Game: Prepare to download main jar, libraries and assets.
///   - Download Game: Download files.
///   - Apply JAR mods: Apply JAR mods into main jar.
///
/// See codes below for detailed implementation.
///
/// @implNote To guarantee all features of MultiMC Modpack Scheme is super hard.
/// As f\*\*\* MMC never provides a detailed API docs, most codes below is guessed from its source code.
/// **FUNCTIONS OF GAMES MIGHT NOT BE COMPLETELY THE SAME WITH MMC.**
public final class MultiMCModpackInstallTask extends Task<MultiMCInstancePatch.ResolvedInstance> implements ModpackUpdateTask.TrackedUpdate {
    /// Whether this execution has reserved the target instance and started mutating it.
    private volatile boolean instanceModified;

    private final Path zipFile;
    private final Modpack modpack;
    private final MultiMCInstanceConfiguration manifest;
    private final GameInstanceID instanceId;

    /// Existing instance selecting update mode, or `null` for a new installation.
    private final @Nullable DefaultGameInstance updateTarget;

    private final DefaultGameRepository repository;
    private final DefaultDependencyManager dependencyManager;

    /// Layout captured when this installation or update task was created.
    private final DefaultGameRepositoryLayout layout;

    private final Map<Library, Path> remoteJarMods = new IdentityHashMap<>();

    /// Previous modpack configuration when updating, or `null` for a new installation.
    private final @Nullable ModpackConfiguration<MultiMCInstanceConfiguration> config;

    /// The repository transaction that owns a newly created instance root until publication.
    private @Nullable DefaultGameRepositoryDraft draft;

    /// Whether this task successfully reserved a previously absent instance in its draft.
    private boolean newInstallationReserved;

    /// Creates a MultiMC modpack installation task.
    ///
    /// @param dependencyManager the dependency manager for the target repository
    /// @param zipFile           the source modpack archive
    /// @param modpack           the parsed modpack metadata
    /// @param manifest          the MultiMC instance configuration
    /// @param instanceId        the id of the new instance
    public MultiMCModpackInstallTask(
            DefaultDependencyManager dependencyManager,
            Path zipFile,
            Modpack modpack,
            MultiMCInstanceConfiguration manifest,
            GameInstanceID instanceId) {
        this(dependencyManager, zipFile, modpack, manifest, instanceId, null);
    }

    /// Creates a MultiMC modpack update task.
    ///
    /// @param dependencyManager the dependency manager for the target repository
    /// @param zipFile           the source modpack archive
    /// @param modpack           the parsed modpack metadata
    /// @param manifest          the MultiMC instance configuration
    /// @param instance          the existing instance to update
    /// @throws IllegalArgumentException if `instance` belongs to another repository, has no
    ///                                  modpack configuration, or records another provider type
    public MultiMCModpackInstallTask(
            DefaultDependencyManager dependencyManager,
            Path zipFile,
            Modpack modpack,
            MultiMCInstanceConfiguration manifest,
            DefaultGameInstance instance) {
        this(dependencyManager, zipFile, modpack, manifest, instance.getId(), instance);
    }

    /// Creates a MultiMC modpack task in the mode selected by `updateTarget`.
    ///
    /// @param dependencyManager the dependency manager for the target repository
    /// @param zipFile           the source modpack archive
    /// @param modpack           the parsed modpack metadata
    /// @param manifest          the MultiMC instance configuration
    /// @param instanceId        the target instance id
    /// @param updateTarget      the existing instance selecting update mode, or `null` for install
    private MultiMCModpackInstallTask(
            DefaultDependencyManager dependencyManager,
            Path zipFile,
            Modpack modpack,
            MultiMCInstanceConfiguration manifest,
            GameInstanceID instanceId,
            @Nullable DefaultGameInstance updateTarget) {
        this.zipFile = zipFile;
        this.modpack = modpack;
        this.manifest = manifest;
        this.instanceId = instanceId;
        this.updateTarget = updateTarget;
        this.dependencyManager = dependencyManager;
        this.repository = dependencyManager.getGameRepository();
        if (this.updateTarget != null) {
            dependencyManager.validateGameInstance(this.updateTarget);
        }

        this.layout = repository.getLayout();

        Path json = layout.getModpackConfigurationFile(instanceId);
        if (this.updateTarget != null && Files.notExists(json))
            throw new IllegalArgumentException("Instance " + instanceId + " is not a MultiMC modpack. Cannot update this instance.");

        @Nullable ModpackConfiguration<MultiMCInstanceConfiguration> config = null;
        try {
            if (this.updateTarget != null && Files.exists(json)) {
                config = JsonUtils.fromJsonFile(json, ModpackConfiguration.typeOf(MultiMCInstanceConfiguration.class));

                if (config == null || !MultiMCModpackProvider.INSTANCE.getName().equals(config.getType()))
                    throw new IllegalArgumentException("Instance " + instanceId + " is not a MultiMC modpack. Cannot update this instance.");
            }
        } catch (JsonParseException | IOException ignore) {
        }
        this.config = config;
    }

    private static final class MMCInstancePatchesAssembleTask extends Task<List<MultiMCInstancePatch>> {
        private final List<Task<MultiMCInstancePatch>> patches;
        private final String mcVersion;

        public MMCInstancePatchesAssembleTask(List<Task<MultiMCInstancePatch>> patches, String mcVersion) {
            this.patches = patches;
            this.mcVersion = mcVersion;
        }

        @Override
        public List<MultiMCInstancePatch> execute(TaskExecutionContext context) throws Exception {
            List<MultiMCInstancePatch> resolved = context.runAll(patches);
            Map<String, MultiMCInstancePatch> existed = new LinkedHashMap<>();
            for (MultiMCInstancePatch result : resolved) {
                existed.put(result.getID(), result);
            }

            checking:
            while (true) {
                for (MultiMCInstancePatch patch : existed.values()) {
                    for (MultiMCManifest.MultiMCManifestCachedRequires require : patch.getRequires()) {
                        String componentID = require.getID();
                        if (!existed.containsKey(componentID)) {
                            Task<MultiMCInstancePatch> task = new GetTask(MultiMCComponents.getMetaURL(
                                    componentID, Lang.requireNonNullElse(require.getEqualsVersion(), require.getSuggests()), mcVersion
                            )).thenApplyAsync(s -> MultiMCInstancePatch.read(componentID, s));
                            MultiMCInstancePatch result = Objects.requireNonNull(context.run(task));
                            existed.put(result.getID(), result);
                            continue checking;
                        }
                    }
                }

                break;
            }

            return new ArrayList<>(existed.values());
        }
    }

    /// Reserves the instance in a repository draft, resolves patches, downloads game files,
    /// applies JAR mods, and commits the completed manifest.
    @Override
    public MultiMCInstancePatch.ResolvedInstance execute(TaskExecutionContext context) throws Exception {
        try {
            DefaultGameRepositoryDraft openedDraft = repository.openDraft();
            draft = openedDraft;
            try {
                if (openedDraft.getBaseSnapshot().getLayout() != layout) {
                    throw new IllegalStateException("Game directory has changed: " + instanceId);
                }
                // Construction fixes the mode; the captured snapshot only verifies that it is still valid.
                @Nullable DefaultGameInstance currentInstance = openedDraft.getBaseSnapshot().findInstance(instanceId);
                if (this.updateTarget == null && currentInstance != null) {
                    throw new IllegalStateException("Game instance already exists: " + instanceId);
                }
                if (this.updateTarget != null) {
                    if (currentInstance == null) {
                        throw new IllegalStateException("Game instance no longer exists: " + instanceId);
                    }
                    if (currentInstance != this.updateTarget) {
                        throw new IllegalStateException("Game instance has changed: " + instanceId);
                    }
                }

                openedDraft.put(new GameInstanceManifest(instanceId));
                newInstallationReserved = this.updateTarget == null;
            } catch (IOException | RuntimeException e) {
                try {
                    openedDraft.abort();
                } catch (IOException cleanupFailure) {
                    e.addSuppressed(cleanupFailure);
                }
                draft = null;
                throw e;
            }

            List<Task<?>> dependents = new ArrayList<>();
            // Stage #0: General Setup
            {
                Path run = repository.getLayout().getInstanceRoot(instanceId);

                String mcDirectory;
                try (FileSystem fs = openModpack()) {
                    mcDirectory = getRootPath(fs).resolve(".minecraft").toAbsolutePath().normalize().toString();
                }

                // TODO: Optimize unbearably slow ModpackInstallTask
                dependents.add(new ModpackInstallTask<>(zipFile, run, Collections.singletonList(mcDirectory), any -> true, config).withStage(InstallStages.MODPACK));
                dependents.add(new MinecraftInstanceTask<>(zipFile, Collections.singletonList(mcDirectory), manifest, MultiMCModpackProvider.INSTANCE, manifest.getName(), null, repository.getLayout().getModpackConfigurationFile(instanceId)).withStage(InstallStages.MODPACK));
            }

            // Stage #1: Load all related Json-Patch from meta maven or local mod pack.
            MMCInstancePatchesAssembleTask assembleTask;
            try (FileSystem fs = openModpack()) {
                Path root = getRootPath(fs);

                List<MultiMCManifest.MultiMCManifestComponent> components = Objects.requireNonNull(
                        Objects.requireNonNull(manifest.getMmcPack(), "mmc-pack.json").getComponents(), "components"
                );
                List<Task<MultiMCInstancePatch>> patches = new ArrayList<>();

                String mcVersion = null;
                for (MultiMCManifest.MultiMCManifestComponent component : components) {
                    if (MultiMCComponents.getComponent(component.getUid()) == GameComponentType.GAME) {
                        mcVersion = component.getVersion();
                        break;
                    }
                }
                if (mcVersion == null) {
                    throw new IllegalStateException("Cannot load modpacks without Minecraft.");
                }

                for (MultiMCManifest.MultiMCManifestComponent component : components) {
                    String componentID = Objects.requireNonNull(component.getUid(), "Component ID");
                    Path patchPath = root.resolve(String.format("patches/%s.json", componentID));

                    if (Files.exists(patchPath)) {
                        if (!Files.isRegularFile(patchPath)) {
                            throw new IllegalArgumentException("Json-Patch isn't a file: " + componentID);
                        }

                        MultiMCInstancePatch patch = MultiMCInstancePatch.read(componentID, Files.readString(patchPath));
                        patches.add(Task.supplyAsync(() -> patch)); // TODO: Task.completed has unclear compatibility issue.
                    } else {
                        patches.add(
                                new GetTask(MultiMCComponents.getMetaURL(componentID, component.getVersion(), mcVersion))
                                        .thenApplyAsync(s -> MultiMCInstancePatch.read(componentID, s))
                        );
                    }
                }
                assembleTask = new MMCInstancePatchesAssembleTask(patches, mcVersion);
                dependents.add(assembleTask);
            }

            // Stage #2: Resolve all Json-Patch
            context.checkCancellation();
            instanceModified = true;
            context.runAll(dependents);

            // Stage #3: Build Json-Patch artifact.
            MultiMCInstancePatch.ResolvedInstance artifact = Objects.requireNonNull(
                    MultiMCInstancePatch.resolveArtifact(assembleTask.resultNow(), instanceId), "artifact");

            // Stage #4: Copy embedded files.
            try (FileSystem fs = openModpack()) {
                Path root = getRootPath(fs);

                Path libraries = root.resolve("libraries");
                if (Files.exists(libraries))
                    FileUtils.copyDirectory(libraries, repository.getLayout().getInstanceRoot(instanceId).resolve("libraries"));

                for (Library library : artifact.manifest().getLibraries()) {
                    if (library.isLocal()) {
                        /* TODO: Determine whether we should erase community fields, like 'hint' and 'filename' from version json.
                            Retain them will facilitate compatibility, as some embedded libraries may check where their JAR is.
                            Meanwhile, potential compatibility issue with other launcher which never supports these fields might occur.
                            Here, we make the file stored twice, to keep maximum compatibility. */
                        Path from = repository.getLayout().getLibraryFile(artifact.manifest().id(), library);
                        Path target = repository.getLayout().getLibraryFile(artifact.manifest().id(), library.withoutCommunityFields());
                        Files.createDirectories(target.getParent());
                        Files.copy(from, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                }

                try (InputStream input = Objects.requireNonNull(
                        MultiMCModpackInstallTask.class.getResourceAsStream(
                                "/assets/game/HMCLMultiMCBootstrap-1.0.jar"),
                        "Bundled HMCLMultiMCBootstrap is missing.")) {
                    Path libraryPath = repository.getLayout().getLibraryFile(artifact.manifest().id(), MultiMCInstancePatch.BOOTSTRAP_LIBRARY);

                    Files.createDirectories(libraryPath.getParent());
                    Files.copy(input, libraryPath, StandardCopyOption.REPLACE_EXISTING);
                }

                @Nullable String iconKey = this.manifest.getIconKey();
                if (iconKey != null) {
                    Path iconFile = root.resolve(iconKey + ".png");
                    if (Files.exists(iconFile)) {
                        FileUtils.copyFile(iconFile, repository.getLayout().getInstanceRoot(instanceId).resolve("icon.png"));
                    }
                }
            }

            // Stage #5: Assemble game files.
            List<Task<?>> dependencies = new ArrayList<>();
            {
                GameInstanceManifest instanceManifest = artifact.manifest();
                requireDraft().put(instanceManifest);

                dependencies.add(new GameAssetDownloadTask(dependencyManager, instanceManifest, GameAssetDownloadTask.DOWNLOAD_INDEX_FORCIBLY, true));
                dependencies.add(new GameLibrariesTask(
                        dependencyManager,
                        // TODO: check integrity of maven-only files when launching games?
                        instanceManifest.withLibraries(Lang.merge(instanceManifest.getLibraries(), artifact.mavenOnlyFiles())),
                        true
                ));

                for (var jarModFile : artifact.jarModFiles()) {
                    if (!jarModFile.isLocal()) {
                        Path tempPath = Files.createTempFile("hmcl-mmc-jarmod-", ".zip");
                        remoteJarMods.put(jarModFile, tempPath);
                        dependencies.add(new LibraryDownloadTask(dependencyManager, tempPath, jarModFile));
                    }
                }

                Path instanceJar = getPrimaryJarFile();
                dependencies.add(new GameDownloadTask(dependencyManager, instanceManifest)
                        .thenAcceptAsync(cachedJar -> FileUtils.copyFile(cachedJar, instanceJar))
                        .withStage(InstallStages.MODPACK_DOWNLOAD));
            }

            // Stage #6: Download game files.
            context.runAll(dependencies);

            List<Library> files = artifact.jarModFiles();
            if (!files.isEmpty()) {
                // Stage #7: Apply jar mods.
                FileSystem modpackFs = null;
                try (FileSystem mc = CompressingUtils.writable(getPrimaryJarFile()).build()) {
                    Path root = null;
                    for (Library file : files) {
                        context.checkCancellation();
                        Path path;
                        if (file.isLocal()) {
                            if (modpackFs == null) modpackFs = openModpack();
                            if (root == null) root = getRootPath(modpackFs).resolve("jarmods");
                            path = root.resolve(Objects.requireNonNull(file.getLocalFilename()));
                        } else {
                            path = remoteJarMods.get(file);
                        }
                        Objects.requireNonNull(path, "Jar mod file not found");
                        if (!Files.isRegularFile(path))
                            throw new IOException("Jar mod file does not exist or is not a regular file: " + path);
                        try (FileSystem jm = CompressingUtils.readonly(path).build()) {
                            FileUtils.copyDirectory(jm.getPath("/"), mc.getPath("/"));
                        }
                    }
                } finally {
                    if (modpackFs != null) modpackFs.close();
                }
            }

            context.checkCancellation();
            requireDraft().commit();
            return artifact;
        } finally {
            cleanupDownloadedJarmods();
            abortOpenDraft();
        }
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

    /// Returns the primary JAR path retained by the current draft.
    ///
    /// Updates use the existing manifest's sibling JAR, while new installations use the layout's
    /// conventional path.
    ///
    /// @return the primary JAR destination
    private Path getPrimaryJarFile() {
        if (updateTarget == null) {
            return repository.getLayout().getInstanceJarFile(instanceId);
        }

        Path manifestFile = updateTarget.getManifestFile();
        return manifestFile.resolveSibling(FileUtils.getNameWithoutExtension(manifestFile) + ".jar");
    }

    /// Returns the open draft associated with this task.
    ///
    /// @return the open draft
    /// @throws IllegalStateException if the task has not reserved a draft or already released it
    private DefaultGameRepositoryDraft requireDraft() {
        @Nullable DefaultGameRepositoryDraft currentDraft = draft;
        if (currentDraft == null || !currentDraft.isOpen()) {
            throw new IllegalStateException("MultiMC installation draft is not open");
        }
        return currentDraft;
    }

    /// Aborts the task's draft when execution ends before commit.
    private void abortOpenDraft() {
        @Nullable DefaultGameRepositoryDraft currentDraft = draft;
        if (currentDraft == null || !currentDraft.isOpen()) {
            return;
        }
        try {
            currentDraft.abort();
        } catch (IOException e) {
            LOG.warning("Failed to abort MultiMC installation draft for " + instanceId, e);
        }
    }

    private FileSystem openModpack() throws IOException {
        return CompressingUtils.readonly(zipFile).build();
    }

    private void cleanupDownloadedJarmods() {
        for (Path path : remoteJarMods.values()) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException ignored) {
            }
        }
        remoteJarMods.clear();
    }

    /// {@inheritDoc}
    @Override
    public boolean hasModifiedInstance() {
        return instanceModified;
    }

    private static boolean testPath(Path root) {
        return Files.exists(root.resolve("instance.cfg"));
    }

    private static Path getRootPath(FileSystem fs) throws IOException {
        Path root = fs.getPath("/");

        if (testPath(root)) {
            return root;
        }

        try (DirectoryStream<Path> stream = Files.newDirectoryStream(root)) {
            for (Path candidate : stream) {
                if (testPath(candidate)) {
                    return candidate;
                }
            }
        }

        throw new IOException("Not a valid MultiMC modpack");
    }
}
