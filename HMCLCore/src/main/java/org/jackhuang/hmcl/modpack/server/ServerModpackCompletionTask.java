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
import java.util.*;
import java.util.function.Consumer;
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

    /// Reports a second component commit to the enclosing installer, if present.
    private final @Nullable Consumer<DefaultGameInstance> onCommit;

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
        this(dependencyManager, instance, manifest, null);
    }

    /// Creates a completion task that reports component replacements to the installer.
    ServerModpackCompletionTask(
            DefaultDependencyManager dependencyManager,
            DefaultGameInstance instance,
            @Nullable ModpackConfiguration<ServerModpackManifest> manifest,
            @Nullable Consumer<DefaultGameInstance> onCommit) {
        dependencyManager.validateGameInstance(instance);
        this.onCommit = onCommit;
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

        List<Task<?>> dependencies = new ArrayList<>();
        Path rootPath = instance.getInstanceRoot().toAbsolutePath().normalize();
        Map<String, FileInformation> files = manifest.getManifest().getFiles().stream()
                .collect(Collectors.toMap(FileInformation::getPath, Function.identity()));
        Set<String> remoteFiles = remoteManifest.getFiles().stream()
                .map(FileInformation::getPath)
                .collect(Collectors.toSet());
        Path modsDirectory = instance.getRunDirectory().toAbsolutePath().normalize().resolve("mods");

        // Compare remote entries against the previously recorded manifest.
        for (FileInformation file : remoteManifest.getFiles()) {
            Path actualPath = rootPath.resolve(file.getPath()).toAbsolutePath().normalize();
            String fileName = actualPath.getFileName().toString();

            if (!actualPath.startsWith(rootPath)) {
                throw new IOException("Unsecure path: " + file.getPath());
            }

            boolean isModDisabled = modsDirectory.equals(actualPath.getParent()) &&
                    (Files.exists(actualPath.resolveSibling(fileName + LocalAddonManager.DISABLED_EXTENSION)) ||
                            Files.exists(actualPath.resolveSibling(fileName + LocalAddonManager.OLD_EXTENSION)));

            boolean download;
            if (isModDisabled) {
                download = false;
            } else if (!files.containsKey(file.getPath())) {
                // If old modpack does not have this entry, download it.
                download = true;
            } else if (!Files.exists(actualPath)) {
                // Re-download tracked files that are missing on disk.
                download = true;
            } else {
                // Preserve user-modified files when the local hash no longer matches the recorded hash.
                String oldHash = files.get(file.getPath()).getHash();
                String fileHash = DigestUtils.digestToString(getHashAlgorithm(oldHash), actualPath);
                download = !Objects.equals(oldHash, file.getHash()) && Objects.equals(oldHash, fileHash);
            }

            if (download) {
                dependencies.add(new FileDownloadTask(
                        remoteManifest.getFileApi() + "/overrides/" + file.getPath(),
                        actualPath,
                        new FileDownloadTask.IntegrityCheck(getHashAlgorithm(file.getHash()), file.getHash()))
                        .withCounter());
            }
        }

        boolean updateComponents = !componentVersions(manifest.getManifest().getAddons())
                .equals(componentVersions(remoteManifest.getAddons()));
        @Nullable DefaultGameBuilder builder = updateComponents ? dependencyManager.newGameBuilder(instance) : null;
        // Abort any draft transferred to a build task that fails or is cancelled before starting.
        try (@Nullable Closeable ignored = builder == null ? null : builder::abort) {
            if (builder != null) {
                for (ServerModpackManifest.Addon addon : remoteManifest.getAddons()) {
                    @Nullable GameComponentType componentType = GameComponentType.fromPatchId(addon.getId());
                    if (componentType != null)
                        builder.component(componentType, addon.getVersion());
                }
                dependencies.add(0, builder.buildAsync(onCommit));
            }

            // Delete files removed from the new remote manifest.
            for (FileInformation file : manifest.getManifest().getFiles()) {
                Path actualPath = rootPath.resolve(file.getPath());
                if (Files.exists(actualPath) && !remoteFiles.contains(file.getPath()))
                    Files.deleteIfExists(actualPath);
            }

            context.addStageItems(dependencies.size());
            context.runAll(dependencies);
        }

        Files.createDirectories(configurationFile.getParent());
        JsonUtils.writeToJsonFile(configurationFile, new ModpackConfiguration<>(remoteManifest, this.manifest.getType(), this.manifest.getName(), this.manifest.getVersion(), remoteManifest.getFiles()));
        return null;
    }

    /// Returns the digest algorithm of `hash` based on its length: SHA-512, SHA-256 or SHA-1.
    private static String getHashAlgorithm(@Nullable String hash) {
        if (hash != null && hash.length() == 128) return "SHA-512";
        if (hash != null && hash.length() == 64) return "SHA-256";
        return "SHA-1";
    }
}
