// SPDX-FileCopyrightText: Copyright (C) 2025 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.platform.windows;

import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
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

    /// Supplies all read-only registry backends available in this test JVM.
    private static Stream<BasicWinReg> basicBackends() {
        @Unmodifiable List<BasicWinReg> backends = Stream.<@Nullable BasicWinReg>of(WinReg.INSTANCE, PreferencesWinReg.INSTANCE)
                .filter(Objects::nonNull)
                .toList();
        assertFalse(backends.isEmpty(), "Expected at least one Windows registry backend");
        return backends.stream();
    }

    /// Unique HKCU subkey shared by the tests in this class.
    private static final String KEY = "Software\\JavaSoft\\Prefs\\hmcl\\test\\" + UUID.randomUUID();

    /// Non-ASCII characters used for value names and paths in the Unicode fixture.
    private static final @Unmodifiable List<String> ENCODING_SAMPLES = List.of("\u20ac", "\u00e9", "\u65e5", "\u0416", "\u0628");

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

    /// Encodes terminated UTF-16 registry data for a hex record in a .reg file.
    private static String hexText(String text) {
        return HexFormat.ofDelimiter(",").formatHex((text + "\0").getBytes(StandardCharsets.UTF_16LE));
    }

    /// Runs the system registry tool to manage the test fixture independently of either backend.
    private static void runReg(String @Unmodifiable ... arguments) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getenv("SystemRoot"), "System32", "reg.exe").toString());
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
        assertEquals(0, process.waitFor(), () -> "Failed: " + command);
    }

    /// Imports Unicode values, including types unavailable to the preferences reader.
    @BeforeAll
    public static void setup(@TempDir Path directory) throws IOException, InterruptedException {
        String root = "HKEY_CURRENT_USER\\" + KEY;
        StringBuilder fixture = new StringBuilder("""
                Windows Registry Editor Version 5.00

                [%s]
                @="default"
                "empty"=""
                "SZ"="Hello World!"
                "DWORD"=dword:cafebabe
                "QWORD"=hex(b):be,ba,fe,ca,00,00,00,00
                "BINARY"=hex:%s
                "REG_MULTI_SZ"=hex(7):%s
                "REG_MULTI_SZ_EMPTY"=hex(7):00,00
                "PagingFiles"=hex(7):%s
                "*"=hex(1):%s
                "a?"="question mark"
                "ab"="another value"
                "literal*?"=hex(1):%s
                """.formatted(root, HexFormat.ofDelimiter(",").formatHex(TEST_DATA),
                hexText(String.join("\0", TEST_STRING_ARRAY) + "\0"),
                hexText("C:\\0cache\\pagefile.sys\0D:\\pagefile.sys\0"),
                hexText("first\r\n\r\nsecond\r\n"), hexText("line 1\r\nline 2")));
        for (String ch : ENCODING_SAMPLES)
            fixture.append("\"Java").append(ch).append("\"=hex(1):").append(hexText("C:\\Java" + ch + "\\java.exe")).append('\n');
        for (String subkey : SUBKEYS)
            fixture.append("\n[").append(root).append('\\').append(subkey).append("]\n");

        Path file = directory.resolve("fixture.reg");
        Files.writeString(file, "\ufeff" + fixture.toString().replace("\n", "\r\n"), StandardCharsets.UTF_16LE);
        runReg("import", file.toString());
    }

    /// Returns whether the generated HKCU fixture key currently exists.
    private static boolean fixtureKeyExists() throws IOException, InterruptedException {
        Process process = new ProcessBuilder(
                Path.of(System.getenv("SystemRoot"), "System32", "reg.exe").toString(),
                "query", "HKCU\\" + KEY)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        return process.waitFor() == 0;
    }

    /// Removes only the generated HKCU subtree if it exists.
    @AfterAll
    public static void cleanUp() throws IOException, InterruptedException {
        if (fixtureKeyExists())
            runReg("delete", "HKCU\\" + KEY, "/f");
    }

    /// Verifies typed registry reads and rejection of embedded NUL characters in keys, value names and string values.
    @Test
    @EnabledIf("hasFullRegistry")
    public void testQueryValue() {
        WinRegRoot hkey = WinRegRoot.HKEY_CURRENT_USER;
        WinReg reg = WinReg.INSTANCE;

        assertArrayEquals(TEST_DATA, (byte[]) reg.queryValue(hkey, KEY, "BINARY"));
        assertEquals("Hello World!", reg.queryValue(hkey, KEY, "SZ"));
        assertEquals(0xCAFEBABE, reg.queryValue(hkey, KEY, "DWORD"));
        assertEquals(0xCAFEBABEL, reg.queryValue(hkey, KEY, "QWORD"));
        assertArrayEquals(TEST_STRING_ARRAY, (Object[]) reg.queryValue(hkey, KEY, "REG_MULTI_SZ"));
        assertArrayEquals(new String[0], (Object[]) reg.queryValue(hkey, KEY, "REG_MULTI_SZ_EMPTY"));

        assertNull(reg.queryValue(hkey, KEY, "UNKNOWN"));
        assertNull(reg.queryValue(hkey, KEY, "SZ\0suffix"));
        assertFalse(reg.setValue(hkey, KEY + "\0suffix", "SZ", "overwritten"));
        assertFalse(reg.setValue(hkey, KEY, "SZ\0suffix", "overwritten"));
        assertFalse(reg.setValue(hkey, KEY, "SZ", "over\0written"));
        assertFalse(reg.deleteValue(hkey, KEY, "SZ\0suffix"));
        assertEquals("Hello World!", reg.queryValue(hkey, KEY, "SZ"));
        assertNull(reg.queryValue(hkey, KEY + "\\NOT_EXIST", "UNKNOWN"));
    }

    /// Verifies subkey enumeration with and without trailing backslashes across all backends.
    @ParameterizedTest
    @MethodSource("basicBackends")
    public void testQuerySubKeys(BasicWinReg reg) {
        WinRegRoot hkey = WinRegRoot.HKEY_CURRENT_USER;

        assertEquals(Stream.of(SUBKEYS).map(it -> KEY + "\\" + it).collect(Collectors.toList()),
                reg.querySubKeys(hkey, KEY).stream().sorted().collect(Collectors.toList()));
        assertEquals(Stream.of(SUBKEYS).sorted().toList(), reg.querySubKeyNames(hkey, KEY + "\\").stream().sorted().toList());
        assertEquals(reg.querySubKeys(hkey, KEY).stream().sorted().toList(),
                reg.querySubKeys(hkey, KEY + "\\").stream().sorted().toList());
        for (String subkey : SUBKEYS) {
            assertEquals(Collections.emptyList(), reg.querySubKeys(hkey, KEY + "\\" + subkey));
        }
        assertEquals(Collections.emptyList(), reg.querySubKeys(hkey, KEY + "\\NOT_EXIST"));
    }

    /// Reads the current-user root and then opens a subkey through the same predefined handle.
    @ParameterizedTest
    @MethodSource("basicBackends")
    public void testReadRoot(BasicWinReg reg) {
        WinRegRoot root = WinRegRoot.HKEY_CURRENT_USER;
        assertTrue(reg.exists(root, ""));
        assertTrue(reg.querySubKeyNames(root, "").stream().anyMatch("Software"::equalsIgnoreCase));
        assertNull(reg.queryString(root, "", UUID.randomUUID().toString()));
        assertEquals("Hello World!", reg.queryString(root, KEY, "SZ"));
    }

    /// Preserves multiline data and excludes other matches when the value name contains wildcards.
    @ParameterizedTest
    @MethodSource("basicBackends")
    public void testQueryLiteralWildcard(BasicWinReg reg) {
        String data = "first\r\n\r\nsecond\r\n";
        WinRegRoot root = WinRegRoot.HKEY_CURRENT_USER;
        assertEquals(data, reg.queryString(root, KEY, "*"));
        assertEquals("question mark", reg.queryString(root, KEY, "A?"));
        assertNull(reg.queryString(root, KEY, "a*"));
    }

    /// Distinguishes literal backslash-zero in a page file path from an element boundary.
    @Test
    @EnabledIf("hasFullRegistry")
    public void testQueryMultiStringWithLiteralSeparator() {
        String @Unmodifiable [] paths = {"C:\\0cache\\pagefile.sys", "D:\\pagefile.sys"};
        assertArrayEquals(paths, (String[]) WinReg.INSTANCE.queryValue(WinRegRoot.HKEY_CURRENT_USER, KEY, "PagingFiles"));
    }

    /// Exercises the JDK reader directly, including literal names, default values and unsupported types.
    @Test
    public void testPreferencesReader() {
        BasicWinReg reg = assertInstanceOf(PreferencesWinReg.class, PreferencesWinReg.INSTANCE);
        WinRegRoot root = WinRegRoot.HKEY_CURRENT_USER;
        assertTrue(reg.exists(root, KEY));
        assertFalse(reg.exists(root, KEY + "\\missing"));
        assertEquals("default", reg.queryString(root, KEY, ""));
        assertEquals("", reg.queryString(root, KEY, "empty"));
        assertEquals("line 1\r\nline 2", reg.queryString(root, KEY, "LITERAL*?"));
        assertNull(reg.queryString(root, KEY, "literal*"));
        assertNull(reg.queryString(root, KEY, "empty\0suffix"));
        assertNull(reg.queryString(root, KEY, "BINARY"));
        assertNull(reg.queryString(root, KEY, "DWORD"));
        assertNull(reg.queryString(root, KEY, "REG_MULTI_SZ"));
        assertEquals(Stream.of(SUBKEYS).sorted().toList(), reg.querySubKeyNames(root, KEY + "\\").stream().sorted().toList());
        assertTrue(reg.querySubKeyNames(root, KEY + "\\missing").isEmpty());
    }

    /// Reads literal non-ASCII registry names and paths representable in the Windows ANSI code page.
    @Test
    public void testPreferencesEncoding() {
        PreferencesWinReg reg = assertInstanceOf(PreferencesWinReg.class, PreferencesWinReg.INSTANCE);
        Charset charset = reg.getCharset();
        var character = ENCODING_SAMPLES.stream()
                // Without jdk.charsets (MS936), Java's GBK maps U+20AC to 0xA2 0xE3 instead of Windows CP936's 0x80.
                .filter(ch -> !("GBK".equals(charset.name()) && "\u20ac".equals(ch)))
                .filter(ch -> ch.equals(new String(ch.getBytes(charset), charset)))
                .findFirst();
        assumeTrue(character.isPresent());
        String name = "Java" + character.orElseThrow();
        String path = "C:\\" + name + "\\java.exe";
        assertEquals(path, reg.queryString(WinRegRoot.HKEY_CURRENT_USER, KEY, name));
    }

    /// Recognizes predefined root handles in both sign- and zero-extended 64-bit representations.
    @Test
    public void testPreferencesPredefinedRootHandle() {
        WinRegRoot root = WinRegRoot.HKEY_CURRENT_USER;
        assertTrue(PreferencesWinReg.isPredefinedRootHandle(root, (long) root.getValue()));
        assertTrue(PreferencesWinReg.isPredefinedRootHandle(root, Integer.toUnsignedLong(root.getValue())));
        assertFalse(PreferencesWinReg.isPredefinedRootHandle(root, (long) WinRegRoot.HKEY_LOCAL_MACHINE.getValue()));
        assertFalse(PreferencesWinReg.isPredefinedRootHandle(root, 0x1234L));
    }
}
