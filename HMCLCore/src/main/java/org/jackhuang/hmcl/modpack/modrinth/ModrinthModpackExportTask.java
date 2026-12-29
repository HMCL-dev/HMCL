// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.modpack.modrinth;

import com.google.gson.JsonParseException;
import org.jackhuang.hmcl.addon.LocalAddonManager;
import org.jackhuang.hmcl.addon.RemoteAddon;
import org.jackhuang.hmcl.addon.mod.ModManager;
import org.jackhuang.hmcl.addon.repository.CurseForgeRemoteAddonRepository;
import org.jackhuang.hmcl.addon.repository.ModrinthRemoteAddonRepository;
import org.jackhuang.hmcl.game.DefaultGameInstance;
import org.jackhuang.hmcl.game.GameComponentAnalyzer;
import org.jackhuang.hmcl.game.GameComponentType;
import org.jackhuang.hmcl.modpack.ModAdviser;
import org.jackhuang.hmcl.modpack.Modpack;
import org.jackhuang.hmcl.modpack.ModpackArchive;
import org.jackhuang.hmcl.modpack.ModpackExportInfo;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.task.TaskProgress;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.Lang;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.versioning.GameVersionNumber;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Exports one registered game instance as a Modrinth modpack archive.
@NotNullByDefault
public class ModrinthModpackExportTask extends Task<@Nullable Void> {
    /// The fixed instance snapshot exported by this task.
    private final DefaultGameInstance instance;

    /// The validated export configuration.
    private final ModpackExportInfo info;

    /// The archive written by this task.
    private final Path modpackFile;

    /// Creates a Modrinth modpack export task.
    ///
    /// @param instance    the registered instance snapshot to export
    /// @param info        the export configuration
    /// @param modpackFile the archive to write
    public ModrinthModpackExportTask(DefaultGameInstance instance, ModpackExportInfo info, Path modpackFile) {
        this.instance = instance;
        this.info = info.validate();
        this.modpackFile = modpackFile;
    }

    /// Returns a remote-file manifest entry for a local file when one can be identified.
    ///
    /// @param file         the local file
    /// @param relativePath the archive-relative path
    /// @param modrinthVersion the matching Modrinth version, or null if unavailable
    /// @param curseForgeVersion the matching CurseForge version, or null if unavailable
    /// @return the remote-file entry, or `null` when the file must be included in overrides
    private @Nullable ModrinthManifest.File tryCreateManifest(Path file, String relativePath, @Nullable RemoteAddon.Version modrinthVersion, @Nullable RemoteAddon.Version curseForgeVersion) throws IOException {
        if (info.isNoCreateRemoteFiles() || (modrinthVersion == null && curseForgeVersion == null)) {
            return null;
        }

        boolean isDisabled = ModManager.isDisabled(file);
        if (isDisabled) {
            relativePath = StringUtils.removeSuffix(relativePath, LocalAddonManager.DISABLED_EXTENSION);
        }

        Map<String, String> hashes = new HashMap<>();
        hashes.put("sha1", DigestUtils.digestToString("SHA-1", file));
        hashes.put("sha512", DigestUtils.digestToString("SHA-512", file));

        @Nullable Map<String, String> env = null;
        if (isDisabled) {
            env = new HashMap<>();
            env.put("client", "optional");
        }

        List<String> downloads = new ArrayList<>();
        if (modrinthVersion != null) downloads.add(modrinthVersion.file().url());
        if (curseForgeVersion != null) downloads.add(curseForgeVersion.file().url());

        long fileSize = Files.size(file);
        if (fileSize > Integer.MAX_VALUE) {
            LOG.warning("File " + relativePath + " is too large (size: " + fileSize + " bytes), precision may be lost when converting to int");
        }
        return new ModrinthManifest.File(
                relativePath,
                hashes,
                env,
                downloads,
                (int) fileSize
        );
    }

    /// Replaces the destination only after the archive has closed and cancellation has been checked.
    ///
    /// @throws java.util.concurrent.CancellationException if cancellation is detected during export
    /// @throws Exception if the archive cannot be built or moved into place
    @Override
    public @Nullable Void execute(TaskExecutionContext context) throws Exception {
        TaskProgress taskProgress = context.progress();
        var instanceId = instance.getId();
        ArrayList<String> blackList = new ArrayList<>(ModAdviser.MODPACK_BLACK_LIST);
        blackList.add(instanceId + ".jar");
        blackList.add(instanceId + ".json");
        LOG.info("Compressing game files without some files in blacklist, including files or directories: usernamecache.json, asm, logs, backups, versions, assets, usercache.json, libraries, crash-reports, launcher_profiles.json, NVIDIA, TCNodeTracker");
        ModpackArchive.write(context::isCancelled, modpackFile, (zip, isOutput) -> {
            Path runDirectory = instance.getRunDirectory();
            List<ModrinthManifest.File> files = new ArrayList<>();
            Set<String> filesInManifest = new HashSet<>();

            List<Path> resourceDirs = Stream.of("resourcepacks", "shaderpacks", "mods").map(runDirectory::resolve).filter(Files::exists).toList();

            List<Path> paths = new ArrayList<>();
            for (Path dir : resourceDirs) {
                try (var stream = Files.walk(dir)) {
                    paths.addAll(stream.filter(Files::isRegularFile).filter(isOutput.negate()).toList());
                }
            }

            Map<Path, String> filesToProcess = Lang.newLinkedHashMap(paths.size());
            for (Path file : paths) {
                context.checkCancellation();
                String relativePath = runDirectory.relativize(file).normalize().toString().replace(File.separatorChar, '/');

                if (info.getWhitelist().contains(relativePath))
                    filesToProcess.put(file, relativePath);
            }

            @Unmodifiable Map<Path, RemoteAddon.Version> modrinthVersions = Map.of();
            @Unmodifiable Map<Path, Optional<RemoteAddon.Version>> curseForgeVersions = Map.of();
            if (!info.isNoCreateRemoteFiles()) {
                context.checkCancellation();
                try {
                    modrinthVersions = ModrinthRemoteAddonRepository.getInstance().getRemoteVersionsByLocalFiles(filesToProcess.keySet());
                } catch (IOException | JsonParseException e) {
                    LOG.warning("Failed to get remote file from Modrinth", e);
                }
                taskProgress.update(0.1);

                if (!info.isSkipCurseForgeRemoteFiles() && CurseForgeRemoteAddonRepository.hasApiKey()) {
                    context.checkCancellation();
                    curseForgeVersions = CurseForgeRemoteAddonRepository.getRemoteVersionsByLocalFiles(filesToProcess.keySet(), context::isCancelled);
                }
            }
            taskProgress.update(0.2);

            long current = 0;
            for (Map.Entry<Path, String> entry : filesToProcess.entrySet()) {
                context.checkCancellation();
                taskProgress.update(0.2 + 0.3 * ++current / filesToProcess.size());

                Path file = entry.getKey();
                String relativePath = entry.getValue();

                try {
                    @Nullable ModrinthManifest.File fileEntry = tryCreateManifest(file, relativePath,
                            modrinthVersions.get(file), curseForgeVersions.getOrDefault(file, Optional.empty()).orElse(null));
                    if (fileEntry != null) {
                        files.add(fileEntry);
                        filesInManifest.add(relativePath);
                    }
                } catch (IOException e) {
                    LOG.warning("Failed to process file: " + file, e);
                }
            }

            zip.putDirectoryProgressed(runDirectory, "client-overrides", path -> {
                context.checkCancellation();
                if (isOutput.test(runDirectory.resolve(path)))
                    return false;
                String relativePath = path.replace(File.separatorChar, '/');
                if (filesInManifest.contains(relativePath)) {
                    return false;
                }
                return Modpack.acceptFile(path, blackList, info.getWhitelist());
            }, progress -> taskProgress.update(0.5 + 0.5 * progress));

            GameVersionNumber version = instance.getVersion();
            if (version == GameVersionNumber.unknown()) {
                throw new IOException("Cannot parse the version of " + instanceId);
            }
            String gameVersion = version.toString();
            GameComponentAnalyzer analyzer = instance.getAnalyzer();

            Map<String, String> dependencies = new HashMap<>();
            dependencies.put("minecraft", gameVersion);

            Optional.ofNullable(analyzer.getVersion(GameComponentType.FORGE)).ifPresent(forgeVersion ->
                    dependencies.put("forge", forgeVersion));
            Optional.ofNullable(analyzer.getVersion(GameComponentType.NEO_FORGE)).ifPresent(neoForgeVersion ->
                    dependencies.put("neoforge", neoForgeVersion));
            Optional.ofNullable(analyzer.getVersion(GameComponentType.FABRIC)).ifPresent(fabricVersion ->
                    dependencies.put("fabric-loader", fabricVersion));
            Optional.ofNullable(analyzer.getVersion(GameComponentType.QUILT)).ifPresent(quiltVersion ->
                    dependencies.put("quilt-loader", quiltVersion));

            ModrinthManifest manifest = new ModrinthManifest(
                    "minecraft",
                    1,
                    info.getVersion(),
                    info.getName(),
                    info.getDescription(),
                    files,
                    dependencies
            );

            zip.putTextFile(JsonUtils.GSON.toJson(manifest), "modrinth.index.json");
        });
        return null;
    }

    /// Export options supported by the Modrinth format.
    public static final ModpackExportInfo.Options OPTION = new ModpackExportInfo.Options()
            .requireNoCreateRemoteFiles()
            .requireSkipCurseForgeRemoteFiles();
}
