// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.modpack.server;

import com.google.gson.JsonParseException;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.DefaultGameBuilder;
import org.jackhuang.hmcl.download.InstallStages;
import org.jackhuang.hmcl.game.DefaultGameInstance;
import org.jackhuang.hmcl.addon.LocalAddonManager;
import org.jackhuang.hmcl.game.GameComponentType;
import org.jackhuang.hmcl.modpack.ModpackConfiguration;
import org.jackhuang.hmcl.modpack.ModpackConfiguration.FileInformation;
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

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Synchronizes an installed server modpack with its remote manifest.
@NotNullByDefault
public class ServerModpackCompletionTask extends Task<@Nullable Void> {

    /// The active writer for each configuration, shared across instance snapshots.
    private static final ConcurrentHashMap<Path, ServerModpackCompletionTask> ACTIVE_SYNCS = new ConcurrentHashMap<>();

    /// The dependency manager used for downloads and game-component updates.
    private final DefaultDependencyManager dependencyManager;

    /// The fixed registered instance completed by this task.
    private final DefaultGameInstance instance;

    /// The fixed configuration-file path for [#instance].
    private final Path configurationFile;

    /// The installed configuration supplied by the caller or loaded from disk.
    private @Nullable ModpackConfiguration<ServerModpackManifest> manifest;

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
        dependencyManager.validateGameInstance(instance);
        this.dependencyManager = dependencyManager;
        this.instance = instance;
        this.configurationFile = instance.getModpackConfigurationFile().toAbsolutePath().normalize();
        this.manifest = manifest;
        setSignificance(TaskSignificance.MODERATE);
    }

    /// Serializes updates to the same configuration, including recovery after partial failure.
    @Override
    public @Nullable Void execute(TaskExecutionContext context) throws Exception {
        @Nullable ServerModpackCompletionTask previous;
        while ((previous = ACTIVE_SYNCS.putIfAbsent(configurationFile, this)) != null) {
            // Wait for the previous writer, then retry from disk regardless of its outcome.
            previous.test();
            context.checkCancellation();
        }
        try {
            sync(context);
            return null;
        } finally {
            ACTIVE_SYNCS.remove(configurationFile, this);
        }
    }

    /// Returns the modpack download stage.
    @Override
    public TaskStage getStage() {
        return InstallStages.MODPACK_DOWNLOAD;
    }

    private Map<String, String> toMap(Collection<ServerModpackManifest.Addon> addons) {
        return addons.stream().collect(Collectors.toMap(ServerModpackManifest.Addon::getId, ServerModpackManifest.Addon::getVersion));
    }

    /// Synchronizes the files and components, retaining completed changes if a download fails.
    private void sync(TaskExecutionContext context) throws Exception {
        if (manifest == null) {
            try {
                if (Files.exists(configurationFile)) {
                    manifest = JsonUtils.fromJsonFile(configurationFile, ModpackConfiguration.typeOf(ServerModpackManifest.class));
                }
            } catch (Exception e) {
                LOG.warning("Unable to read Server modpack manifest.json", e);
            }
        }
        if (manifest == null || StringUtils.isBlank(manifest.getManifest().getFileApi())) return;

        String remoteManifestJson = context.run(new GetTask(WebURL.parse(manifest.getManifest().getFileApi() + "/server-manifest.json")));
        ServerModpackManifest remoteManifest;
        try {
            remoteManifest = JsonUtils.fromNonNullJson(remoteManifestJson, ServerModpackManifest.class);
        } catch (JsonParseException e) {
            throw new IOException(e);
        }

        Map<FileInformation, Task<?>> downloads = new LinkedHashMap<>();
        Map<String, String> oldAddons = toMap(manifest.getManifest().getAddons());
        Map<String, String> newAddons = toMap(remoteManifest.getAddons());

        Path rootPath = instance.getInstanceRoot().toAbsolutePath().normalize();
        Map<String, ModpackConfiguration.FileInformation> files = manifest.getManifest().getFiles().stream()
                .collect(Collectors.toMap(ModpackConfiguration.FileInformation::getPath,
                        Function.identity()));

        Set<String> remoteFiles = remoteManifest.getFiles().stream().map(ModpackConfiguration.FileInformation::getPath)
                .collect(Collectors.toSet());

        Path runDirectory = instance.getRunDirectory().toAbsolutePath().normalize();
        Path modsDirectory = runDirectory.resolve("mods");

        // for files in new modpack
        for (ModpackConfiguration.FileInformation file : remoteManifest.getFiles()) {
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
                String oldHash = files.get(file.getPath()).getHash();
                String fileHash = DigestUtils.digestToString(getHashAlgorithm(oldHash), actualPath);
                download = !Objects.equals(oldHash, file.getHash()) && Objects.equals(oldHash, fileHash);
            }

            if (download) {
                downloads.put(file, new FileDownloadTask(
                        remoteManifest.getFileApi() + "/overrides/" + file.getPath(),
                        actualPath,
                        new FileDownloadTask.IntegrityCheck(getHashAlgorithm(file.getHash()), file.getHash()))
                        .withCounter());
            }
        }

        if (!downloads.isEmpty())
            context.addStageItems(downloads.size());
        try (@Nullable DefaultGameBuilder builder = oldAddons.equals(newAddons) ? null : dependencyManager.newGameBuilder(instance);
             @Nullable Closeable cleanup = builder == null ? null : builder::abort) {
            List<Task<?>> dependencies = new ArrayList<>();
            if (builder != null) {
                for (ServerModpackManifest.Addon addon : remoteManifest.getAddons()) {
                    @Nullable GameComponentType componentType = GameComponentType.fromPatchId(addon.getId());
                    if (componentType != null)
                        builder.component(componentType, addon.getVersion());
                }
                dependencies.add(builder.buildAsync());
            }
            dependencies.addAll(downloads.values());
            deleteRemovedFiles(context, rootPath, remoteFiles);
            try {
                context.runAll(dependencies);
            } catch (Exception | Error failure) {
                boolean interrupted = Thread.interrupted();
                try {
                    Set<String> removed = files.keySet();
                    removed.removeAll(remoteFiles);
                    boolean updated = builder != null && builder.isCommitted();
                    recordPartialUpdate(rootPath, downloads, removed, updated ? remoteManifest : null, failure);
                } catch (Exception cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                } finally {
                    if (interrupted)
                        Thread.currentThread().interrupt();
                }
                throw failure;
            }
        }

        Files.createDirectories(configurationFile.getParent());
        JsonUtils.writeToJsonFile(configurationFile, new ModpackConfiguration<>(remoteManifest, this.manifest.getType(), this.manifest.getName(), this.manifest.getVersion(), remoteManifest.getFiles()));
    }

    /// Keeps the old hashes for failed downloads so the next sync can still replace those files.
    private void recordPartialUpdate(Path root, Map<FileInformation, Task<?>> downloads, Set<String> removed,
                                     @Nullable ServerModpackManifest updatedComponents, Throwable failure) throws IOException {
        List<FileInformation> written = new ArrayList<>();
        for (var entry : downloads.entrySet()) {
            FileInformation file = entry.getKey();
            State state = entry.getValue().getState();
            if (state == State.SUCCEEDED) {
                written.add(file);
            } else if (state != State.NEW) {
                // Cancellation can be reported after the download has replaced its destination.
                Path path = root.resolve(file.getPath());
                try {
                    if (Files.isRegularFile(path) && file.getHash().equalsIgnoreCase(
                            DigestUtils.digestToString(getHashAlgorithm(file.getHash()), path)))
                        written.add(file);
                } catch (IOException e) {
                    failure.addSuppressed(e);
                }
            }
        }
        if (written.isEmpty() && removed.isEmpty() && updatedComponents == null)
            return;

        ModpackConfiguration<ServerModpackManifest> installed = Objects.requireNonNull(manifest);
        ServerModpackManifest old = installed.getManifest();
        ServerModpackManifest partial = new ServerModpackManifest(old.getName(), old.getAuthor(), old.getVersion(),
                old.getDescription(), old.getFileApi(), updatedFiles(old.getFiles(), written, removed),
                updatedComponents == null ? old.getAddons() : updatedComponents.getAddons());
        JsonUtils.writeToJsonFile(configurationFile, installed.setManifest(partial)
                .setOverrides(updatedFiles(installed.getOverrides(), written, removed)));
    }

    /// Applies completed changes by path without discarding unrelated entries.
    private static @Unmodifiable List<FileInformation> updatedFiles(List<FileInformation> previous,
            List<FileInformation> written, Set<String> removed) {
        Map<String, FileInformation> files = new LinkedHashMap<>();
        for (FileInformation file : previous) {
            if (!removed.contains(file.getPath()))
                files.put(file.getPath(), file);
        }
        for (FileInformation file : written)
            files.put(file.getPath(), file);
        return List.copyOf(files.values());
    }

    /// Removes files tracked by the previous manifest that are absent from the remote manifest.
    private void deleteRemovedFiles(TaskExecutionContext context, Path rootPath, Set<String> remoteFiles) throws IOException {
        context.checkCancellation();
        // If old modpack have this entry, and new modpack deleted it. Delete this file.
        for (ModpackConfiguration.FileInformation file : Objects.requireNonNull(manifest).getManifest().getFiles()) {
            Path actualPath = rootPath.resolve(file.getPath());
            if (Files.exists(actualPath) && !remoteFiles.contains(file.getPath()))
                Files.deleteIfExists(actualPath);
        }
    }

    /// Returns the digest algorithm of `hash` based on its length: SHA-512, SHA-256 or SHA-1.
    private static String getHashAlgorithm(@Nullable String hash) {
        if (hash != null && hash.length() == 128) return "SHA-512";
        if (hash != null && hash.length() == 64) return "SHA-256";
        return "SHA-1";
    }
}
