// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.game;

import org.jackhuang.hmcl.task.TaskStage;
import org.jetbrains.annotations.NotNullByDefault;

/// Progress stages for launching a game instance.
@NotNullByDefault
public enum LaunchStage implements TaskStage {
    /// Selects the Java runtime.
    JAVA,

    /// Checks the game files and downloads missing dependencies.
    DEPENDENCIES,

    /// Authenticates the selected account.
    LOGIN,

    /// Waits for the game to start.
    LAUNCH
}
