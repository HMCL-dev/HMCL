// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download.fabriclike;

import org.jackhuang.hmcl.addon.RemoteAddon;
import org.jackhuang.hmcl.download.ComponentRemoteVersion;
import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.game.GameComponentType;
import org.jackhuang.hmcl.game.GameInstanceManifest;
import org.jackhuang.hmcl.game.GameInstancePatch;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.util.versioning.GameVersionNumber;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

/// Remote API version shared by Fabric API, Legacy Fabric API and Quilt API.
@NotNullByDefault
public class FabricAPILikeRemoteVersion extends ComponentRemoteVersion {

    /// Modrinth project id for Fabric API.
    public static final String FABRIC_API_MODRINTH_ID = "fabric-api";
    /// Modrinth project id for Legacy Fabric API.
    public static final String LEGACY_FABRIC_API_MODRINTH_ID = "legacy-fabric-api";
    /// Modrinth project id for Quilt API (QSL).
    public static final String QSL_MODRINTH_ID = "qsl";

    /// Full version name reported by Modrinth.
    private final String fullVersion;
    /// Modrinth version metadata including the downloadable file.
    private final RemoteAddon.Version version;

    /// Constructor.
    ///
    /// @param type         the game component type represented by this API version
    /// @param gameVersion  the Minecraft version that this remote version suits
    /// @param selfVersion  the version string of the remote version
    /// @param fullVersion  the full version name reported by Modrinth
    /// @param datePublished the publication time of this version
    /// @param version      the Modrinth version metadata
    /// @param urls         the download URLs of this version
    public FabricAPILikeRemoteVersion(GameComponentType type, GameVersionNumber gameVersion, String selfVersion, String fullVersion, Instant datePublished, RemoteAddon.Version version, List<String> urls) {
        super(type, gameVersion, selfVersion, datePublished, Type.UNCATEGORIZED, urls);

        this.fullVersion = fullVersion;
        this.version = version;
    }

    /// Returns the full version name reported by Modrinth.
    @Override
    public String getFullVersion() {
        return fullVersion;
    }

    /// Returns the Modrinth version metadata.
    public RemoteAddon.Version getVersion() {
        return version;
    }

    /// Creates the download task for this API version.
    @Override
    public Task<GameInstancePatch> getInstallTask(
            DefaultDependencyManager dependencyManager,
            GameInstanceManifest baseManifest,
            Path modsDirectory) {
        return new FabricAPILikeInstallTask(this, modsDirectory);
    }

    /// Compares API versions by release date, newest first, ignoring versions of other or unknown types.
    @Override
    public int compareTo(ComponentRemoteVersion o) {
        if (!(o instanceof FabricAPILikeRemoteVersion)) return 0;

        @Nullable Instant thisDate = getReleaseDate();
        @Nullable Instant otherDate = o.getReleaseDate();
        if (thisDate != null && otherDate != null) {
            return -thisDate.compareTo(otherDate);
        }

        return 0;
    }
}
