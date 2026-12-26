// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download.fabric;

import org.jackhuang.hmcl.download.ComponentRemoteVersion;
import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.fabriclike.FabricLikeInstallTask;
import org.jackhuang.hmcl.game.GameComponentType;
import org.jackhuang.hmcl.game.GameInstanceManifest;
import org.jetbrains.annotations.NotNullByDefault;

/// Installs the Fabric loader into an instance from remote launch metadata.
@NotNullByDefault
public final class FabricInstallTask extends FabricLikeInstallTask {

    /// Creates an installation task for the selected Fabric loader version.
    ///
    /// @param dependencyManager the dependency manager
    /// @param manifest          the manifest being installed into
    /// @param remoteVersion     the selected Fabric loader remote version
    public FabricInstallTask(DefaultDependencyManager dependencyManager, GameInstanceManifest manifest, ComponentRemoteVersion remoteVersion) {
        super(dependencyManager, manifest, remoteVersion);
    }

    /// Returns the Fabric component type.
    @Override
    protected GameComponentType getComponentType() {
        return GameComponentType.FABRIC;
    }
}
