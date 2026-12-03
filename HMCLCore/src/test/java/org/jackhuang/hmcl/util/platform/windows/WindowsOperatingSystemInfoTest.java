// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.platform.windows;

import org.jackhuang.hmcl.util.platform.OSVersion;
import org.jackhuang.hmcl.util.platform.OperatingSystemInfo;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/// Verifies Windows operating system name normalization and display version handling.
@NotNullByDefault
final class WindowsOperatingSystemInfoTest {

    /// Registry path for Windows product type metadata.
    private static final String PRODUCT_OPTIONS_KEY = "SYSTEM\\CurrentControlSet\\Control\\ProductOptions";

    /// Registry path for Windows version metadata.
    private static final String CURRENT_VERSION_KEY = "SOFTWARE\\Microsoft\\Windows NT\\CurrentVersion";

    /// Resolves legacy workstation and server names when newer JVMs report `Windows NT (unknown)`.
    @Test
    void resolvesLegacyNamesFromWindowsNT() {
        BasicWinReg workstationReg = regOf(Map.of(PRODUCT_OPTIONS_KEY + "\\ProductType", "WinNT"));
        BasicWinReg serverReg = regOf(Map.of(PRODUCT_OPTIONS_KEY + "\\ProductType", "ServerNT"));
        BasicWinReg domainControllerReg = regOf(Map.of(PRODUCT_OPTIONS_KEY + "\\ProductType", "LanmanNT"));

        assertInfo("Windows 2000", "Windows 2000 5.0.2195",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(5, 0, 2195), workstationReg));
        assertInfo("Windows XP", "Windows XP 5.1.2600",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(5, 1, 2600), workstationReg));
        assertInfo("Windows XP", "Windows XP 5.2.3790",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(5, 2, 3790), workstationReg));
        assertInfo("Windows Server 2003", "Windows Server 2003 5.2.3790",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(5, 2, 3790), serverReg));
        assertInfo("Windows Server 2003", "Windows Server 2003 5.2.3790",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(5, 2, 3790), null));

        assertInfo("Windows Vista", "Windows Vista 6.0.6002",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(6, 0, 6002), workstationReg));
        assertInfo("Windows Server 2008", "Windows Server 2008 6.0.6003",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(6, 0, 6003), serverReg));
        assertInfo("Windows 7", "Windows 7 6.1.7601",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(6, 1, 7601), workstationReg));
        assertInfo("Windows 7", "Windows 7 6.1.7601",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(6, 1, 7601), null));
        assertInfo("Windows Server 2008 R2", "Windows Server 2008 R2 6.1.7601",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(6, 1, 7601), domainControllerReg));
        assertInfo("Windows 8", "Windows 8 6.2.9200",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(6, 2, 9200), workstationReg));
        assertInfo("Windows Server 2012", "Windows Server 2012 6.2.9200",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(6, 2, 9200), serverReg));
        assertInfo("Windows 8.1", "Windows 8.1 6.3.9600",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(6, 3, 9600), workstationReg));
        assertInfo("Windows Server 2012 R2", "Windows Server 2012 R2 6.3.9600",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(6, 3, 9600), serverReg));
    }

    /// Corrects Windows 11 reported as Windows 10 and appends DisplayVersion when valid.
    @Test
    void correctsWindows11AndAppendsDisplayVersion() {
        BasicWinReg reg = regOf(Map.of(CURRENT_VERSION_KEY + "\\DisplayVersion", "24H2"));

        assertInfo("Windows 11 24H2", "Windows 11 24H2 10.0.26100",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows 10", new OSVersion.Windows(10, 0, 26100), reg));
        assertInfo("Windows 10 24H2", "Windows 10 24H2 10.0.19045",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows 10", new OSVersion.Windows(10, 0, 19045), reg));
        assertInfo("Windows 7", "Windows 7 6.1.7601",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows 7", new OSVersion.Windows(6, 1, 7601), reg));
    }

    /// Asserts both the display name and description of a detected [OperatingSystemInfo].
    private static void assertInfo(String expectedName, String expectedDescription, OperatingSystemInfo actual) {
        assertEquals(new OperatingSystemInfo(expectedName, expectedDescription), actual);
    }

    /// Creates an in-memory [BasicWinReg] backed by `HKLM` `"key\\valueName"` entries.
    private static BasicWinReg regOf(@Unmodifiable Map<String, String> values) {
        return new BasicWinReg() {
            @Override
            public boolean exists(WinRegRoot root, String key) {
                return false;
            }

            @Override
            public @Nullable String queryString(WinRegRoot root, String key, String valueName) {
                return root == WinRegRoot.HKEY_LOCAL_MACHINE ? values.get(key + "\\" + valueName) : null;
            }

            @Override
            public @Unmodifiable List<String> querySubKeyNames(WinRegRoot root, String key) {
                return List.of();
            }
        };
    }
}
