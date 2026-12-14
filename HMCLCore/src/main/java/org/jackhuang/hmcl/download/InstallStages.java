// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download;

import org.jackhuang.hmcl.game.GameComponentType;
import org.jackhuang.hmcl.task.TaskStage;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

/// Identifies the stages shared by game and modpack installation tasks.
@NotNullByDefault
public final class InstallStages {
    /// Prefix shared by the component stage keys.
    private static final String COMPONENT_PREFIX = "hmcl.install.";

    /// Verification and download of game assets.
    public static final TaskStage ASSETS = new TaskStage("hmcl.install.assets");

    /// Verification and download of game libraries.
    public static final TaskStage LIBRARIES = new TaskStage("hmcl.install.libraries");

    /// Installation of a modpack.
    public static final TaskStage MODPACK = new TaskStage("hmcl.modpack");

    /// Download of files required by a modpack.
    public static final TaskStage MODPACK_DOWNLOAD = new TaskStage("hmcl.modpack.download");

    /// Identifies installation of the given component version.
    public static TaskStage component(GameComponentType type, String version) {
        return new TaskStage(COMPONENT_PREFIX + type.getPatchId(), version);
    }

    /// Returns the component being installed, or null for a non-component stage.
    public static @Nullable GameComponentType componentType(TaskStage stage) {
        String key = stage.key();
        return key.startsWith(COMPONENT_PREFIX) ? GameComponentType.fromPatchId(key.substring(COMPONENT_PREFIX.length())) : null;
    }

    /// Prevents instantiation.
    private InstallStages() {
    }
}
