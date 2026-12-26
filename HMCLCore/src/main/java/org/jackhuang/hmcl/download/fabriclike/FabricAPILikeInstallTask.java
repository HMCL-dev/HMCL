// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download.fabriclike;

import org.jackhuang.hmcl.game.GameInstancePatch;
import org.jackhuang.hmcl.task.FileDownloadTask;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;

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

    /// Attempts to download the API mod. A download failure allows the installation to continue.
    ///
    /// @return `null` because the mod requires no manifest patch
    @Override
    public @Nullable GameInstancePatch execute(TaskExecutionContext context) {
        context.tryRun(new FileDownloadTask(
                remoteVersion.getVersion().file().url(),
                modsDirectory.resolve(remoteVersion.getVersion().file().filename()),
                remoteVersion.getVersion().file().getIntegrityCheck()));
        return null;
    }
}
