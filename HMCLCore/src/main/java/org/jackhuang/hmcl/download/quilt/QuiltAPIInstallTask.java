// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download.quilt;

import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.game.GameInstanceManifest;
import org.jackhuang.hmcl.game.GameInstancePatch;
import org.jackhuang.hmcl.task.FileDownloadTask;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;

/// Downloads Quilt API into the instance mods directory without producing a manifest patch.
/// Quilt should be installed first.
///
/// @author huangyuhui
@NotNullByDefault
public final class QuiltAPIInstallTask extends Task<@Nullable GameInstancePatch> {

    /// Dependency manager supplied for this installation.
    private final DefaultDependencyManager dependencyManager;
    /// Manifest of the target instance.
    private final GameInstanceManifest manifest;
    /// Selected Quilt API version.
    private final QuiltAPIRemoteVersion remote;
    /// Directory in which to save the API JAR.
    private final Path modsDirectory;

    /// Creates a task for the selected Quilt API release.
    ///
    /// @param dependencyManager the dependency manager
    /// @param manifest           the manifest being installed into
    /// @param remoteVersion      the Quilt API remote version
    /// @param modsDirectory      the target mods directory (must already be resolved by the caller)
    public QuiltAPIInstallTask(
            DefaultDependencyManager dependencyManager,
            GameInstanceManifest manifest,
            QuiltAPIRemoteVersion remoteVersion,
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
                modsDirectory.resolve("quilt-api-" + remote.getVersion().version() + ".jar"),
                remote.getVersion().file().getIntegrityCheck()));
        return null;
    }
}
