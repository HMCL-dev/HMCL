// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.modpack.server;

import com.google.gson.JsonParseException;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.addon.LocalAddonManager;
import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.DefaultGameBuilder;
import org.jackhuang.hmcl.download.InstallStage;
import org.jackhuang.hmcl.game.DefaultGameInstance;
import org.jackhuang.hmcl.game.GameComponentType;
import org.jackhuang.hmcl.modpack.ModpackConfiguration;
import org.jackhuang.hmcl.modpack.ModpackConfiguration.FileInformation;
import org.jackhuang.hmcl.task.FileDownloadTask;
import org.jackhuang.hmcl.task.GetTask;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.task.TaskStage;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.stream.Collectors;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Synchronizes an installed server modpack with its remote manifest.
@NotNullByDefault
public class ServerModpackCompletionTask extends Task<@Nullable Void> {

    /// The dependency manager used for downloads and game-component updates.
    private final DefaultDependencyManager dependencyManager;

    /// The fixed registered instance completed by this task.
    private final DefaultGameInstance instance;

    /// The successor published by a component update, even if a file download subsequently fails.
    @Nullable DefaultGameInstance committedInstance;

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
        this.configurationFile = instance.getModpackConfigurationFile();

        if (manifest == null) {
            try {
                if (Files.exists(configurationFile)) {
                    this.manifest = JsonUtils.fromJsonFile(configurationFile, ModpackConfiguration.typeOf(ServerModpackManifest.class));
                }
            } catch (Exception e) {
                LOG.warning("Unable to read Server modpack manifest.json", e);
            }
        } else {
            this.manifest = manifest;
        }

        setSignificance(Task.Significance.MODERATE);
    }

    /// Returns the stage shared by this task and its counted items.
    @Override
    public TaskStage getStage() {
        return InstallStage.MODPACK_DOWNLOAD;
    }

    /// Indexes component versions by their patch ids for comparison.
    private static Map<String, String> componentVersions(Collection<ServerModpackManifest.Addon> addons) {
        return addons.stream().collect(Collectors.toMap(ServerModpackManifest.Addon::getId, ServerModpackManifest.Addon::getVersion));
    }

    /// Synchronizes the installed server modpack files and components with the remote manifest.
    /// If the batch fails or is cancelled, attempts to save the hashes of files already installed
    /// and the component versions actually committed, then propagates the original failure.
    @Override
    public @Nullable Void execute(TaskExecutionContext context) throws Exception {
        if (manifest == null || StringUtils.isBlank(manifest.getManifest().getFileApi())) return null;

        String remoteManifestJson = context.run(new GetTask(WebURL.parse(manifest.getManifest().getFileApi() + "/server-manifest.json")));
        ServerModpackManifest remoteManifest;
        try {
            remoteManifest = JsonUtils.fromNonNullJson(remoteManifestJson, ServerModpackManifest.class);
        } catch (JsonParseException e) {
            throw new IOException(e);
        }

        ServerModpackManifest local = manifest.getManifest();
        Map<String, FileInformation> files = new LinkedHashMap<>();
        for (FileInformation file : local.getFiles()) {
            if (files.put(file.getPath(), file) != null)
                throw new IOException("Duplicate file: " + file.getPath());
        }
        Map<FileDownloadTask, FileInformation> downloads = new LinkedHashMap<>();
        Set<String> remoteFiles = new HashSet<>();
        Path rootPath = instance.getInstanceRoot().toAbsolutePath().normalize();
        Path modsDirectory = instance.getRunDirectory().toAbsolutePath().normalize().resolve("mods");
        for (FileInformation file : remoteManifest.getFiles()) {
            context.checkCancellation();
            Path path = rootPath.resolve(file.getPath()).normalize();
            if (!path.startsWith(rootPath))
                throw new IOException("Unsecure path: " + file.getPath());
            if (!remoteFiles.add(file.getPath()))
                throw new IOException("Duplicate file: " + file.getPath());

            String name = path.getFileName().toString();
            if (modsDirectory.equals(path.getParent()) &&
                    (Files.exists(path.resolveSibling(name + LocalAddonManager.DISABLED_EXTENSION)) ||
                            Files.exists(path.resolveSibling(name + LocalAddonManager.OLD_EXTENSION))))
                continue;

            // Only replace a tracked file if it still matches the last installed version.
            @Nullable FileInformation old = files.get(file.getPath());
            if (old != null && Files.exists(path)
                    && (old.getHash().equalsIgnoreCase(file.getHash()) || !matches(path, old)))
                continue;

            downloads.put(new FileDownloadTask(remoteManifest.getFileApi() + "/overrides/" + file.getPath(), path,
                    new FileDownloadTask.IntegrityCheck(getHashAlgorithm(file.getHash()), file.getHash())), file);
        }

        context.checkCancellation();
        boolean updateComponents = !componentVersions(local.getAddons()).equals(componentVersions(remoteManifest.getAddons()));
        @Nullable DefaultGameBuilder builder = updateComponents ? dependencyManager.newGameBuilder(instance) : null;
        try (@Nullable Closeable cleanup = builder == null ? null : builder::abort) {
            List<Task<?>> dependencies = new ArrayList<>();
            if (builder != null) {
                for (ServerModpackManifest.Addon addon : remoteManifest.getAddons()) {
                    @Nullable GameComponentType componentType = GameComponentType.fromPatchId(addon.getId());
                    if (componentType != null)
                        builder.component(componentType, addon.getVersion());
                }
                dependencies.add(builder.buildAsync());
            }
            for (FileDownloadTask download : downloads.keySet())
                dependencies.add(download.withCounter());

            context.addStageItems(dependencies.size());
            try {
                for (FileInformation file : local.getFiles()) {
                    if (!remoteFiles.contains(file.getPath())) {
                        context.checkCancellation();
                        Files.deleteIfExists(rootPath.resolve(file.getPath()));
                        files.remove(file.getPath());
                    }
                }
                context.runAll(dependencies);
            } catch (Throwable failure) {
                saveProgress(manifest, files, downloads, builder != null && builder.isCommitted() ? remoteManifest : null, failure);
                throw failure;
            } finally {
                if (builder != null)
                    committedInstance = builder.getCommittedInstance();
            }
        }
        saveConfiguration(manifest, remoteManifest);
        return null;
    }

    /// Records completed transfers after all admitted tasks have stopped. Unfinished files keep
    /// their previous hashes. A committed component change survives failure of a sibling download.
    private void saveProgress(ModpackConfiguration<ServerModpackManifest> previous,
                              Map<String, FileInformation> files,
                              Map<FileDownloadTask, FileInformation> downloads,
                              @Nullable ServerModpackManifest committed,
                              Throwable failure) {
        ServerModpackManifest local = previous.getManifest();
        boolean changed = committed != null || files.size() != local.getFiles().size();
        for (var entry : downloads.entrySet()) {
            FileDownloadTask download = entry.getKey();
            FileInformation file = entry.getValue();
            try {
                // Cancellation can arrive after the transfer has already replaced its destination.
                if (download.getState() == State.SUCCEEDED || (download.isCancelled() && matches(download.getPath(), file))) {
                    files.put(file.getPath(), file);
                    changed = true;
                }
            } catch (Exception e) {
                failure.addSuppressed(e);
            }
        }
        if (changed) {
            try {
                saveConfiguration(previous, new ServerModpackManifest(local.getName(), local.getAuthor(),
                        local.getVersion(), local.getDescription(), local.getFileApi(), List.copyOf(files.values()),
                        committed != null ? committed.getAddons() : local.getAddons()));
            } catch (Exception e) {
                failure.addSuppressed(e);
            }
        }
    }

    /// Returns whether the regular file at the destination has the recorded digest.
    private static boolean matches(Path path, FileInformation file) throws IOException {
        String hash = file.getHash();
        return Files.isRegularFile(path) && hash.equalsIgnoreCase(DigestUtils.digestToString(getHashAlgorithm(hash), path));
    }

    /// Replaces the configuration only after the complete manifest and override list have been serialized.
    private void saveConfiguration(ModpackConfiguration<ServerModpackManifest> previous, ServerModpackManifest installed) throws IOException {
        Files.createDirectories(configurationFile.getParent());
        Path temp = Files.createTempFile(configurationFile.getParent(), ".hmcl-modpack-", ".tmp");
        try (Closeable cleanup = () -> Files.deleteIfExists(temp)) {
            JsonUtils.writeToJsonFile(temp, new ModpackConfiguration<>(installed, previous.getType(), previous.getName(),
                    previous.getVersion(), installed.getFiles()));
            Files.move(temp, configurationFile, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /// Returns the digest algorithm of `hash` based on its length: SHA-512, SHA-256 or SHA-1.
    private static String getHashAlgorithm(@Nullable String hash) {
        if (hash != null && hash.length() == 128) return "SHA-512";
        if (hash != null && hash.length() == 64) return "SHA-256";
        return "SHA-1";
    }
}
