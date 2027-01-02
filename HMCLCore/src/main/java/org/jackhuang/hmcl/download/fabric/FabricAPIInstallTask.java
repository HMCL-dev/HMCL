// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download.fabric;

import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.game.GameInstanceManifest;
import org.jackhuang.hmcl.game.GameInstancePatch;
import org.jackhuang.hmcl.task.FileDownloadTask;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;

/// Downloads Fabric API into the instance mods directory without producing a manifest patch.
/// Fabric should be installed first.
///
/// @author huangyuhui
@NotNullByDefault
public final class FabricAPIInstallTask extends Task<@Nullable GameInstancePatch> {

    /// Dependency manager supplied for this installation.
    private final DefaultDependencyManager dependencyManager;
    /// Manifest of the target instance.
    private final GameInstanceManifest manifest;
    /// Selected Fabric API version.
    private final FabricAPIRemoteVersion remote;
    /// Directory in which to save the API JAR.
    private final Path modsDirectory;

    /// Creates a task for the selected Fabric API release.
    ///
    /// @param dependencyManager the dependency manager
    /// @param manifest           the manifest being installed into
    /// @param remoteVersion      the Fabric API remote version
    /// @param modsDirectory      the target mods directory (must already be resolved by the caller)
    public FabricAPIInstallTask(
            DefaultDependencyManager dependencyManager,
            GameInstanceManifest manifest,
            FabricAPIRemoteVersion remoteVersion,
            Path modsDirectory) {
        this.dependencyManager = dependencyManager;
        this.manifest = manifest;
        this.remote = remoteVersion;
        this.modsDirectory = modsDirectory;
    }

    /// Attempts to download the API mod. A download failure allows the installation to continue.
    ///
    /// @return `null` because the mod requires no manifest patch
    @Override
    public @Nullable GameInstancePatch execute(TaskExecutionContext context) {
        context.tryRun(new FileDownloadTask(
                remote.getVersion().file().url(),
                modsDirectory.resolve("fabric-api-" + remote.getVersion().version() + ".jar"),
                remote.getVersion().file().getIntegrityCheck()));
        return null;
    }
}
