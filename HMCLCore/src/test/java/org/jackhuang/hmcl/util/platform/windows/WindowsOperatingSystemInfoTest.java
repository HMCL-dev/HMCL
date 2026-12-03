// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.platform.windows;

import org.jackhuang.hmcl.util.platform.OSVersion;
import org.jackhuang.hmcl.util.platform.OperatingSystemInfo;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/// Verifies Windows operating system name normalization, edition detection, and display release handling.
@NotNullByDefault
final class WindowsOperatingSystemInfoTest {

    /// Registry path for Windows version metadata.
    private static final String CURRENT_VERSION_KEY = "SOFTWARE\\Microsoft\\Windows NT\\CurrentVersion";

    /// Registry path for Windows product type metadata.
    private static final String PRODUCT_OPTIONS_KEY = "SYSTEM\\CurrentControlSet\\Control\\ProductOptions";

    /// Resolves legacy workstation names when newer JVMs report `Windows NT (unknown)`.
    @Test
    void resolvesLegacyWorkstationNamesFromWindowsNT() {
        BasicWinReg workstationReg = regOf(Map.of(PRODUCT_OPTIONS_KEY + "\\ProductType", "WinNT"));

        assertInfo("Windows NT", "Windows NT 4.0",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(4, 0), workstationReg, null));
        assertInfo("Windows 2000", "Windows 2000 5.0.2195",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(5, 0, 2195), workstationReg, null));
        assertInfo("Windows XP", "Windows XP 5.1.2600",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(5, 1, 2600), workstationReg, null));
        assertInfo("Windows XP", "Windows XP 5.2.3790",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(5, 2, 3790), workstationReg, null));
        assertInfo("Windows Vista", "Windows Vista 6.0.6002",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(6, 0, 6002), workstationReg, null));
        assertInfo("Windows 7", "Windows 7 6.1.7601",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(6, 1, 7601), workstationReg, null));
        assertInfo("Windows 8", "Windows 8 6.2.9200",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(6, 2, 9200), workstationReg, null));
        assertInfo("Windows 8.1", "Windows 8.1 6.3.9600",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(6, 3, 9600), workstationReg, null));
        assertInfo("Windows 10", "Windows 10 10.0.19045",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(10, 0, 19045), workstationReg, null));
        assertInfo("Windows 11", "Windows 11 10.0.26100",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(10, 0, 26100), workstationReg, null));
    }

    /// Resolves server names when newer JVMs report `Windows NT (unknown)`.
    @Test
    void resolvesServerNamesFromWindowsNT() {
        BasicWinReg serverReg = regOf(Map.of(PRODUCT_OPTIONS_KEY + "\\ProductType", "ServerNT"));
        BasicWinReg domainControllerReg = regOf(Map.of(PRODUCT_OPTIONS_KEY + "\\ProductType", "LanmanNT"));

        assertInfo("Windows Server 2003", "Windows Server 2003 5.2.3790",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(5, 2, 3790), serverReg, null));
        assertInfo("Windows Server 2008", "Windows Server 2008 6.0.6003",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(6, 0, 6003), serverReg, null));
        assertInfo("Windows Server 2008 R2", "Windows Server 2008 R2 6.1.7601",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(6, 1, 7601), domainControllerReg, null));
        assertInfo("Windows Server 2012", "Windows Server 2012 6.2.9200",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(6, 2, 9200), serverReg, null));
        assertInfo("Windows Server 2012 R2", "Windows Server 2012 R2 6.3.9600",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(6, 3, 9600), serverReg, null));
        assertInfo("Windows Server 2016", "Windows Server 2016 10.0.14393",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(10, 0, 14393), serverReg, null));
        assertInfo("Windows Server 2019", "Windows Server 2019 10.0.17763",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(10, 0, 17763), serverReg, null));
        assertInfo("Windows Server 2022", "Windows Server 2022 10.0.20348",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(10, 0, 20348), serverReg, null));
        assertInfo("Windows Server 2025", "Windows Server 2025 10.0.26100",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(10, 0, 26100), serverReg, null));
    }

    /// Preserves unknown names when version numbers are unrecognized or unparsed.
    @Test
    void preservesUnknownNamesForUnrecognizedVersions() {
        assertInfo("Windows NT (unknown)", "Windows NT (unknown) Unknown",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", OSVersion.Windows.parse("Unknown"), null, null));
        assertInfo("Windows NT (unknown)", "Windows NT (unknown) 5.3",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(5, 3), null, null));
        assertInfo("Windows NT (unknown)", "Windows NT (unknown) 6.4",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(6, 4), null, null));
    }

    /// Normalizes outdated JVM names for Windows 11, newer Windows Server releases, and Windows Server 2003.
    @Test
    void upgradesOutdatedJvmNamesWithoutDowngradingFutureNames() {
        assertInfo("Windows 11", "Windows 11 10.0.22000",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows 10", new OSVersion.Windows(10, 0, 22000), null, null));
        assertInfo("Windows 10", "Windows 10 10.0.19045",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows 10", new OSVersion.Windows(10, 0, 19045), null, null));
        assertInfo("Windows Server 2003", "Windows Server 2003 5.2.3790",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows 2003", new OSVersion.Windows(5, 2, 3790), null, null));

        assertInfo("Windows Server 2019", "Windows Server 2019 10.0.17763",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows Server 2016", new OSVersion.Windows(10, 0, 17763), null, null));
        assertInfo("Windows Server 2022", "Windows Server 2022 10.0.20348",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows Server 2016", new OSVersion.Windows(10, 0, 20348), null, null));
        assertInfo("Windows Server 2022", "Windows Server 2022 10.0.20348",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows Server 2019", new OSVersion.Windows(10, 0, 20348), null, null));
        assertInfo("Windows Server 2025", "Windows Server 2025 10.0.26100",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows Server 2022", new OSVersion.Windows(10, 0, 26100), null, null));

        // Missing build numbers must not downgrade already-known Server names.
        assertInfo("Windows Server 2022", "Windows Server 2022 10.0",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows Server 2022", new OSVersion.Windows(10, 0), null, null));

        // Future names already recognized by newer JVMs must be preserved.
        assertInfo("Windows 12", "Windows 12 10.0.28000",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows 12", new OSVersion.Windows(10, 0, 28000), null, null));
        assertInfo("Windows Server 2028", "Windows Server 2028 10.0.28000",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows Server 2028", new OSVersion.Windows(10, 0, 28000), null, null));
    }

    /// Falls back from ProductType to InstallationType, then GetVersionExW, then safe defaults.
    @Test
    void fallsBackAcrossEditionDetectionSources() {
        BasicWinReg serverCoreReg = regOf(Map.of(CURRENT_VERSION_KEY + "\\InstallationType", "Server Core"));
        assertInfo("Windows Server 2008 R2", "Windows Server 2008 R2 6.1.7601",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(6, 1, 7601), serverCoreReg, null));

        BasicWinReg clientReg = regOf(Map.of(CURRENT_VERSION_KEY + "\\InstallationType", "Client"));
        assertInfo("Windows XP", "Windows XP 5.2.3790",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(5, 2, 3790), clientReg, null));

        Kernel32 serverKernel = kernelWithProductType(WinConstants.VER_NT_SERVER);
        assertInfo("Windows Server 2008 R2", "Windows Server 2008 R2 6.1.7601",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(6, 1, 7601), null, serverKernel));

        Kernel32 workstationKernel = kernelWithProductType(WinConstants.VER_NT_WORKSTATION);
        assertInfo("Windows XP", "Windows XP 5.2.3790",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(5, 2, 3790), null, workstationKernel));

        // Without registry or native product type, 5.2 defaults to Server 2003 while 6.x defaults to client editions.
        assertInfo("Windows Server 2003", "Windows Server 2003 5.2.3790",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(5, 2, 3790), null, null));
        assertInfo("Windows 7", "Windows 7 6.1.7601",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(6, 1, 7601), null, null));
    }

    /// Appends DisplayVersion on modern Windows and falls back to ReleaseId only on pre-20H2 Windows 10 builds.
    @Test
    void appendsDisplayVersionAndLegacyReleaseIdSafely() {
        BasicWinReg win11Reg = regOf(Map.of(
                CURRENT_VERSION_KEY + "\\DisplayVersion", "24H2",
                CURRENT_VERSION_KEY + "\\ReleaseId", "2009"
        ));
        assertInfo("Windows 11 24H2", "Windows 11 24H2 10.0.26100.1742",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows 10", new OSVersion.Windows(10, 0, 26100, 1742), win11Reg, null));

        BasicWinReg win10LegacyReg = regOf(Map.of(CURRENT_VERSION_KEY + "\\ReleaseId", "1809"));
        assertInfo("Windows 10 1809", "Windows 10 1809 10.0.17763.5000",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows 10", new OSVersion.Windows(10, 0, 17763, 5000), win10LegacyReg, null));

        // Frozen ReleaseId "2009" must not be shown when DisplayVersion is absent.
        BasicWinReg frozenReleaseIdReg = regOf(Map.of(CURRENT_VERSION_KEY + "\\ReleaseId", "2009"));
        assertInfo("Windows 10", "Windows 10 10.0.19045",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows 10", new OSVersion.Windows(10, 0, 19045), frozenReleaseIdReg, null));
        assertInfo("Windows 10", "Windows 10 10.0",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows 10", new OSVersion.Windows(10, 0), frozenReleaseIdReg, null));

        // Invalid DisplayVersion values and pre-Windows 10 systems must not append a release suffix.
        BasicWinReg invalidDisplayReg = regOf(Map.of(CURRENT_VERSION_KEY + "\\DisplayVersion", "Dev"));
        assertInfo("Windows 11", "Windows 11 10.0.26100",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows 11", new OSVersion.Windows(10, 0, 26100), invalidDisplayReg, null));
        assertInfo("Windows 7", "Windows 7 6.1.7601",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows 7", new OSVersion.Windows(6, 1, 7601), win11Reg, null));
    }

    /// Tolerates registry and native failures without throwing during system initialization.
    @Test
    void toleratesRegistryAndNativeFailures() {
        BasicWinReg failingReg = new BasicWinReg() {
            @Override
            public boolean exists(WinRegRoot root, String key) {
                throw new IllegalStateException("registry unavailable");
            }

            @Override
            public @Nullable String queryString(WinRegRoot root, String key, String valueName) {
                throw new IllegalStateException("registry unavailable");
            }

            @Override
            public @Unmodifiable List<String> querySubKeyNames(WinRegRoot root, String key) {
                throw new IllegalStateException("registry unavailable");
            }
        };
        Kernel32 failingKernel = (Kernel32) Proxy.newProxyInstance(
                Kernel32.class.getClassLoader(),
                new Class<?>[]{Kernel32.class},
                (proxy, method, args) -> {
                    throw new UnsatisfiedLinkError("GetVersionExW unavailable");
                }
        );

        assertInfo("Windows 7", "Windows 7 6.1.7601",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows NT (unknown)", new OSVersion.Windows(6, 1, 7601), failingReg, failingKernel));
        assertInfo("Windows 11", "Windows 11 10.0.26100",
                WindowsHardwareDetector.detectOperatingSystemInfo("Windows 10", new OSVersion.Windows(10, 0, 26100), failingReg, failingKernel));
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

    /// Creates a [Kernel32] proxy whose `GetVersionExW` populates `wProductType` with the supplied value.
    private static Kernel32 kernelWithProductType(byte productType) {
        return (Kernel32) Proxy.newProxyInstance(
                Kernel32.class.getClassLoader(),
                new Class<?>[]{Kernel32.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("GetVersionExW") && args != null && args.length == 1
                            && args[0] instanceof WinTypes.OSVERSIONINFOEXW info) {
                        info.wProductType = productType;
                        return true;
                    }
                    throw new UnsupportedOperationException(method.getName());
                }
        );
    }
}
