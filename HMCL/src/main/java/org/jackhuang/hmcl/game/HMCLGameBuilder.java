// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.game;

import org.jackhuang.hmcl.download.DefaultGameBuilder;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

/// Builds game instances and applies HMCL-specific post-installation settings.
@NotNullByDefault
public class HMCLGameBuilder extends DefaultGameBuilder {
    /// Configures a new installation or replacement of the exact supplied update target.
    HMCLGameBuilder(HMCLDependencyManager dependencyManager, GameInstanceID instanceId,
                    @Nullable HMCLGameInstance updateTarget) {
        super(dependencyManager, instanceId, updateTarget);
    }

    /// {@inheritDoc}
    ///
    /// When isolation was enabled, persists the corresponding HMCL instance setting so subsequent
    /// launches use the instance root. A read-only instance retains its existing setting.
    @Override
    protected void onInstanceCommitted(DefaultGameInstance instance) {
        if (isolationEnabled) {
            ((HMCLGameInstance) instance).enableIsolation();
        }
    }
}
