// SPDX-FileCopyrightText: Copyright (C) 2025 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.platform.windows;

import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import org.jackhuang.hmcl.util.platform.NativeUtils;
import org.jackhuang.hmcl.util.platform.OSVersion;
import org.jackhuang.hmcl.util.platform.OperatingSystem;
import org.jackhuang.hmcl.util.platform.OperatingSystemInfo;
import org.jackhuang.hmcl.util.platform.SystemInfo;
import org.jackhuang.hmcl.util.platform.hardware.CentralProcessor;
import org.jackhuang.hmcl.util.platform.hardware.DeviceInfo;
import org.jackhuang.hmcl.util.platform.hardware.GraphicsCard;
import org.jackhuang.hmcl.util.platform.hardware.HardwareDetector;
import org.jackhuang.hmcl.util.platform.hardware.PageFileConfiguration;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Detects Windows system and hardware information.
///
/// @author Glavo
@NotNullByDefault
public final class WindowsHardwareDetector extends HardwareDetector {

    /// Registry path storing Windows version and release metadata.
    private static final String CURRENT_VERSION_REG_KEY = "SOFTWARE\\Microsoft\\Windows NT\\CurrentVersion";

    /// Registry path storing the Windows product type (`WinNT`, `ServerNT`, or `LanmanNT`).
    private static final String PRODUCT_OPTIONS_REG_KEY = "SYSTEM\\CurrentControlSet\\Control\\ProductOptions";

    /// Pattern matching Windows half-year display versions such as `22H2` or `24H2`.
    private static final Pattern DISPLAY_VERSION_PATTERN = Pattern.compile("[0-9]{2}H[0-9]");

    /// Pattern matching legacy Windows 10 four-digit release identifiers such as `1809` or `2004`.
    private static final Pattern RELEASE_ID_PATTERN = Pattern.compile("[0-9]{4}");

    /// A page file path followed by its initial and maximum sizes in MiB.
    private static final Pattern PAGE_FILE_SETTING = Pattern.compile("^(.+)\\s+([0-9]+)\\s+([0-9]+)$");

    /// An absolute drive path, including the wildcard drive used by automatic management.
    private static final Pattern PAGE_FILE_PATH = Pattern.compile("(?i)^[a-z?]:\\\\[^\\r\\n]+$");

    /// Returns the Windows name and version, normalizing outdated or generic JVM names and appending the display release when available.
    @Override
    public OperatingSystemInfo detectOperatingSystemInfo() {
        if (SystemInfo.CURRENT_OS != OperatingSystem.WINDOWS)
            return super.detectOperatingSystemInfo();

        return detectOperatingSystemInfo(
                System.getProperty("os.name", "Unknown"),
                SystemInfo.SYSTEM_VERSION,
                BasicWinReg.getInstance(),
                Kernel32.INSTANCE
        );
    }

    /// Resolves Windows display information from JVM properties, version numbers, registry metadata, and native fallback queries.
    static OperatingSystemInfo detectOperatingSystemInfo(
            String osName,
            OSVersion version,
            @Nullable BasicWinReg reg,
            @Nullable Kernel32 kernel32
    ) {
        String systemName = version instanceof OSVersion.Windows winVer
                ? resolveWindowsName(osName, winVer, reg, kernel32)
                : osName;

        if (version.isAtLeast(OSVersion.WINDOWS_10) && reg != null) {
            @Nullable String displayRelease = queryWindowsDisplayRelease(version, reg);
            if (displayRelease != null)
                systemName += " " + displayRelease;
        }
        return new OperatingSystemInfo(systemName, systemName + ' ' + version.getVersion());
    }

    /// Normalizes outdated or generic Windows names reported by the JVM using the version numbers and edition type.
    private static String resolveWindowsName(
            String systemName,
            OSVersion.Windows version,
            @Nullable BasicWinReg reg,
            @Nullable Kernel32 kernel32
    ) {
        int major = version.major();
        int minor = version.minor();
        int build = version.build();

        // Older Java releases identify Windows 11 as Windows 10.
        if (systemName.equals("Windows 10")) {
            return version.isAtLeast(OSVersion.WINDOWS_11) ? "Windows 11" : systemName;
        }

        // Older Java releases identify newer Windows Server releases as an earlier Server version.
        if (major == 10 && minor == 0
                && (systemName.equals("Windows Server 2016")
                || systemName.equals("Windows Server 2019")
                || systemName.equals("Windows Server 2022"))) {
            if (build >= 26040)
                return "Windows Server 2025";
            if (build >= 20348)
                return "Windows Server 2022";
            if (build >= 17763 && systemName.equals("Windows Server 2016"))
                return "Windows Server 2019";
            return systemName;
        }

        // OpenJDK historically reported Windows Server 2003 as "Windows 2003".
        if (systemName.equals("Windows 2003")) {
            return "Windows Server 2003";
        }

        // Newer Java releases (e.g. JDK 25.0.3+) dropped legacy Windows name detection and report "Windows NT (unknown)".
        // https://github.com/HMCL-dev/HMCL/issues/7399
        if (systemName.startsWith("Windows NT")) {
            if (major > 0 && major <= 4) {
                return "Windows NT";
            } else if (major == 5) {
                return switch (minor) {
                    case 0 -> "Windows 2000";
                    case 1 -> "Windows XP";
                    case 2 -> Boolean.FALSE.equals(detectServerEdition(reg, kernel32))
                            ? "Windows XP"
                            : "Windows Server 2003";
                    default -> systemName;
                };
            } else if (major == 6 && minor >= 0 && minor <= 3) {
                boolean server = Boolean.TRUE.equals(detectServerEdition(reg, kernel32));
                return switch (minor) {
                    case 0 -> server ? "Windows Server 2008" : "Windows Vista";
                    case 1 -> server ? "Windows Server 2008 R2" : "Windows 7";
                    case 2 -> server ? "Windows Server 2012" : "Windows 8";
                    case 3 -> server ? "Windows Server 2012 R2" : "Windows 8.1";
                    default -> systemName;
                };
            } else if (major == 10 && minor == 0) {
                if (Boolean.TRUE.equals(detectServerEdition(reg, kernel32))) {
                    if (build >= 26040)
                        return "Windows Server 2025";
                    if (build >= 20348)
                        return "Windows Server 2022";
                    if (build >= 17763)
                        return "Windows Server 2019";
                    return "Windows Server 2016";
                }
                return version.isAtLeast(OSVersion.WINDOWS_11) ? "Windows 11" : "Windows 10";
            }
        }

        return systemName;
    }

    /// Determines whether the Windows installation is a server edition.
    /// Returns `true` for server or domain controller installations, `false` for workstation installations,
    /// or `null` when neither the registry nor `GetVersionExW` provides a recognized product type.
    private static @Nullable Boolean detectServerEdition(@Nullable BasicWinReg reg, @Nullable Kernel32 kernel32) {
        if (reg != null) {
            try {
                @Nullable String productType = reg.queryString(WinRegRoot.HKEY_LOCAL_MACHINE,
                        PRODUCT_OPTIONS_REG_KEY, "ProductType");
                if (productType != null) {
                    productType = productType.strip();
                    if (productType.equalsIgnoreCase("WinNT"))
                        return false;
                    if (productType.equalsIgnoreCase("ServerNT") || productType.equalsIgnoreCase("LanmanNT"))
                        return true;
                }

                @Nullable String installationType = reg.queryString(WinRegRoot.HKEY_LOCAL_MACHINE,
                        CURRENT_VERSION_REG_KEY, "InstallationType");
                if (installationType != null) {
                    installationType = installationType.strip();
                    if (installationType.equalsIgnoreCase("Client"))
                        return false;
                    if (installationType.equalsIgnoreCase("Server")
                            || installationType.equalsIgnoreCase("Server Core")
                            || installationType.equalsIgnoreCase("Nano Server"))
                        return true;
                }
            } catch (RuntimeException | LinkageError e) {
                LOG.warning("Failed to detect Windows product type from registry", e);
            }
        }

        if (kernel32 != null) {
            try {
                var versionInfo = new WinTypes.OSVERSIONINFOEXW();
                if (kernel32.GetVersionExW(versionInfo)) {
                    if (versionInfo.wProductType == WinConstants.VER_NT_WORKSTATION)
                        return false;
                    if (versionInfo.wProductType == WinConstants.VER_NT_SERVER
                            || versionInfo.wProductType == WinConstants.VER_NT_DOMAIN_CONTROLLER)
                        return true;
                }
            } catch (RuntimeException | LinkageError e) {
                LOG.warning("Failed to detect Windows product type using GetVersionExW", e);
            }
        }

        return null;
    }

    /// Reads the Windows display release identifier (such as `24H2` or legacy `1809`) from the registry.
    private static @Nullable String queryWindowsDisplayRelease(OSVersion version, BasicWinReg reg) {
        try {
            @Nullable String displayVersion = reg.queryString(WinRegRoot.HKEY_LOCAL_MACHINE,
                    CURRENT_VERSION_REG_KEY, "DisplayVersion");
            if (displayVersion != null) {
                displayVersion = displayVersion.strip();
                if (DISPLAY_VERSION_PATTERN.matcher(displayVersion).matches())
                    return displayVersion;
            }

            // Windows 10 versions 1511 through 2004 (up to build 19041) store the release in ReleaseId.
            // Starting with 20H2 (build 19042), ReleaseId is frozen at "2009" and superseded by DisplayVersion.
            if (version instanceof OSVersion.Windows winVer
                    && winVer.major() == 10
                    && winVer.minor() == 0
                    && winVer.build() <= 19041) {
                @Nullable String releaseId = reg.queryString(WinRegRoot.HKEY_LOCAL_MACHINE,
                        CURRENT_VERSION_REG_KEY, "ReleaseId");
                if (releaseId != null) {
                    releaseId = releaseId.strip();
                    if (RELEASE_ID_PATTERN.matcher(releaseId).matches() && !"2009".equals(releaseId))
                        return releaseId;
                }
            }
        } catch (RuntimeException | LinkageError e) {
            LOG.warning("Failed to query Windows display version", e);
        }
        return null;
    }

    /// Detects Windows processors, using the default detector when native information is unavailable.
    @Override
    public @Unmodifiable List<CentralProcessor> detectCentralProcessors() {
        @Unmodifiable List<CentralProcessor> processors = WindowsCPUDetector.detect();
        return processors.isEmpty() ? super.detectCentralProcessors() : processors;
    }

    /// Returns an immutable graphics card list, empty if detection is unsupported or fails.
    @Override
    public @Unmodifiable List<GraphicsCard> detectGraphicsCards() {
        return WindowsGPUDetector.detect();
    }

    /// Reads the system product name from the Windows BIOS registry key.
    ///
    /// Applies the shared hardware model name cleaning and placeholder filtering to produce a simple device identity.
    /// Returns `null` outside Windows, when registry access is unavailable, or if the value
    /// is missing, not a string, invalid, or cannot be read.
    @Override
    public @Nullable DeviceInfo detectDeviceInfo() {
        if (SystemInfo.CURRENT_OS != OperatingSystem.WINDOWS)
            return null;

        try {
            @Nullable BasicWinReg registry = BasicWinReg.getInstance();
            if (registry == null)
                return null;

            @Nullable String value = registry.queryString(WinRegRoot.HKEY_LOCAL_MACHINE,
                    "HARDWARE\\DESCRIPTION\\System\\BIOS", "SystemProductName");
            @Nullable String name = value == null ? null : cleanDeviceName(value);
            return name == null ? null : new DeviceInfo.Simple(name);
        } catch (RuntimeException | LinkageError e) {
            LOG.warning("Failed to detect device name", e);
            return null;
        }
    }

    /// Queries current page file capacity in bytes; returns zero for no page files, or -1 on failure.
    @Override
    public long getTotalPageFileSize() {
        if (!NativeUtils.USE_JNA)
            return -1;

        try {
            @Nullable Kernel32 kernel32 = Kernel32.INSTANCE;
            @Nullable Psapi psapi = Psapi.INSTANCE;
            if (kernel32 == null || psapi == null)
                return -1;

            var systemInfo = new WinTypes.SYSTEM_INFO();
            kernel32.GetSystemInfo(systemInfo);
            return queryTotalPageFileSize(psapi, Integer.toUnsignedLong(systemInfo.dwPageSize));
        } catch (RuntimeException | LinkageError e) {
            LOG.warning("Failed to query page file capacity", e);
            return -1;
        }
    }

    /// Sums a complete enumeration in bytes; rejects invalid sizes, overflow, and partial results.
    static long queryTotalPageFileSize(Psapi psapi, long pageSize) {
        if (pageSize <= 0)
            return -1;

        long[] totalBytes = {0};
        boolean success = psapi.EnumPageFilesW((@Nullable Pointer context, WinTypes.ENUM_PAGE_FILE_INFORMATION information, WString fileName) -> {
            try {
                long pages = information.TotalSize.longValue();
                if (pages < 0)
                    throw new ArithmeticException("Page count exceeds the signed 64-bit range");
                totalBytes[0] = Math.addExact(totalBytes[0], Math.multiplyExact(pages, pageSize));
                return true;
            } catch (ArithmeticException e) {
                // Exceptions must not escape through the native callback boundary.
                totalBytes[0] = -1;
                return false;
            }
        }, null);
        if (!success) {
            LOG.warning("Failed to enumerate page files: " + Native.getLastError());
            return -1;
        }
        return totalBytes[0];
    }

    /// Reads configured limits independently of active allocations; unavailable or invalid settings remain unknown.
    ///
    /// @see <a href="https://learn.microsoft.com/windows/win32/cimwin32prov/win32-pagefilesetting">Win32_PageFileSetting and its PagingFiles registry mapping</a>
    @Override
    public PageFileConfiguration getPageFileConfiguration() {
        try {
            @Nullable WinReg registry = WinReg.INSTANCE;
            if (registry == null)
                return PageFileConfiguration.UNKNOWN;

            @Nullable Object value = registry.queryValue(WinRegRoot.HKEY_LOCAL_MACHINE,
                    "SYSTEM\\CurrentControlSet\\Control\\Session Manager\\Memory Management", "PagingFiles");
            return value instanceof String[] entries ? parsePageFileConfiguration(entries) : PageFileConfiguration.UNKNOWN;
        } catch (RuntimeException | LinkageError e) {
            LOG.warning("Failed to query page file configuration", e);
            return PageFileConfiguration.UNKNOWN;
        }
    }

    /// Aggregates complete registry entries; any malformed or duplicate entry makes the result unknown.
    ///
    /// @see <a href="https://learn.microsoft.com/windows/win32/cimwin32prov/win32-pagefilesetting">Win32_PageFileSetting</a>
    static PageFileConfiguration parsePageFileConfiguration(String[] entries) {
        if (entries.length == 0)
            return PageFileConfiguration.UNKNOWN;

        boolean hasManual = false;
        boolean hasSystemManaged = false;
        long maximumBytes = 0;
        Set<String> paths = new HashSet<>();
        try {
            for (String entry : entries) {
                String path = entry.strip();
                long initialSize = 0;
                long maximumSize = 0;
                Matcher matcher = PAGE_FILE_SETTING.matcher(path);
                if (matcher.matches()) {
                    path = matcher.group(1).strip();
                    initialSize = Long.parseLong(matcher.group(2));
                    maximumSize = Long.parseLong(matcher.group(3));
                } else if (!path.equalsIgnoreCase("?:\\pagefile.sys")) {
                    return PageFileConfiguration.UNKNOWN;
                }

                if (path.startsWith("\"") && path.endsWith("\"") && path.length() >= 2)
                    path = path.substring(1, path.length() - 1);
                if (!PAGE_FILE_PATH.matcher(path).matches() || !paths.add(path.toLowerCase(Locale.ROOT)))
                    return PageFileConfiguration.UNKNOWN;

                // A wildcard entry without sizes and explicit 0/0 sizes both request system management.
                if (initialSize == 0 && maximumSize == 0) {
                    hasSystemManaged = true;
                } else {
                    if (maximumSize < initialSize || maximumSize == 0 || path.charAt(0) == '?')
                        return PageFileConfiguration.UNKNOWN;
                    maximumBytes = Math.addExact(maximumBytes, Math.multiplyExact(maximumSize, 1024L * 1024));
                    hasManual = true;
                }
            }
        } catch (NumberFormatException | ArithmeticException e) {
            return PageFileConfiguration.UNKNOWN;
        }

        if (hasSystemManaged)
            return new PageFileConfiguration(-1, hasManual ? PageFileConfiguration.Mode.MIXED : PageFileConfiguration.Mode.SYSTEM_MANAGED);
        return new PageFileConfiguration(maximumBytes, PageFileConfiguration.Mode.MANUAL);
    }

    @Override
    public long getTotalMemorySize() {
        if (NativeUtils.USE_JNA) {
            Kernel32 kernel32 = Kernel32.INSTANCE;
            if (kernel32 != null) {
                WinTypes.MEMORYSTATUSEX status = new WinTypes.MEMORYSTATUSEX();
                if (kernel32.GlobalMemoryStatusEx(status))
                    return status.ullTotalPhys;
                else
                    LOG.warning("Failed to get memory status: " + kernel32.GetLastError());
            }
        }

        return super.getTotalMemorySize();
    }

    @Override
    public long getFreeMemorySize() {
        if (NativeUtils.USE_JNA) {
            Kernel32 kernel32 = Kernel32.INSTANCE;
            if (kernel32 != null) {
                WinTypes.MEMORYSTATUSEX status = new WinTypes.MEMORYSTATUSEX();
                if (kernel32.GlobalMemoryStatusEx(status))
                    return status.ullAvailPhys;
                else
                    LOG.warning("Failed to get memory status: " + kernel32.GetLastError());
            }
        }

        return super.getFreeMemorySize();
    }
}
