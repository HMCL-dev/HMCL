// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download;

import org.jackhuang.hmcl.game.GameComponentType;
import org.jackhuang.hmcl.task.TaskStage;
import org.jetbrains.annotations.NotNullByDefault;

import java.util.Objects;

/// Stages shared by game and modpack installation tasks.
@NotNullByDefault
public enum InstallStage implements TaskStage {
    /// Verification and download of game assets.
    ASSETS,

    /// Verification and download of game libraries.
    LIBRARIES,

    /// Installation of a modpack.
    MODPACK,

    /// Download of files required by a modpack.
    MODPACK_DOWNLOAD;

    /// Installation of a specific game component version.
    ///
    /// @param type the component being installed
    /// @param version the exact version identifier
    @NotNullByDefault
    public record Component(GameComponentType type, String version) implements TaskStage {
        /// Creates a stage identified by both the component type and its version.
        public Component {
            Objects.requireNonNull(type);
            Objects.requireNonNull(version);
        }
    }
}
