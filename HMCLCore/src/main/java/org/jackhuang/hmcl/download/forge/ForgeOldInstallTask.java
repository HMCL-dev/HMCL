// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download.forge;

import org.jackhuang.hmcl.download.ArtifactMalformedException;
import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.game.GameComponentType;
import org.jackhuang.hmcl.game.GameInstanceManifest;
import org.jackhuang.hmcl.game.GameInstancePatch;
import org.jackhuang.hmcl.game.GameRepository;
import org.jackhuang.hmcl.game.Library;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

/// Installs Forge from a legacy installer containing a universal JAR.
@NotNullByDefault
public class ForgeOldInstallTask extends Task<GameInstancePatch> {

    /// Provides repository and download services for the installation.
    private final DefaultDependencyManager dependencyManager;
    /// Manifest of the target instance.
    private final GameInstanceManifest manifest;
    /// Installer JAR containing the installation profile.
    private final Path installer;
    /// Version recorded in the resulting patch.
    private final String selfVersion;

    /// Creates a task that extracts Forge from the supplied installer JAR.
    ForgeOldInstallTask(DefaultDependencyManager dependencyManager, GameInstanceManifest manifest, String selfVersion, Path installer) {
        this.dependencyManager = dependencyManager;
        this.manifest = manifest;
        this.installer = installer;
        this.selfVersion = selfVersion;

        setSignificance(Task.Significance.MAJOR);
    }

    /// Extracts the universal JAR and resolves the libraries listed by the installer.
    @Override
    public GameInstancePatch execute(TaskExecutionContext context) throws Exception {
        GameInstancePatch patch;
        Task<?> completion;
        try (ZipFile zipFile = new ZipFile(installer.toFile())) {
            @Nullable InputStream stream = zipFile.getInputStream(zipFile.getEntry("install_profile.json"));
            if (stream == null)
                throw new ArtifactMalformedException("Malformed forge installer file, install_profile.json does not exist.");
            ForgeInstallProfile installProfile = JsonUtils.fromNonNullJsonFully(stream, ForgeInstallProfile.class);

            // unpack the universal jar in the installer file.
            Library forgeLibrary = new Library(installProfile.install().getPath());
            GameRepository gameRepository = dependencyManager.getGameRepository();
            Path forgeFile = gameRepository.getLayout().getLibraryFile(manifest.id(), forgeLibrary);
            Files.createDirectories(forgeFile.getParent());

            @Nullable ZipEntry forgeEntry = zipFile.getEntry(installProfile.install().getFilePath());
            try (@Nullable InputStream is = zipFile.getInputStream(forgeEntry);
                 OutputStream os = Files.newOutputStream(forgeFile, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
                is.transferTo(os);
            }

            patch = GameInstancePatch.fromManifest(
                    installProfile.versionInfo(),
                    GameComponentType.FORGE.getPatchId(),
                    selfVersion,
                    GameInstancePatch.PRIORITY_LOADER);
            completion = dependencyManager.checkComponentCompletionAsync(installProfile.versionInfo(), true);
        } catch (ZipException ex) {
            throw new ArtifactMalformedException("Malformed forge installer file", ex);
        }
        context.run(completion);
        return patch;
    }
}
