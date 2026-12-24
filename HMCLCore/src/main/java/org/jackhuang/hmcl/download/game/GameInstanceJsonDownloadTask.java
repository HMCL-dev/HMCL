// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download.game;

import org.jackhuang.hmcl.download.*;
import org.jackhuang.hmcl.game.GameComponentType;
import org.jackhuang.hmcl.task.GetTask;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;

/// Fetches the remote manifest JSON for a Minecraft version.
///
/// @author huangyuhui
@NotNullByDefault
public final class GameInstanceJsonDownloadTask extends Task<String> {
    /// Version identifier to look up in the remote catalog.
    private final String gameVersion;
    /// Supplies the download provider for the catalog and manifest.
    private final DefaultDependencyManager dependencyManager;

    /// Creates a task that resolves the version identifier when executed.
    public GameInstanceJsonDownloadTask(String gameVersion, DefaultDependencyManager dependencyManager) {
        this.gameVersion = gameVersion;
        this.dependencyManager = dependencyManager;
        setSignificance(Task.Significance.MODERATE);
    }

    /// Returns the remote manifest JSON for the requested game version.
    @Override
    public String execute(TaskExecutionContext context) throws Exception {
        DownloadProvider downloadProvider = dependencyManager.getDownloadProvider();
        ComponentRemoteVersionList<?> versions = context.run(downloadProvider.getVersionsAsync(GameComponentType.GAME, null, false));
        @Nullable ComponentRemoteVersion remoteVersion = versions.getRemoteVersion(gameVersion);
        if (remoteVersion == null)
            throw new IOException(new IOException("Cannot find specific version " + gameVersion + " in remote repository"));
        return context.run(new GetTask(downloadProvider.getDownloadCandidates(remoteVersion)));
    }
}
