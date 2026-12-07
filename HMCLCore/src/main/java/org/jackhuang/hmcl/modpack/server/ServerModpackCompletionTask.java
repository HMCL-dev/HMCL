// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.modpack.server;

import com.google.gson.JsonParseException;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.InstallStages;
import org.jackhuang.hmcl.game.DefaultGameInstance;
import org.jackhuang.hmcl.addon.LocalAddonManager;
import org.jackhuang.hmcl.game.GameComponentType;
import org.jackhuang.hmcl.modpack.Modpack;
import org.jackhuang.hmcl.modpack.ModpackConfiguration;
import org.jackhuang.hmcl.modpack.ModpackConfiguration.FileInformation;
import org.jackhuang.hmcl.task.FetchTask;
import org.jackhuang.hmcl.task.FileDownloadTask;
import org.jackhuang.hmcl.task.GetTask;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.task.TaskSignificance;
import org.jackhuang.hmcl.task.TaskStage;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Synchronizes an installed server modpack with its remote manifest.
@NotNullByDefault
public class ServerModpackCompletionTask extends Task<@Nullable Void> {

    /// The dependency manager used for downloads and game-component updates.
    private final DefaultDependencyManager dependencyManager;

    /// The fixed registered instance completed by this task.
    private final DefaultGameInstance instance;

    /// The fixed configuration-file path for [#instance].
    private final Path configurationFile;

    /// The supplied configuration, or `null` to load the installed configuration during execution.
    private final @Nullable ModpackConfiguration<ServerModpackManifest> manifest;

    /// The remote manifest whose components were just installed, if this is the file phase of an installation.
    private final @Nullable ServerModpackManifest builtManifest;

    /// Creates a task that loads the installed configuration from disk.
    ///
    /// @param dependencyManager the dependency manager
    /// @param instance          the registered instance to complete
    public ServerModpackCompletionTask(DefaultDependencyManager dependencyManager, DefaultGameInstance instance) {
        this(dependencyManager, instance, null);
    }

    /// Creates a task using an optional preloaded configuration.
    ///
    /// @param dependencyManager the dependency manager
    /// @param instance          the registered instance to complete
    /// @param manifest          the installed configuration, or `null` to read it from disk
    public ServerModpackCompletionTask(
            DefaultDependencyManager dependencyManager,
            DefaultGameInstance instance,
            @Nullable ModpackConfiguration<ServerModpackManifest> manifest) {
        this(dependencyManager, instance, manifest, null);
    }

    /// Completes files against an already built manifest, or checks the server for an update when absent.
    ServerModpackCompletionTask(DefaultDependencyManager dependencyManager, DefaultGameInstance instance,
                                @Nullable ModpackConfiguration<ServerModpackManifest> manifest,
                                @Nullable ServerModpackManifest builtManifest) {
        dependencyManager.validateGameInstance(instance);
        this.dependencyManager = dependencyManager;
        this.instance = instance;
        this.configurationFile = instance.getModpackConfigurationFile();
        this.manifest = manifest;
        this.builtManifest = builtManifest;

        setSignificance(TaskSignificance.MODERATE);
    }

    /// Returns the stage for modpack downloads.
    @Override
    public TaskStage getStage() {
        return InstallStages.MODPACK_DOWNLOAD;
    }

    /// Synchronizes game components and files against the remote manifest.
    @Override
    public @Nullable Void execute(TaskExecutionContext context) throws Exception {
        @Nullable ModpackConfiguration<ServerModpackManifest> installed = manifest;
        if (installed == null) {
            try {
                if (Files.exists(configurationFile))
                    installed = JsonUtils.fromJsonFile(configurationFile, ModpackConfiguration.typeOf(ServerModpackManifest.class));
            } catch (Exception e) {
                LOG.warning("Unable to read Server modpack manifest.json", e);
            }
        }
        if (installed == null || StringUtils.isBlank(installed.getManifest().getFileApi())) return null;

        if (builtManifest != null) {
            checkBuiltInstance();
            syncFiles(context, installed, builtManifest, true);
            return null;
        }
        ServerModpackManifest remoteManifest = fetchManifest(context, installed.getManifest().getFileApi());
        @Unmodifiable Map<String, String> components = remoteManifest.componentVersions();
        if (!components.containsKey(GameComponentType.GAME.getPatchId()))
            throw new IOException("Cannot find game version in server modpack manifest");
        if (!installed.getManifest().componentVersions().equals(components)) {
            try (var builder = dependencyManager.newGameBuilder(instance)) {
                for (ServerModpackManifest.Addon addon : remoteManifest.getAddons()) {
                    @Nullable GameComponentType type = GameComponentType.fromPatchId(addon.getId());
                    if (type != null)
                        builder.component(type, addon.getVersion());
                }
                syncFiles(context, installed, remoteManifest, false);
                DefaultGameInstance updated = builder.buildAsTaskResult(context);
                try (var draft = instance.getRepository().openDraft()) {
                    @Nullable DefaultGameInstance current = draft.getBaseSnapshot().findInstance(instance.getId());
                    // Unrelated saves rebind the instance to a new snapshot but retain its manifest.
                    if (current != null && current.getManifest() == updated.getManifest())
                        writeConfiguration(installed, remoteManifest, remoteManifest.getFiles());
                }
            }
        } else {
            syncFiles(context, installed, remoteManifest, true);
        }
        return null;
    }

    /// Reads the current manifest from a server pack's file API.
    static ServerModpackManifest fetchManifest(TaskExecutionContext context, String fileApi) throws Exception {
        String json = context.run(new GetTask(WebURL.parse(fileApi + "/server-manifest.json")));
        try {
            return JsonUtils.fromNonNullJson(json, ServerModpackManifest.class);
        } catch (JsonParseException e) {
            throw new IOException(e);
        }
    }

    /// Records installed file hashes even if the batch fails or a component build is still pending.
    private void syncFiles(TaskExecutionContext context, ModpackConfiguration<ServerModpackManifest> installed,
                           ServerModpackManifest remoteManifest, boolean publishManifest) throws Exception {
        Map<FileInformation, Task<?>> downloads = new LinkedHashMap<>();
        Path rootPath = instance.getInstanceRoot().toAbsolutePath().normalize();
        Map<String, FileInformation> files = installed.getManifest().getFiles().stream()
                .collect(Collectors.toMap(FileInformation::getPath, Function.identity()));

        Set<String> remoteFiles = remoteManifest.getFiles().stream().map(FileInformation::getPath)
                .collect(Collectors.toSet());

        Path runDirectory = instance.getRunDirectory().toAbsolutePath().normalize();
        Path modsDirectory = runDirectory.resolve("mods");

        // for files in new modpack
        for (FileInformation file : remoteManifest.getFiles()) {
            Path actualPath = rootPath.resolve(file.getPath()).toAbsolutePath().normalize();
            String fileName = actualPath.getFileName().toString();

            if (!actualPath.startsWith(rootPath)) {
                throw new IOException("Unsecure path: " + file.getPath());
            }

            boolean download;

            boolean isModDisabled = modsDirectory.equals(actualPath.getParent()) &&
                    (Files.exists(actualPath.resolveSibling(fileName + LocalAddonManager.DISABLED_EXTENSION)) ||
                            Files.exists(actualPath.resolveSibling(fileName + LocalAddonManager.OLD_EXTENSION)));

            if (isModDisabled) {
                download = false;
            } else if (!files.containsKey(file.getPath())) {
                // If old modpack does not have this entry, download it
                download = true;
            } else if (!Files.exists(actualPath)) {
                // If both old and new modpacks have this entry, but the file is missing...
                // Re-download it since network problem may cause file missing
                download = true;
            } else {
                // If user modified this entry file, we will not replace this file since this modified file is that user expects.
                String fileHash = DigestUtils.digestToString("SHA-1", actualPath);
                String oldHash = files.get(file.getPath()).getHash();
                download = !Objects.equals(oldHash, file.getHash()) && Objects.equals(oldHash, fileHash);
            }

            if (download) {
                downloads.put(file, new FileDownloadTask(
                        remoteManifest.getFileApi() + "/overrides/" + file.getPath(),
                        actualPath,
                        new FileDownloadTask.IntegrityCheck("SHA-1", file.getHash()))
                        .withCounter());
            }
        }

        Set<String> removed = new HashSet<>();
        try {
            for (FileInformation file : installed.getManifest().getFiles()) {
                if (!remoteFiles.contains(file.getPath())) {
                    Modpack.removePackFile(rootPath, rootPath.resolve(file.getPath()));
                    removed.add(file.getPath());
                }
            }
            context.addStageItems(downloads.size());
            context.runAll(downloads.values(), FetchTask.getDownloadExecutorConcurrency());
            if (publishManifest) {
                context.commit();
                writeConfiguration(installed, remoteManifest, remoteManifest.getFiles());
                return;
            }
        } catch (Exception | Error failure) {
            boolean interrupted = Thread.interrupted();
            try {
                downloads.entrySet().removeIf(entry -> !wasDownloaded(entry.getValue(), rootPath, entry.getKey(), failure));
                recordFileChanges(installed, downloads.keySet(), removed);
            } catch (Exception | Error cleanup) {
                failure.addSuppressed(cleanup);
            } finally {
                if (interrupted)
                    Thread.currentThread().interrupt();
            }
            throw failure;
        }
        recordFileChanges(installed, downloads.keySet(), removed);
    }

    /// A failed or cancelled download may already have replaced its destination.
    private static boolean wasDownloaded(Task<?> task, Path root, FileInformation file, Throwable failure) {
        if (task.getState() == Task.State.SUCCEEDED)
            return true;
        if (task.getState() == Task.State.NEW)
            return false;
        Path path = root.resolve(file.getPath());
        try {
            return Files.isRegularFile(path) && file.getHash().equalsIgnoreCase(DigestUtils.digestToString("SHA-1", path));
        } catch (IOException e) {
            failure.addSuppressed(e);
            return false;
        }
    }

    /// Preserves the installed pack metadata and applies the same changes to both file lists.
    private void recordFileChanges(ModpackConfiguration<ServerModpackManifest> installed,
                                   Collection<FileInformation> written, Set<String> removed) throws IOException {
        if (written.isEmpty() && removed.isEmpty())
            return;
        ServerModpackManifest previous = installed.getManifest();
        ServerModpackManifest partial = previous.withFiles(updatedFiles(previous.getFiles(), written, removed));
        writeConfiguration(installed, partial, updatedFiles(installed.getOverrides(), written, removed));
    }

    /// Replaces written entries by path, leaving unrelated entries in their original order.
    private static @Unmodifiable List<FileInformation> updatedFiles(List<FileInformation> previous,
            Collection<FileInformation> written, Set<String> removed) {
        Map<String, FileInformation> result = new LinkedHashMap<>();
        for (FileInformation file : previous) {
            if (!removed.contains(file.getPath()))
                result.put(file.getPath(), file);
        }
        for (FileInformation file : written)
            result.put(file.getPath(), file);
        return List.copyOf(result.values());
    }

    /// Persists the component versions and file hashes known to the installation.
    private void writeConfiguration(ModpackConfiguration<ServerModpackManifest> installed, ServerModpackManifest remote,
                                    List<FileInformation> overrides) throws IOException {
        if (builtManifest != null)
            checkBuiltInstance();
        Files.createDirectories(configurationFile.getParent());
        JsonUtils.writeToJsonFile(configurationFile, new ModpackConfiguration<>(remote, installed.getType(),
                installed.getName(), installed.getVersion(), overrides));
    }

    /// Rejects a replaced installation target while accepting snapshot changes caused by unrelated instances.
    private void checkBuiltInstance() {
        @Nullable DefaultGameInstance current = instance.getRepository().getSnapshot().findInstance(instance.getId());
        if (current == null || current.getManifest() != instance.getManifest())
            throw new IllegalStateException("Game instance has changed: " + instance.getId());
    }
}
