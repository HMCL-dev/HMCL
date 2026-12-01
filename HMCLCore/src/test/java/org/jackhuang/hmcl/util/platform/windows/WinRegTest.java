// SPDX-FileCopyrightText: Copyright (C) 2025 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.platform.windows;

import com.sun.jna.platform.win32.Advapi32Util;
import org.jetbrains.annotations.Unmodifiable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.nio.charset.Charset;
import java.util.Collections;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * @author Glavo
 */
@EnabledIf("isEnabled")
public final class WinRegTest {
    /// Whether the local registry can be used to create test fixtures.
    public static boolean isEnabled() {
        return System.getProperty("os.name").startsWith("Windows");
    }

    /// Whether native typed registry operations can be tested.
    public static boolean hasFullRegistry() {
        return WinReg.INSTANCE != null;
    }

    private static final com.sun.jna.platform.win32.WinReg.HKEY ROOT_KEY = com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER;
    private static final String KEY_BASE = "Software\\JavaSoft\\Prefs\\hmcl\\test";
    private static String key;

    private static final String[] SUBKEYS = {
            "Sub0", "Sub1", "Sub2", "Sub3"
    };

    private static final byte[] TEST_DATA = new byte[128];
    private static final String[] TEST_STRING_ARRAY = {
            "str0", "str1", "str2"
    };

    static {
        for (int i = 0; i < TEST_DATA.length; i++) {
            TEST_DATA[i] = (byte) i;
        }
    }

    @BeforeAll
    public static void setup() {
        key = KEY_BASE + "\\" + UUID.randomUUID();
        if (!Advapi32Util.registryCreateKey(ROOT_KEY, key))
            throw new AssertionError("Failed to create key");

        Advapi32Util.registrySetBinaryValue(ROOT_KEY, key, "BINARY", TEST_DATA);
        Advapi32Util.registrySetStringValue(ROOT_KEY, key, "SZ", "Hello World!");
        Advapi32Util.registrySetIntValue(ROOT_KEY, key, "DWORD", 0xCAFEBABE);
        Advapi32Util.registrySetLongValue(ROOT_KEY, key, "QWORD", 0xCAFEBABEL);
        Advapi32Util.registrySetStringArray(ROOT_KEY, key, "REG_MULTI_SZ", TEST_STRING_ARRAY);
        Advapi32Util.registrySetStringArray(ROOT_KEY, key, "REG_MULTI_SZ_EMPTY", new String[0]);

        for (String subkey : SUBKEYS) {
            if (!Advapi32Util.registryCreateKey(ROOT_KEY, key, subkey))
                throw new AssertionError("Failed to create key");
        }
    }

    @AfterAll
    public static void cleanUp() {
        if (key != null) {
            if (!Advapi32Util.registryKeyExists(ROOT_KEY, key))
                return;

            for (String subKey : Advapi32Util.registryGetKeys(ROOT_KEY, key))
                Advapi32Util.registryDeleteKey(ROOT_KEY, key, subKey);

            Advapi32Util.registryDeleteKey(ROOT_KEY, key);
        }
    }

    @Test
    @EnabledIf("hasFullRegistry")
    public void testQueryValue() {
        WinRegRoot hkey = WinRegRoot.HKEY_CURRENT_USER;
        WinReg reg = WinReg.INSTANCE;

        assertArrayEquals(TEST_DATA, (byte[]) reg.queryValue(hkey, key, "BINARY"));
        assertEquals("Hello World!", reg.queryValue(hkey, key, "SZ"));
        assertEquals(0xCAFEBABE, reg.queryValue(hkey, key, "DWORD"));
        assertEquals(0xCAFEBABEL, reg.queryValue(hkey, key, "QWORD"));
        assertArrayEquals(TEST_STRING_ARRAY, (Object[]) reg.queryValue(hkey, key, "REG_MULTI_SZ"));
        assertArrayEquals(new String[0], (Object[]) reg.queryValue(hkey, key, "REG_MULTI_SZ_EMPTY"));

        assertNull(reg.queryValue(hkey, key, "UNKNOWN"));
        assertNull(reg.queryValue(hkey, KEY_BASE + "\\" + "NOT_EXIST", "UNKNOWN"));
    }

    @Test
    public void testQuerySubKeys() {
        WinRegRoot hkey = WinRegRoot.HKEY_CURRENT_USER;
        BasicWinReg reg = assertInstanceOf(BasicWinReg.class, BasicWinReg.getInstance());

        assertEquals(Stream.of(SUBKEYS).map(it -> key + "\\" + it).collect(Collectors.toList()),
                reg.querySubKeys(hkey, key).stream().sorted().collect(Collectors.toList()));
        assertEquals(Stream.of(SUBKEYS).sorted().toList(), reg.querySubKeyNames(hkey, key + "\\").stream().sorted().toList());
        assertEquals(reg.querySubKeys(hkey, key).stream().sorted().toList(),
                reg.querySubKeys(hkey, key + "\\").stream().sorted().toList());
        for (String subkey : SUBKEYS) {
            assertEquals(Collections.emptyList(), reg.querySubKeys(hkey, key + "\\" + subkey));
        }
        assertEquals(Collections.emptyList(), reg.querySubKeys(hkey, key + "\\NOT_EXIST"));
    }

    /// Reads the current-user root and then opens a subkey through the same predefined handle.
    @Test
    public void testReadRoot() {
        BasicWinReg reg = assertInstanceOf(BasicWinReg.class, BasicWinReg.getInstance());
        WinRegRoot root = WinRegRoot.HKEY_CURRENT_USER;
        assertTrue(reg.exists(root, ""));
        assertTrue(reg.querySubKeyNames(root, "").stream().anyMatch("Software"::equalsIgnoreCase));
        assertNull(reg.queryString(root, "", UUID.randomUUID().toString()));
        assertEquals("Hello World!", reg.queryString(root, key, "SZ"));
    }

    /// Preserves multiline data and excludes other matches when the value name contains wildcards.
    @Test
    public void testQueryLiteralWildcard() {
        BasicWinReg reg = assertInstanceOf(BasicWinReg.class, BasicWinReg.getInstance());
        String data = "first\r\n\r\nsecond\r\n";
        WinRegRoot root = WinRegRoot.HKEY_CURRENT_USER;
        Advapi32Util.registrySetStringValue(ROOT_KEY, key, "*", data);
        Advapi32Util.registrySetStringValue(ROOT_KEY, key, "a?", "question mark");
        Advapi32Util.registrySetStringValue(ROOT_KEY, key, "ab", "another value");
        assertEquals(data, reg.queryString(root, key, "*"));
        assertEquals("question mark", reg.queryString(root, key, "A?"));
        assertNull(reg.queryString(root, key, "a*"));
    }

    /// Distinguishes literal backslash-zero in a page file path from an element boundary.
    @Test
    @EnabledIf("hasFullRegistry")
    public void testQueryMultiStringWithLiteralSeparator() {
        String @Unmodifiable [] paths = {"C:\\0cache\\pagefile.sys", "D:\\pagefile.sys"};
        Advapi32Util.registrySetStringArray(ROOT_KEY, key, "PagingFiles", paths);
        assertArrayEquals(paths, (String[]) WinReg.INSTANCE.queryValue(WinRegRoot.HKEY_CURRENT_USER, key, "PagingFiles"));
    }

    /// Exercises the JDK reader directly, including literal names, default values and unsupported types.
    @Test
    public void testPreferencesReader() {
        BasicWinReg reg = assertInstanceOf(PreferencesWinReg.class, PreferencesWinReg.INSTANCE);
        WinRegRoot root = WinRegRoot.HKEY_CURRENT_USER;
        Advapi32Util.registrySetStringValue(ROOT_KEY, key, "", "default");
        Advapi32Util.registrySetStringValue(ROOT_KEY, key, "empty", "");
        Advapi32Util.registrySetStringValue(ROOT_KEY, key, "literal*?", "line 1\r\nline 2");
        assertTrue(reg.exists(root, key));
        assertFalse(reg.exists(root, key + "\\missing"));
        assertEquals("default", reg.queryString(root, key, ""));
        assertEquals("", reg.queryString(root, key, "empty"));
        assertEquals("line 1\r\nline 2", reg.queryString(root, key, "LITERAL*?"));
        assertNull(reg.queryString(root, key, "literal*"));
        assertNull(reg.queryString(root, key, "empty\0suffix"));
        assertNull(reg.queryString(root, key, "BINARY"));
        assertNull(reg.queryString(root, key, "DWORD"));
        assertNull(reg.queryString(root, key, "REG_MULTI_SZ"));
        assertEquals(Stream.of(SUBKEYS).sorted().toList(), reg.querySubKeyNames(root, key + "\\").stream().sorted().toList());
        assertTrue(reg.querySubKeyNames(root, key + "\\missing").isEmpty());
    }

    /// Reads literal non-ASCII registry names and paths representable in the Windows ANSI code page.
    @Test
    public void testPreferencesEncoding() {
        BasicWinReg reg = assertInstanceOf(PreferencesWinReg.class, PreferencesWinReg.INSTANCE);
        Charset charset = Charset.forName(System.getProperty("sun.jnu.encoding", System.getProperty("native.encoding")));
        var character = Stream.of("\u00e9", "\u65e5", "\u0416", "\u0628")
                .filter(ch -> ch.equals(new String(ch.getBytes(charset), charset))).findFirst();
        assumeTrue(character.isPresent());
        String name = "Java" + character.orElseThrow();
        String path = "C:\\" + name + "\\java.exe";
        Advapi32Util.registrySetStringValue(ROOT_KEY, key, name, path);
        assertEquals(path, reg.queryString(WinRegRoot.HKEY_CURRENT_USER, key, name));
    }
}
