// SPDX-FileCopyrightText: Copyright (C) 2025 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.platform.windows;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.nio.charset.Charset;
import java.nio.charset.UnsupportedCharsetException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

import static java.lang.invoke.MethodType.methodType;

/// Reads REG_SZ values and subkeys through OpenJDK's ANSI registry bindings on Windows.
@NotNullByDefault
final class PreferencesWinReg implements BasicWinReg {
    /// The reader, or null when the JDK does not expose the required bindings.
    static final @Nullable PreferencesWinReg INSTANCE;

    static {
        @Nullable PreferencesWinReg reg;
        try {
            reg = new PreferencesWinReg();
        } catch (Throwable e) {
            reg = null;
        }
        INSTANCE = reg;
    }

    /// Resolves the charset used by Win32 ANSI registry APIs on this JVM.
    private static Charset detectAnsiCharset() {
        // OpenJDK derives sun.jnu.encoding from GetACP() on Windows, mapping CP936 to GBK.
        Charset charset = Charset.forName(System.getProperty("sun.jnu.encoding", System.getProperty("native.encoding")));
        if ("GBK".equals(charset.name())) {
            try {
                // Windows CP936 maps U+20AC to 0x80 (x-mswin-936), whereas Java's GBK encodes it as 0xA2 0xE3.
                return Charset.forName("MS936");
            } catch (UnsupportedCharsetException ignored) {
                // Keep GBK when jdk.charsets is absent from a custom runtime image.
            }
        }
        return charset;
    }

    /// Encoding used by the ANSI registry functions in this JVM.
    private final Charset charset;
    /// Opens a registry key and returns its handle and status.
    private final MethodHandle openKey;
    /// Releases an open registry handle.
    private final MethodHandle closeKey;
    /// Returns the bytes of a REG_SZ value.
    private final MethodHandle queryValue;
    /// Returns the name of the child at the supplied index.
    private final MethodHandle enumKey;

    /// Resolves all required methods before publishing the reader.
    private PreferencesWinReg() throws ReflectiveOperationException {
        Class<?> prefs = Class.forName("java.util.prefs.WindowsPreferences", false, ClassLoader.getPlatformClassLoader());
        var lookup = MethodHandles.privateLookupIn(prefs, MethodHandles.lookup());
        openKey = lookup.findStatic(prefs, "WindowsRegOpenKey", methodType(long[].class, long.class, byte[].class, int.class));
        closeKey = lookup.findStatic(prefs, "WindowsRegCloseKey", methodType(int.class, long.class));
        queryValue = lookup.findStatic(prefs, "WindowsRegQueryValueEx", methodType(byte[].class, long.class, byte[].class));
        enumKey = lookup.findStatic(prefs, "WindowsRegEnumKeyEx", methodType(byte[].class, long.class, int.class, int.class));
        charset = detectAnsiCharset();
        // Load the JDK's prefs library only after verifying the bindings are accessible.
        lookup.ensureInitialized(prefs);
    }

    /// Returns the ANSI charset used to encode registry names and decode text values.
    Charset getCharset() {
        return charset;
    }

    /// Encodes a literal registry name as a terminated ANSI string. Rejects lossy or truncated names.
    private byte @Nullable [] encodeName(String name) {
        byte @Unmodifiable [] bytes = name.getBytes(charset);
        if (name.indexOf('\0') >= 0 || !name.equals(new String(bytes, charset)))
            return null;
        return Arrays.copyOf(bytes, bytes.length + 1);
    }

    /// Decodes text up to the terminating NUL, or the full buffer if the value is unterminated.
    private String decode(byte @Unmodifiable [] bytes) {
        int end = 0;
        while (end < bytes.length && bytes[end] != 0)
            end++;
        return new String(bytes, 0, end, charset);
    }

    /// An operation on a key handle valid only for the duration of the call.
    @FunctionalInterface
    @NotNullByDefault
    private interface KeyReader<T> {
        /// Reads from the open handle, returning null for an unavailable result.
        @Nullable T read(long handle) throws Throwable;
    }

    /// Returns whether the native handle matches the predefined root in either sign- or zero-extended form.
    static boolean isPredefinedRootHandle(WinRegRoot root, long handle) {
        int raw = root.getValue();
        return handle == raw || handle == Integer.toUnsignedLong(raw);
    }

    /// Borrows the predefined handle for root reads and releases handles opened for subkeys.
    private <T> @Nullable T readKey(WinRegRoot root, String key, int access, KeyReader<T> reader) {
        byte @Nullable [] path = encodeName(key);
        if (path == null)
            return null;
        try {
            long rootHandle = root.getValue();
            if (key.isEmpty() && access != WinConstants.KEY_READ)
                return reader.read(rootHandle);

            // exists checks KEY_READ even for a root. An empty path returns the shared handle.
            long @Nullable [] result = (long[]) openKey.invokeExact(rootHandle, path, access);
            if (result == null || result[1] != WinConstants.ERROR_SUCCESS)
                return null;
            try {
                return reader.read(result[0]);
            } finally {
                if (!isPredefinedRootHandle(root, result[0])) {
                    int ignored = (int) closeKey.invokeExact(result[0]);
                }
            }
        } catch (Error e) {
            throw e;
        } catch (Throwable e) {
            return null;
        }
    }

    /// {@inheritDoc}
    @Override
    public boolean exists(WinRegRoot root, String key) {
        return Boolean.TRUE.equals(readKey(root, key, WinConstants.KEY_READ, handle -> true));
    }

    /// {@inheritDoc}
    @Override
    public @Nullable String queryString(WinRegRoot root, String key, String valueName) {
        byte @Nullable [] name = encodeName(valueName);
        if (name == null)
            return null;
        return readKey(root, key, WinConstants.KEY_QUERY_VALUE, handle -> {
            byte @Nullable [] bytes = (byte[]) queryValue.invokeExact(handle, name);
            return bytes == null ? null : decode(bytes);
        });
    }

    /// {@inheritDoc}
    @Override
    public List<String> querySubKeyNames(WinRegRoot root, String key) {
        return Objects.requireNonNullElse(readKey(root, key, WinConstants.KEY_ENUMERATE_SUB_KEYS, handle -> {
            // A registry key component can contain up to 255 UTF-16 code units.
            int capacity = (int) Math.ceil(255 * charset.newEncoder().maxBytesPerChar()) + 1;
            List<String> names = new ArrayList<>();
            for (int index = 0; ; index++) {
                byte @Nullable [] bytes = (byte[]) enumKey.invokeExact(handle, index, capacity);
                if (bytes == null)
                    return names;
                names.add(decode(bytes));
            }
        }), List.of());
    }
}
