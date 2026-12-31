// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.setting;

/// Selects the root directory for shared downloads.
public enum EnumCommonDirectory {
    /// Uses [LauncherSettings#getDefaultCommonDirectory()].
    DEFAULT,
    /// Uses the custom path when it is nonblank.
    CUSTOM
}
