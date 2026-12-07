// SPDX-FileCopyrightText: Copyright (C) 2025 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.platform.windows;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.PointerByReference;
import org.jackhuang.hmcl.util.platform.NativeUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Accesses the local Windows registry. Key paths are relative to the supplied [WinRegRoot]
/// and use backslashes between components. An empty value name selects the key's default value.
///
/// @author Glavo
@NotNullByDefault
public sealed abstract class WinReg implements BasicWinReg {

    /// The full registry backend, or `null` when JNA registry access is unavailable.
    public static final @Nullable WinReg INSTANCE = NativeUtils.USE_JNA && Advapi32.INSTANCE != null
            ? new JNAWinReg(Advapi32.INSTANCE) : null;

    /// Returns the text of a string-valued registry entry.
    @Override
    public final @Nullable String queryString(WinRegRoot root, String key, String valueName) {
        @Nullable Object value = queryValue(root, key, valueName);
        return value instanceof String text ? text : null;
    }

    /// Returns text as a `String` and multi-string values as a `String[]`. Expandable text retains its variable references.
    /// DWORD and QWORD values retain their bit patterns in an `Integer` or `Long`. Binary and untyped data use `byte[]`.
    /// Returns `null` for missing, unreadable or unsupported values.
    public abstract @Nullable Object queryValue(WinRegRoot root, String key, String valueName);

    /// Creates the key if needed and writes or replaces a `REG_SZ` value. Returns whether the write succeeded.
    public abstract boolean setValue(WinRegRoot root, String key, String valueName, String value);

    /// Deletes the specified value and returns whether deletion succeeded. The containing key is preserved.
    public abstract boolean deleteValue(WinRegRoot root, String key, String valueName);

    /// Accesses the registry through the Unicode Advapi32 functions.
    private static final class JNAWinReg extends WinReg {

        /// Native registry functions for opening, querying and closing keys.
        private final Advapi32 advapi32;

        /// Uses the supplied Advapi32 binding.
        JNAWinReg(Advapi32 advapi32) {
            this.advapi32 = advapi32;
        }

        /// Converts the predefined Win32 handle to a constant pointer matching JNA's pointer-width representation.
        private static Pointer toPointer(WinRegRoot root) {
            return Pointer.createConstant(Native.POINTER_SIZE == 8
                    ? (long) root.getValue()
                    : Integer.toUnsignedLong(root.getValue()));
        }

        /// Closes a registry handle unless it is the borrowed predefined root handle.
        private void closeIfOpened(WinRegRoot root, Pointer hkey) {
            if (!hkey.equals(toPointer(root)))
                advapi32.RegCloseKey(hkey);
        }

        /// Borrows the predefined handle for an empty path, otherwise opens a subkey.
        private @Nullable Pointer borrowOrOpenKey(WinRegRoot root, String key, int access) {
            if (key.isEmpty())
                return toPointer(root);
            if (key.indexOf('\0') >= 0)
                return null;
            PointerByReference result = new PointerByReference();
            int status = advapi32.RegOpenKeyExW(toPointer(root), new WString(key), 0, access, result);
            return status == WinConstants.ERROR_SUCCESS ? result.getValue() : null;
        }

        /// {@inheritDoc}
        @Override
        public boolean exists(WinRegRoot root, String key) {
            if (key.indexOf('\0') >= 0)
                return false;
            PointerByReference phkKey = new PointerByReference();
            int status = advapi32.RegOpenKeyExW(toPointer(root), new WString(key), 0, WinConstants.KEY_READ, phkKey);

            if (status == WinConstants.ERROR_SUCCESS) {
                closeIfOpened(root, phkKey.getValue());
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
        public @Nullable Object queryValue(WinRegRoot root, String key, String valueName) {
            if (valueName.indexOf('\0') >= 0)
                return null;
            @Nullable Pointer hkey = borrowOrOpenKey(root, key, WinConstants.KEY_READ);
            if (hkey == null)
                return null;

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
                closeIfOpened(root, hkey);
            }

            return null;
        }

        /// Returns the names collected before enumeration finishes or the native enumerator reports an error.
        @Override
        public List<String> querySubKeyNames(WinRegRoot root, String key) {
            @Nullable Pointer hkey = borrowOrOpenKey(root, key, WinConstants.KEY_READ);
            if (hkey == null)
                return Collections.emptyList();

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
                closeIfOpened(root, hkey);
            }

            return Collections.emptyList();
        }

        /// {@inheritDoc}
        @Override
        public boolean setValue(WinRegRoot root, String key, String valueName, String value) {
            if (key.indexOf('\0') >= 0 || valueName.indexOf('\0') >= 0 || value.indexOf('\0') >= 0)
                return false;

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
                closeIfOpened(root, hkey);
            }
        }

        /// {@inheritDoc}
        @Override
        public boolean deleteValue(WinRegRoot root, String key, String valueName) {
            if (valueName.indexOf('\0') >= 0)
                return false;

            @Nullable Pointer hkey = borrowOrOpenKey(root, key, WinConstants.KEY_SET_VALUE);
            if (hkey == null)
                return false;

            try {
                int status = advapi32.RegDeleteValueW(hkey, new WString(valueName));
                return status == WinConstants.ERROR_SUCCESS;
            } finally {
                closeIfOpened(root, hkey);
            }
        }
    }
}
