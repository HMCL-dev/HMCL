// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download;

/// Supplies a download provider for component installation tasks.
public abstract class AbstractDependencyManager implements DependencyManager {

    /// Returns the provider used to resolve download candidates.
    public abstract DownloadProvider getDownloadProvider();
}
