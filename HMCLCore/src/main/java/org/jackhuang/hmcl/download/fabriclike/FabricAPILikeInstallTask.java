// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download.fabriclike;

import org.jackhuang.hmcl.addon.RemoteAddon;
import org.jackhuang.hmcl.game.GameInstancePatch;
import org.jackhuang.hmcl.task.FileDownloadTask;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Downloads a Fabric-like API mod (Fabric API, Legacy Fabric API or Quilt API) into the instance
/// mods directory without producing a manifest patch.
@NotNullByDefault
public final class FabricAPILikeInstallTask extends Task<@Nullable GameInstancePatch> {

    /// Selected API version, which also identifies the component type.
    private final FabricAPILikeRemoteVersion remoteVersion;
    /// Directory in which to save the API JAR.
    private final Path modsDirectory;

    /// Creates a task for the selected API release.
    ///
    /// @param remoteVersion the selected API remote version
    /// @param modsDirectory the target mods directory (must already be resolved by the caller)
    public FabricAPILikeInstallTask(
            FabricAPILikeRemoteVersion remoteVersion,
            Path modsDirectory) {
        this.remoteVersion = remoteVersion;
        this.modsDirectory = modsDirectory;
    }

    /// Returns the selected API version.
    public FabricAPILikeRemoteVersion getRemoteVersion() {
        return remoteVersion;
    }

    /// Attempts to download the API mod. An invalid filename or download failure is logged and
    /// allows the installation to continue.
    ///
    /// @return `null` because the mod requires no manifest patch
    @Override
    public @Nullable GameInstancePatch execute(TaskExecutionContext context) {
        RemoteAddon.File file = remoteVersion.getVersion().file();
        @Nullable String filename = file.filename();
        if (filename == null || !FileUtils.isNameValid(filename)) {
            LOG.warning("Skipping API mod download due to invalid filename: " + filename);
            return null;
        }

        Path targetDir = modsDirectory.toAbsolutePath().normalize();
        Path targetFile;
        try {
            targetFile = targetDir.resolve(filename).normalize();
        } catch (InvalidPathException e) {
            LOG.warning("Skipping API mod download due to invalid filename: " + filename, e);
            return null;
        }

        if (!targetDir.equals(targetFile.getParent())) {
            LOG.warning("Skipping API mod download because resolved path escapes mods directory: " + filename);
            return null;
        }

        context.tryRun(new FileDownloadTask(
                file.url(),
                targetFile,
                file.getIntegrityCheck()));
        return null;
    }
}
