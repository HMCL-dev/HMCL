// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download.game;

import org.jackhuang.hmcl.download.AbstractDependencyManager;
import org.jackhuang.hmcl.download.DownloadCandidates;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.download.InstallStage;
import org.jackhuang.hmcl.game.*;
import org.jackhuang.hmcl.task.FetchTask;
import org.jackhuang.hmcl.task.FileDownloadTask;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.task.TaskProgress;
import org.jackhuang.hmcl.task.TaskStage;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.io.CompressingUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.versioning.GameVersionNumber;
import org.jackhuang.hmcl.util.versioning.VersionNumber;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Downloads game libraries after the game and its loader installation tasks have finished.
///
/// @author huangyuhui
@NotNullByDefault
public final class GameLibrariesTask extends Task<@Nullable Void> {

    /// Provides the repository layout, download candidates, and cache.
    private final AbstractDependencyManager dependencyManager;
    /// Manifest used to locate libraries and detect loader compatibility issues.
    private final GameInstanceManifest manifest;
    /// Whether to check existing libraries for checksum and archive errors.
    private final boolean integrityCheck;
    /// Libraries to consider before filtering by the current environment.
    private final List<Library> libraries;

    /// Creates a task for all libraries in the manifest.
    public GameLibrariesTask(AbstractDependencyManager dependencyManager, GameInstanceManifest manifest, boolean integrityCheck) {
        this(dependencyManager, manifest, integrityCheck, manifest.getLibraries());
    }

    /// Creates a task for the supplied libraries, retaining the list without copying it.
    public GameLibrariesTask(AbstractDependencyManager dependencyManager, GameInstanceManifest manifest, boolean integrityCheck, List<Library> libraries) {
        this.dependencyManager = dependencyManager;
        this.manifest = manifest;
        this.integrityCheck = integrityCheck;
        this.libraries = libraries;

        setSignificance(Task.Significance.MODERATE);
    }

    /// Returns the stage shared by this task and its counted items.
    @Override
    public TaskStage getStage() {
        return InstallStage.LIBRARIES;
    }

    /// Checks whether a library is absent or fails the requested checksum and archive integrity checks.
    public static boolean shouldDownloadLibrary(GameRepository gameRepository, GameInstanceManifest manifest, Library library, boolean integrityCheck) {
        Path file = gameRepository.getLayout().getLibraryFile(manifest.id(), library);
        if (!Files.isRegularFile(file)) return true;

        if (!integrityCheck) {
            return false;
        }
        try {
            if (!library.getDownload().validateChecksum(file, true)) {
                return true;
            }
            if (!library.validateChecksums(file)) {
                return true;
            }
            if (FileUtils.getExtension(file).equals("jar")) {
                try {
                    FileDownloadTask.ZIP_INTEGRITY_CHECK_HANDLER.checkIntegrity(file, file);
                } catch (IOException ignored) {
                    // the Jar file is malformed, so re-download it.
                    return true;
                }
            }
        } catch (IOException e) {
            LOG.warning("Unable to calc hash value of file " + file, e);
        }

        return false;
    }

    /// Returns whether the file is missing, unreadable, or has an unexpected SHA-1 digest.
    private static boolean shouldDownloadFMLLib(FMLLib fmlLib, Path file) {
        if (!Files.isRegularFile(file))
            return true;

        try {
            return !DigestUtils.digestToString("SHA-1", file).equalsIgnoreCase(fmlLib.sha1);
        } catch (IOException e) {
            LOG.warning("Unable to calc hash value of file " + file, e);
            return true;
        }
    }

    /// Checks applicable libraries and downloads missing or invalid files in parallel.
    @Override
    public @Nullable Void execute(TaskExecutionContext context) throws Exception {
        List<Task<?>> dependencies = new ArrayList<>();
        TaskProgress progress = context.progress();
        int completed = 0;
        GameRepository gameRepository = dependencyManager.getGameRepository();
        for (Library library : libraries) {
            if (!library.appliesToCurrentEnvironment()) {
                continue;
            }

            // https://github.com/HMCL-dev/HMCL/issues/3975
            if (library.is("net.minecraftforge", "minecraftforge")
                    && gameRepository instanceof DefaultGameRepository defaultGameRepository) {
                @Nullable @Unmodifiable List<FMLLib> fmlLibs = getFMLLibs(library.version());
                if (fmlLibs != null) {
                    Path libDir = defaultGameRepository.getBaseDirectory().resolve("lib")
                            .toAbsolutePath().normalize();

                    for (FMLLib fmlLib : fmlLibs) {
                        Path file = libDir.resolve(fmlLib.name);
                        if (shouldDownloadFMLLib(fmlLib, file)) {
                            DownloadProvider downloadProvider = dependencyManager.getDownloadProvider();
                            DownloadCandidates urls = downloadProvider.getDownloadCandidates(fmlLib.downloadUrl());
                            dependencies.add(new FileDownloadTask(urls, file)
                                    .withCounter());
                        }
                    }
                }
            }

            Path file = gameRepository.getLayout().getLibraryFile(manifest.id(), library);
            if ("optifine".equals(library.groupId()) && Files.exists(file)) {
                if (Files.exists(file) && libraries.stream().filter(it -> it.is("optifine", "OptiFine"))
                        .anyMatch(it -> it.version().startsWith("1.20.4_"))) {
                    @Nullable String forgeVersion = GameComponentAnalyzer.analyze(manifest, GameVersionNumber.asGameVersion("1.20.4"))
                            .getVersion(GameComponentType.FORGE);
                    if (forgeVersion != null && GameComponentAnalyzer.FORGE_OPTIFINE_BROKEN_RANGE.contains(VersionNumber.asVersion(forgeVersion))) {
                        try (FileSystem fs2 = CompressingUtils.createWritableZipFileSystem(file)) {
                            Files.deleteIfExists(fs2.getPath("/META-INF/mods.toml"));
                        } catch (IOException e) {
                            throw new IOException("Cannot fix optifine", e);
                        }
                    }
                }
            } else if (library.is("org.jackhuang.hmcl", "mmc-bootstrap")) {
                if (!Files.exists(file)) {
                    try (InputStream input = Objects.requireNonNull(
                            GameLibrariesTask.class.getResourceAsStream(
                                    "/assets/game/HMCLMultiMCBootstrap-1.0.jar"),
                            "Bundled HMCLMultiMCBootstrap is missing.")) {
                        Files.createDirectories(file.getParent());
                        Files.copy(input, file, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            } else if (library.is("org.jackhuang.hmcl", "transformer-discovery-service")) {
                try (InputStream input = Objects.requireNonNull(
                        GameLibrariesTask.class.getResourceAsStream(
                                "/assets/game/HMCLTransformerDiscoveryService-1.0.jar"),
                        "Bundled HMCLTransformerDiscoveryService is missing.")) {
                    Files.createDirectories(file.getParent());
                    Files.copy(input, file, StandardCopyOption.REPLACE_EXISTING);
                }
            }

            if (shouldDownloadLibrary(gameRepository, manifest, library, integrityCheck) && (library.hasDownloadURL() || !"optifine".equals(library.groupId()))) {
                dependencies.add(new LibraryDownloadTask(dependencyManager, file, library).withCounter());
            } else {
                dependencyManager.getCacheRepository().tryCacheLibrary(library, file);
            }

            progress.update(++completed, libraries.size());
        }

        context.addStageItems(dependencies.size());
        context.runAll(dependencies, FetchTask.getDownloadExecutorConcurrency());
        return null;
    }

    /// Returns additional FML libraries, or `null` for a missing or unrecognized Forge version.
    private static @Nullable @Unmodifiable List<FMLLib> getFMLLibs(@Nullable String forgeVersion) {
        if (forgeVersion == null)
            return null;

        // Minecraft 1.5.2
        if (forgeVersion.startsWith("7.8.1.")) {
            return List.of(
                    new FMLLib("argo-small-3.2.jar", "58912ea2858d168c50781f956fa5b59f0f7c6b51"),
                    new FMLLib("guava-14.0-rc3.jar", "931ae21fa8014c3ce686aaa621eae565fefb1a6a",
                            "https://repo1.maven.org/maven2/com/google/guava/guava/14.0-rc3/guava-14.0-rc3.jar"),
                    new FMLLib("asm-all-4.1.jar", "054986e962b88d8660ae4566475658469595ef58",
                            "https://repo1.maven.org/maven2/org/ow2/asm/asm-all/4.1/asm-all-4.1.jar"),
                    new FMLLib("bcprov-jdk15on-148.jar", "960dea7c9181ba0b17e8bab0c06a43f0a5f04e65",
                            "https://repo1.maven.org/maven2/org/bouncycastle/bcprov-jdk15on/1.48/bcprov-jdk15on-1.48.jar"),
                    new FMLLib("deobfuscation_data_1.5.2.zip", "446e55cd986582c70fcf12cb27bc00114c5adfd9"),
                    new FMLLib("scala-library.jar", "458d046151ad179c85429ed7420ffb1eaf6ddf85")
            );
        }

        return null;
    }

    /// Describes an additional library required by legacy Forge.
    ///
    /// @param name file name in the legacy library directory
    /// @param sha1 expected hexadecimal SHA-1 digest
    /// @param downloadUrl source URL for the file
    @NotNullByDefault
    private record FMLLib(String name, String sha1, String downloadUrl) {
        /// Uses the HMCL mirror for the named file.
        FMLLib(String name, String sha1) {
            this(name, sha1, "https://hmcl.glavo.site/metadata/fmllibs/" + name);
        }
    }
}
