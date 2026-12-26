// SPDX-FileCopyrightText: Copyright (C) 2022 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download.legacyfabric;

import org.jackhuang.hmcl.download.ComponentRemoteVersion;
import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.fabriclike.FabricLikeInstallTask;
import org.jackhuang.hmcl.game.Artifact;
import org.jackhuang.hmcl.game.GameComponentType;
import org.jackhuang.hmcl.game.GameInstanceManifest;
import org.jetbrains.annotations.NotNullByDefault;

/// Installs the Legacy Fabric loader into an instance from remote launch metadata.
@NotNullByDefault
public final class LegacyFabricInstallTask extends FabricLikeInstallTask {

    /// Creates an installation task for the selected Legacy Fabric loader version.
    ///
    /// @param dependencyManager the dependency manager
    /// @param manifest          the manifest being installed into
    /// @param remoteVersion     the selected Legacy Fabric loader remote version
    public LegacyFabricInstallTask(DefaultDependencyManager dependencyManager, GameInstanceManifest manifest, ComponentRemoteVersion remoteVersion) {
        super(dependencyManager, manifest, remoteVersion);
    }

    /// Legacy Fabric does not require the vanilla main class check used by Fabric.
    @Override
    protected boolean requiresVanillaMainClass() {
        return false;
    }

    /// Returns the repository URL for the artifact group, defaulting to the Fabric repository.
    @Override
    protected String getMavenRepositoryByGroup(String maven) {
        Artifact artifact = Artifact.fromDescriptor(maven);
        return switch (artifact.getGroup()) {
            case "net.fabricmc" -> "https://maven.fabricmc.net/";
            case "net.legacyfabric" -> "https://maven.legacyfabric.net/";
            default -> "https://maven.fabricmc.net/";
        };
    }

    /// Returns the Legacy Fabric component type.
    @Override
    protected GameComponentType getComponentType() {
        return GameComponentType.LEGACY_FABRIC;
    }
}
