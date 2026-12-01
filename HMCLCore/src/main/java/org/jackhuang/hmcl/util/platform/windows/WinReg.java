// SPDX-FileCopyrightText: Copyright (C) 2025 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.platform.windows;

import com.sun.jna.Memory;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.PointerByReference;
import org.jackhuang.hmcl.util.platform.NativeUtils;
import org.jetbrains.annotations.Contract;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Accesses the local Windows registry. Key paths are relative to the supplied [HKEY]
/// and use backslashes between components. An empty value name selects the key's default value.
///
/// @author Glavo
@NotNullByDefault
public sealed abstract class WinReg implements BasicWinReg {

    /// The full registry backend, or `null` when JNA registry access is unavailable.
    public static final @Nullable WinReg INSTANCE = NativeUtils.USE_JNA && Advapi32.INSTANCE != null
            ? new JNAWinReg(Advapi32.INSTANCE) : null;

    /// [Predefined Windows registry handles](https://learn.microsoft.com/windows/win32/sysinfo/predefined-keys).
    /// Availability depends on the Windows version and registry backend.
    public enum HKEY {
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
        HKEY(int value) {
            this.value = value;
        }

        /// Returns the 32-bit Win32 handle constant.
        @Contract(pure = true)
        public int getValue() {
            return value;
        }
    }

    /// Returns the text of a string-valued registry entry.
    @Override
    public final @Nullable String queryString(HKEY root, String key, String valueName) {
        @Nullable Object value = queryValue(root, key, valueName);
        return value instanceof String text ? text : null;
    }

    /// Returns text as a `String` and multi-string values as a `String[]`. Expandable text retains its variable references.
    /// DWORD and QWORD values retain their bit patterns in an `Integer` or `Long`. Binary and untyped data use `byte[]`.
    /// Returns `null` for missing, unreadable or unsupported values.
    public abstract @Nullable Object queryValue(HKEY root, String key, String valueName);

    /// Creates the key if needed and writes or replaces a `REG_SZ` value. Returns whether the write succeeded.
    public abstract boolean setValue(HKEY root, String key, String valueName, String value);

    /// Deletes the specified value and returns whether deletion succeeded. The containing key is preserved.
    public abstract boolean deleteValue(HKEY root, String key, String valueName);

    /// Accesses the registry through the Unicode Advapi32 functions.
    private static final class JNAWinReg extends WinReg {

        /// Native registry functions for opening, querying and closing keys.
        private final Advapi32 advapi32;

        /// Uses the supplied Advapi32 binding.
        JNAWinReg(Advapi32 advapi32) {
            this.advapi32 = advapi32;
        }

        /// Sign-extends the predefined Win32 handle to pointer size.
        private static Pointer toPointer(HKEY root) {
            return Pointer.createConstant((long) root.getValue());
        }

        /// {@inheritDoc}
        @Override
        public boolean exists(HKEY root, String key) {
            PointerByReference phkKey = new PointerByReference();
            int status = advapi32.RegOpenKeyExW(toPointer(root), new WString(key), 0, WinConstants.KEY_READ, phkKey);

            if (status == WinConstants.ERROR_SUCCESS) {
                advapi32.RegCloseKey(phkKey.getValue());
                return true;
            } else
                return false;
        }

        /// Throws if the registry returned a different byte count than expected.
        private static void checkLength(int expected, int actual) {
            if (expected != actual) {
                throw new IllegalStateException("Expected " + expected + " bytes, but got " + actual);
            }
        }

        /// {@inheritDoc}
        @Override
        public @Nullable Object queryValue(HKEY root, String key, String valueName) {
            PointerByReference phkKey = new PointerByReference();
            if (advapi32.RegOpenKeyExW(toPointer(root), new WString(key), 0, WinConstants.KEY_READ, phkKey) != WinConstants.ERROR_SUCCESS)
                return null;

            Pointer hkey = phkKey.getValue();
            try {
                IntByReference lpType = new IntByReference();
                IntByReference lpcbData = new IntByReference();
                int status = advapi32.RegQueryValueExW(hkey, new WString(valueName), null, lpType, null, lpcbData);
                if (status != WinConstants.ERROR_SUCCESS) {
                    if (status == WinConstants.ERROR_FILE_NOT_FOUND)
                        return null;
                    else
                        throw new RuntimeException("Failed to query value: " + status);
                }

                int type = lpType.getValue();
                int cbData = lpcbData.getValue();

                try (Memory lpData = new Memory(cbData)) {
                    status = advapi32.RegQueryValueExW(hkey, new WString(valueName), null, null, lpData, lpcbData);
                    if (status != WinConstants.ERROR_SUCCESS) {
                        if (status == WinConstants.ERROR_FILE_NOT_FOUND)
                            return null;
                        else
                            throw new RuntimeException("Failed to query value: " + status);
                    }

                    checkLength(cbData, lpcbData.getValue());

                    switch (type) {
                        case WinConstants.REG_NONE:
                        case WinConstants.REG_BINARY:
                            return lpData.getByteArray(0L, cbData);
                        case WinConstants.REG_DWORD_LITTLE_ENDIAN:
                        case WinConstants.REG_DWORD_BIG_ENDIAN: {
                            checkLength(4, cbData);
                            int value = lpData.getInt(0L);
                            ByteOrder expectedOrder = type == WinConstants.REG_DWORD_LITTLE_ENDIAN ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN;
                            if (expectedOrder != ByteOrder.nativeOrder())
                                value = Integer.reverseBytes(value);
                            return value;
                        }
                        case WinConstants.REG_QWORD_LITTLE_ENDIAN: {
                            checkLength(8, cbData);
                            long value = lpData.getLong(0L);
                            if (ByteOrder.nativeOrder() != ByteOrder.LITTLE_ENDIAN)
                                value = Long.reverseBytes(value);
                            return value;
                        }
                        case WinConstants.REG_SZ:
                        case WinConstants.REG_EXPAND_SZ:
                        case WinConstants.REG_LINK: {
                            if (cbData < 2)
                                throw new RuntimeException("Illegal length: " + cbData);
                            if (lpData.getChar(cbData - 2) != '\0')
                                throw new RuntimeException("The string does not end with \\0");

                            return lpData.getWideString(0L);
                        }
                        case WinConstants.REG_MULTI_SZ: {
                            String str = new String(lpData.getByteArray(0L, cbData), StandardCharsets.UTF_16LE);

                            var result = new ArrayList<String>();
                            for (int start = 0; start < str.length(); ) {
                                final int end = str.indexOf('\0', start);
                                if (end < 0) {
                                    result.add(str.substring(start));
                                    break;
                                } else if (end == start && end == str.length() - 1) {
                                    // The terminator of the array
                                    break;
                                }

                                result.add(str.substring(start, end));
                                start = end + 1;
                            }

                            return result.toArray(new String[0]);
                        }
                        default:
                            throw new RuntimeException("Unknown reg type: " + type);
                    }
                }
            } catch (Throwable e) {
                LOG.warning("Failed to query value", e);
            } finally {
                advapi32.RegCloseKey(hkey);
            }

            return null;
        }

        /// Returns the names collected before enumeration finishes or the native enumerator reports an error.
        @Override
        public List<String> querySubKeyNames(HKEY root, String key) {
            PointerByReference phkKey = new PointerByReference();
            if (advapi32.RegOpenKeyExW(toPointer(root), new WString(key), 0, WinConstants.KEY_READ, phkKey) != WinConstants.ERROR_SUCCESS)
                return Collections.emptyList();

            Pointer hkey = phkKey.getValue();
            try {
                ArrayList<String> res = new ArrayList<>();
                int maxKeyLength = 256;
                try (Memory lpName = new Memory(maxKeyLength * 2)) {
                    IntByReference lpcchName = new IntByReference();
                    int i = 0;

                    while (true) {
                        lpcchName.setValue(maxKeyLength);
                        int status = advapi32.RegEnumKeyExW(hkey, i, lpName, lpcchName, null, null, null, null);
                        if (status == WinConstants.ERROR_SUCCESS) {
                            res.add(lpName.getWideString(0L));
                            i++;
                        } else {
                            if (status != WinConstants.ERROR_NO_MORE_ITEMS)
                                LOG.warning("Failed to enum key: " + status);
                            break;
                        }
                    }
                }
                return res;
            } catch (Throwable e) {
                LOG.warning("Failed to query keys", e);
            } finally {
                advapi32.RegCloseKey(hkey);
            }

            return Collections.emptyList();
        }

        /// {@inheritDoc}
        @Override
        public boolean setValue(HKEY root, String key, String valueName, String value) {
            PointerByReference phkKey = new PointerByReference();
            int status = advapi32.RegCreateKeyExW(
                    toPointer(root),
                    new WString(key),
                    0,
                    null,
                    WinConstants.REG_OPTION_NON_VOLATILE,
                    WinConstants.KEY_WRITE,
                    null,
                    phkKey,
                    null
            );

            if (status != WinConstants.ERROR_SUCCESS) {
                return false;
            }

            Pointer hkey = phkKey.getValue();
            try {
                byte @Unmodifiable [] data = (value + "\0").getBytes(StandardCharsets.UTF_16LE);
                try (Memory mem = new Memory(data.length)) {
                    mem.write(0, data, 0, data.length);
                    status = advapi32.RegSetValueExW(
                            hkey,
                            new WString(valueName),
                            0,
                            WinConstants.REG_SZ,
                            mem,
                            data.length
                    );
                }
                return status == WinConstants.ERROR_SUCCESS;
            } finally {
                advapi32.RegCloseKey(hkey);
            }
        }

        /// {@inheritDoc}
        @Override
        public boolean deleteValue(HKEY root, String key, String valueName) {
            PointerByReference phkKey = new PointerByReference();
            int status = advapi32.RegOpenKeyExW(toPointer(root), new WString(key), 0, WinConstants.KEY_SET_VALUE, phkKey);

            if (status != WinConstants.ERROR_SUCCESS) {
                return false;
            }

            Pointer hkey = phkKey.getValue();
            try {
                status = advapi32.RegDeleteValueW(hkey, new WString(valueName));
                return status == WinConstants.ERROR_SUCCESS;
            } finally {
                advapi32.RegCloseKey(hkey);
            }
        }
    }
}
