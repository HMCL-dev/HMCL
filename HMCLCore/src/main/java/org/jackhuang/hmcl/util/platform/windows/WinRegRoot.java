// SPDX-FileCopyrightText: Copyright (C) 2025 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.platform.windows;

import org.jetbrains.annotations.Contract;
import org.jetbrains.annotations.NotNullByDefault;

/// [Predefined Windows registry handles](https://learn.microsoft.com/windows/win32/sysinfo/predefined-keys).
/// Availability depends on the Windows version and registry backend.
@NotNullByDefault
public enum WinRegRoot {
    /// File associations and COM class registrations.
    HKEY_CLASSES_ROOT(0x80000000),
    /// Settings for the current user.
    HKEY_CURRENT_USER(0x80000001),
    /// Machine-wide hardware and software settings.
    HKEY_LOCAL_MACHINE(0x80000002),
    /// User profile hives loaded on this machine.
    HKEY_USERS(0x80000003),
    /// Live data supplied by performance counter providers.
    HKEY_PERFORMANCE_DATA(0x80000004),
    /// US English performance counter names and descriptions.
    HKEY_PERFORMANCE_TEXT(0x80000050),
    /// Localized performance counter names and descriptions.
    HKEY_PERFORMANCE_NLSTEXT(0x80000060),
    /// The active hardware profile.
    HKEY_CURRENT_CONFIG(0x80000005),
    /// Dynamic hardware data on Windows 9x.
    HKEY_DYN_DATA(0x80000006),
    /// Current-user settings local to this machine.
    HKEY_CURRENT_USER_LOCAL_SETTINGS(0x80000007);

    /// The Win32 handle constant before sign extension to pointer size.
    private final int value;

    /// Associates the key with its predefined handle constant.
    WinRegRoot(int value) {
        this.value = value;
    }

    /// Returns the 32-bit Win32 handle constant.
    @Contract(pure = true)
    public int getValue() {
        return value;
    }
}
