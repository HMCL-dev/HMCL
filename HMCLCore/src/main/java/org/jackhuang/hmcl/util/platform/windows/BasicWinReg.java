// SPDX-FileCopyrightText: Copyright (C) 2025 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.platform.windows;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/// Read-only registry access. Paths are relative to the hive. Backends may be limited
/// to names and text representable in the Windows ANSI code page.
@NotNullByDefault
public interface BasicWinReg {
    /// Returns the full backend when available, otherwise the Windows preferences reader.
    /// Returns null when neither backend is available.
    static @Nullable BasicWinReg getInstance() {
        return WinReg.INSTANCE != null ? WinReg.INSTANCE : PreferencesWinReg.INSTANCE;
    }

    /// Returns whether the key can be opened for reading.
    boolean exists(WinReg.HKEY root, String key);

    /// Reads a string value, or the default value for an empty name.
    /// Returns null for missing, unreadable or unsupported values. All backends support REG_SZ.
    @Nullable String queryString(WinReg.HKEY root, String key, String valueName);

    /// Lists immediate child names. A missing or unreadable key yields an empty list.
    List<String> querySubKeyNames(WinReg.HKEY root, String key);

    /// Lists immediate child paths relative to the hive, accepting a parent with or without a trailing backslash.
    default List<String> querySubKeys(WinReg.HKEY root, String key) {
        String prefix = key.isEmpty() || key.endsWith("\\") ? key : key + "\\";
        List<String> paths = new ArrayList<>();
        for (String name : querySubKeyNames(root, key))
            paths.add(prefix + name);
        return paths;
    }
}
