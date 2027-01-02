// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download.neoforge;

import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.download.UnsupportedInstallationException;
import org.jackhuang.hmcl.download.VersionMismatchException;
import org.jackhuang.hmcl.download.forge.*;
import org.jackhuang.hmcl.download.game.GameDownloadTask;
import org.jackhuang.hmcl.game.*;
import org.jackhuang.hmcl.task.FileDownloadTask;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.io.CompressingUtils;
import org.jackhuang.hmcl.util.versioning.GameVersionNumber;
import org.jackhuang.hmcl.util.versioning.VersionNumber;
import org.jetbrains.annotations.NotNullByDefault;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.jackhuang.hmcl.download.UnsupportedInstallationException.NEO_FORGE_OPTIFINE_K3_PRE3;
import static org.jackhuang.hmcl.util.StringUtils.removePrefix;
import static org.jackhuang.hmcl.util.StringUtils.removeSuffix;

/// Selects the NeoForge installation task from the downloaded installer profile.
@NotNullByDefault
public final class NeoForgeInstallTask extends Task<GameInstancePatch> {
    /// Provides repository and download services for the installation.
    private final DefaultDependencyManager dependencyManager;

    /// Manifest of the target instance.
    private final GameInstanceManifest manifest;

    /// NeoForge version whose installer is downloaded.
    private final NeoForgeRemoteVersion remoteVersion;

    /// Creates a task that downloads and installs the selected NeoForge version.
    public NeoForgeInstallTask(DefaultDependencyManager dependencyManager, GameInstanceManifest manifest, NeoForgeRemoteVersion remoteVersion) {
        this.dependencyManager = dependencyManager;
        this.manifest = manifest;
        this.remoteVersion = remoteVersion;
        setSignificance(Task.Significance.MODERATE);
    }

    /// Downloads the NeoForge installer and returns the patch produced by its processors.
    @Override
    public GameInstancePatch execute(TaskExecutionContext context) throws Exception {
        Path installer = Files.createTempFile("neoforge-installer", ".jar");
        try (Closeable cleanup = () -> Files.deleteIfExists(installer)) {
            DownloadProvider downloadProvider = dependencyManager.getDownloadProvider();
            var download = new FileDownloadTask(
                    downloadProvider.getDownloadCandidates(remoteVersion),
                    installer, null
            );
            download.setCacheRepository(dependencyManager.getCacheRepository());
            download.setCaching(true);
            download.addIntegrityCheckHandler(FileDownloadTask.ZIP_INTEGRITY_CHECK_HANDLER);
            context.run(download);

            return context.run(install(dependencyManager, manifest, remoteVersion.getGameVersion().toString(), installer));
        }
    }

    /// Creates a task that installs NeoForge from a local installer JAR.
    ///
    /// The returned task obtains the matching vanilla client JAR from shared cache storage and
    /// passes it explicitly to the selected processor implementation.
    ///
    /// @param dependencyManager repository-scoped download services
    /// @param manifest          working manifest receiving the NeoForge patch
    /// @param gameVersion       Minecraft version expected by the installation
    /// @param installer         the NeoForge installer JAR
    /// @return the task producing the NeoForge patch
    /// @throws IOException              if the installer profile is missing, malformed, or unsupported
    /// @throws VersionMismatchException if the installer targets another Minecraft version
    /// @throws UnsupportedInstallationException if an incompatible OptiFine installation is present
    public static Task<GameInstancePatch> install(
            DefaultDependencyManager dependencyManager,
            GameInstanceManifest manifest,
            String gameVersion,
            Path installer) throws IOException, VersionMismatchException, UnsupportedInstallationException {
        try (FileSystem fs = CompressingUtils.createReadOnlyZipFileSystem(installer)) {
            String installProfileText = Files.readString(fs.getPath("install_profile.json"));
            Map<?, ?> installProfile = JsonUtils.fromNonNullJson(installProfileText, Map.class);
            if (GameComponentType.FORGE.getPatchId().equals(installProfile.get("profile")) && (Files.exists(fs.getPath("META-INF/NEOFORGE.RSA")) || installProfileText.contains("neoforge"))) {
                ForgeNewInstallProfile profile = JsonUtils.fromNonNullJson(installProfileText, ForgeNewInstallProfile.class);
                if (!gameVersion.equals(profile.getMinecraft()))
                    throw new VersionMismatchException(profile.getMinecraft(), gameVersion);
                checkOptiFineCompatibility(manifest, gameVersion);
                return new GameDownloadTask(dependencyManager, manifest)
                        .thenComposeAsync(minecraftJar -> new ForgeNewInstallTask(
                                dependencyManager,
                                manifest,
                                minecraftJar,
                                modifyNeoForgeOldVersion(gameVersion, profile.getVersion()),
                                installer))
                        .thenApplyAsync(neoForgeVersion -> {
                    if (!neoForgeVersion.id().equals(GameComponentType.FORGE.getPatchId()) || neoForgeVersion.version() == null) {
                        throw new IOException("Invalid neoforge version.");
                    }
                    return neoForgeVersion.withId(GameComponentType.NEO_FORGE.getPatchId())
                            .withVersion(
                                    removePrefix(neoForgeVersion.version().replace(GameComponentType.FORGE.getPatchId(), ""), "-")
                            );
                });
            } else if (GameComponentType.NEO_FORGE.getPatchId().equals(installProfile.get("profile")) || "NeoForge".equals(installProfile.get("profile"))) {
                ForgeNewInstallProfile profile = JsonUtils.fromNonNullJson(installProfileText, ForgeNewInstallProfile.class);
                if (!gameVersion.equals(profile.getMinecraft()))
                    throw new VersionMismatchException(profile.getMinecraft(), gameVersion);
                checkOptiFineCompatibility(manifest, gameVersion);
                return new GameDownloadTask(dependencyManager, manifest)
                        .thenComposeAsync(minecraftJar -> new NeoForgeOldInstallTask(
                                dependencyManager,
                                manifest,
                                minecraftJar,
                                modifyNeoForgeNewVersion(profile.getVersion()),
                                installer));
            } else {
                throw new IOException();
            }
        }
    }

    /// Rejects NeoForge installation when an incompatible OptiFine is installed.
    ///
    /// @throws UnsupportedInstallationException if OptiFine lacks NeoForge support
    private static void checkOptiFineCompatibility(
            GameInstanceManifest manifest,
            String gameVersion) throws UnsupportedInstallationException {
        if (GameVersionNumber.asGameVersion(gameVersion).compareTo(GameVersionNumber.asGameVersion("26.3")) < 0)
            return;
        GameComponentAnalyzer analyzer = GameComponentAnalyzer.analyze(
                manifest.withoutInheritance(), GameVersionNumber.asGameVersion(gameVersion));
        if (!analyzer.has(GameComponentType.OPTIFINE))
            return;

        GameInstancePatch patch = manifest.findPatch(GameComponentType.OPTIFINE);
        String version = patch == null ? null : patch.version();
        if (version == null) {
            version = manifest.getLibraries().stream()
                    .filter(library -> library.is("optifine", "OptiFine"))
                    .map(Library::version)
                    .findFirst()
                    .orElse(null);
        }
        if (version != null && VersionNumber.asVersion(version).compareTo(VersionNumber.asVersion("HD_U_K3_pre3")) >= 0)
            return;

        throw new UnsupportedInstallationException(NEO_FORGE_OPTIFINE_K3_PRE3);
    }

    /// Removes the game version and trims delimiters from the installer version.
    private static String modifyNeoForgeOldVersion(String gameVersion, String version) {
        return removeSuffix(removePrefix(removeSuffix(removePrefix(version.replace(gameVersion, "").trim(), "-"), "-"), "_"), "_");
    }

    /// Removes the `neoforge` marker and a leading hyphen from the installer version.
    private static String modifyNeoForgeNewVersion(String version) {
        return removePrefix(version.replace("neoforge", ""), "-");
    }
}
