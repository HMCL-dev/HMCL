// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod;

import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import org.jackhuang.hmcl.util.i18n.LocaleUtils;
import org.jackhuang.hmcl.util.io.CompressingUtils;
import org.jackhuang.hmcl.util.tree.ZipFileTree;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/// Unit tests for [ModLocalization].
@NotNullByDefault
public final class ModLocalizationTest {

    /// Builds CandidateLocales from a BCP 47 language tag.
    private static List<Locale> candidates(String languageTag) {
        return LocaleUtils.getCandidateLocales(Locale.forLanguageTag(languageTag));
    }

    @Test
    public void testOversizedLanguageFileFallsBack() throws IOException {
        assertEquals(new ModLocalization("Fallback", ""), readFromArchive(Map.of(
                "assets/example/lang/de_at.json", """
                        {"modmenu.nameTranslation.example":"Oversized","padding":"%s"}
                        """.formatted("ä".repeat(512 * 1024)),
                "assets/example/lang/de_de.json", """
                        {"modmenu.nameTranslation.example":"Fallback"}
                        """), "example", "de-AT"));
    }

    @Test
    public void testOversizedTranslationsFallBackIndependently() throws IOException {
        assertEquals(new ModLocalization("Beispiel", "Beschreibung"), readFromArchive(Map.of(
                "assets/example/lang/de_at.json", """
                        {"fml.menu.mods.info.displayname.example":"%s",
                         "modmenu.nameTranslation.example":"Beispiel",
                         "fml.menu.mods.info.description.example":"%s"}
                        """.formatted("x".repeat(513), "x".repeat(8193)),
                "assets/example/lang/de_de.json", """
                        {"modmenu.descriptionTranslation.example":"Beschreibung"}
                        """), "example", "de-AT"));
    }

    /// Creates an in-memory ZIP archive with the supplied entry path to UTF-8 content mapping
    /// and reads [ModLocalization] for `modId` and `languageTag`.
    private static ModLocalization readFromArchive(
            Map<String, String> entries,
            String modId,
            String languageTag) throws IOException {
        try (FileSystem fs = Jimfs.newFileSystem(Configuration.unix())) {
            Path zipPath = fs.getPath("/test-mod.jar");
            try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipPath), StandardCharsets.UTF_8)) {
                for (Map.Entry<String, String> entry : entries.entrySet()) {
                    zos.putNextEntry(new ZipEntry(entry.getKey()));
                    zos.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                    zos.closeEntry();
                }
            }

            try (ZipFileTree tree = CompressingUtils.openZipTree(zipPath)) {
                return ModLocalization.read(tree, modId, candidates(languageTag));
            }
        }
    }

    /// Verifies Chinese script/region/sublanguage fallback chains (`lzh`, `zh-HK`, `zh-Hant`, `zh-Hans`)
    /// and field-level completion across fallback files.
    @Test
    public void testChineseFallbackChain() throws IOException {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("assets/example/lang/en_us.json", """
                {
                  "modmenu.nameTranslation.example": "Example EN",
                  "modmenu.descriptionTranslation.example": "Description EN"
                }
                """);
        entries.put("assets/example/lang/zh_cn.json", """
                {
                  "modmenu.nameTranslation.example": "示例简体",
                  "modmenu.descriptionTranslation.example": "简体简介"
                }
                """);
        entries.put("assets/example/lang/zh_tw.json", """
                {
                  "modmenu.nameTranslation.example": "示例繁體",
                  "modmenu.descriptionTranslation.example": "繁體簡介"
                }
                """);
        entries.put("assets/example/lang/zh_hk.json", """
                {
                  "modmenu.nameTranslation.example": "示例港繁"
                }
                """);

        // zh-Hans prefers zh_cn
        assertEquals(
                new ModLocalization("示例简体", "简体简介"),
                readFromArchive(entries, "example", "zh-Hans")
        );

        // zh-Hant prefers zh_tw over zh_hk and zh_cn
        assertEquals(
                new ModLocalization("示例繁體", "繁體簡介"),
                readFromArchive(entries, "example", "zh-Hant")
        );

        // zh-HK takes name from zh_hk and fills missing description from zh_tw
        assertEquals(
                new ModLocalization("示例港繁", "繁體簡介"),
                readFromArchive(entries, "example", "zh-HK")
        );

        // lzh falls back to zh_tw when lzh.json is absent
        assertEquals(
                new ModLocalization("示例繁體", "繁體簡介"),
                readFromArchive(entries, "example", "lzh")
        );

        // When only zh_cn is present, zh-Hant, zh-HK, and lzh all fall back to zh_cn
        Map<String, String> simplifiedOnly = Map.of(
                "assets/example/lang/zh_cn.json", """
                        {
                          "fml.menu.mods.info.displayname.example": "仅简体",
                          "fml.menu.mods.info.description.example": "仅简体简介"
                        }
                        """
        );
        assertEquals(new ModLocalization("仅简体", "仅简体简介"), readFromArchive(simplifiedOnly, "example", "zh-Hant"));
        assertEquals(new ModLocalization("仅简体", "仅简体简介"), readFromArchive(simplifiedOnly, "example", "zh-HK"));
        assertEquals(new ModLocalization("仅简体", "仅简体简介"), readFromArchive(simplifiedOnly, "example", "lzh"));
    }

    /// Verifies matching for regionless UI locales (such as `ja`, `de`, `ko`) and regional fallback (`de-AT`, `es-MX`, `nb-NO`).
    @Test
    public void testRegionlessAndRegionalLocales() throws IOException {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("assets/example/lang/ja_jp.json", """
                {
                  "modmenu.nameTranslation.example": "例MOD",
                  "modmenu.descriptionTranslation.example": "日本語の説明"
                }
                """);
        entries.put("assets/example/lang/de_at.json", """
                {
                  "modmenu.nameTranslation.example": "Beispiel AT"
                }
                """);
        entries.put("assets/example/lang/de_de.json", """
                {
                  "modmenu.nameTranslation.example": "Beispiel DE",
                  "modmenu.descriptionTranslation.example": "Beschreibung DE"
                }
                """);
        entries.put("assets/example/lang/es_es.json", """
                {
                  "modmenu.nameTranslation.example": "Ejemplo ES",
                  "modmenu.descriptionTranslation.example": "Descripción ES"
                }
                """);
        entries.put("assets/example/lang/no_no.json", """
                {
                  "modmenu.nameTranslation.example": "Eksempel NO"
                }
                """);
        entries.put("assets/example/lang/fil_ph.json", """
                {
                  "modmenu.nameTranslation.example": "Halimbawa FIL"
                }
                """);
        entries.put("assets/example/lang/zlm_arab.json", """
                {
                  "modmenu.nameTranslation.example": "چونتوه"
                }
                """);
        entries.put("assets/example/lang/es_419.json", """
                {
                  "modmenu.nameTranslation.example": "Ejemplo 419"
                }
                """);

        assertEquals(new ModLocalization("例MOD", "日本語の説明"), readFromArchive(entries, "example", "ja"));
        assertEquals(new ModLocalization("Beispiel DE", "Beschreibung DE"), readFromArchive(entries, "example", "de"));
        assertEquals(new ModLocalization("Beispiel AT", "Beschreibung DE"), readFromArchive(entries, "example", "de-AT"));
        assertEquals(new ModLocalization("Ejemplo ES", "Descripción ES"), readFromArchive(entries, "example", "es-MX"));
        assertEquals(new ModLocalization("Ejemplo 419", "Descripción ES"), readFromArchive(entries, "example", "es-419"));
        assertEquals(new ModLocalization("Eksempel NO", ""), readFromArchive(entries, "example", "nb-NO"));
        assertEquals(new ModLocalization("Halimbawa FIL", ""), readFromArchive(entries, "example", "fil"));
        assertEquals(new ModLocalization("چونتوه", ""), readFromArchive(entries, "example", "zlm-Arab"));

        // Unmatched language must not fall back via Locale.ROOT to unrelated language files
        assertEquals(ModLocalization.EMPTY, readFromArchive(entries, "example", "fr"));
    }

    /// Verifies that Upside Down (`en_ud`) and Pirate Speak (`en_pt`) are not selected for standard English locales,
    /// while `en-Qabs` resolves `en_ud` and falls back to `en_us`.
    @Test
    public void testEnglishVariantsAndSpecialLocales() throws IOException {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("assets/example/lang/en_pt.json", """
                {
                  "modmenu.nameTranslation.example": "Pirate Mod",
                  "modmenu.descriptionTranslation.example": "Arrr!"
                }
                """);
        entries.put("assets/example/lang/en_ud.json", """
                {
                  "modmenu.nameTranslation.example": "poW ǝldɯɐxƎ"
                }
                """);
        entries.put("assets/example/lang/en_us.json", """
                {
                  "item.example.sword": "Example Sword",
                  "modmenu.descriptionTranslation.example": "Standard US Description"
                }
                """);

        assertEquals(new ModLocalization("", "Standard US Description"), readFromArchive(entries, "example", "en"));
        assertEquals(new ModLocalization("", "Standard US Description"), readFromArchive(entries, "example", "en-US"));
        assertEquals(
                new ModLocalization("poW ǝldɯɐxƎ", "Standard US Description"),
                readFromArchive(entries, "example", "en-Qabs")
        );
    }

    /// Verifies own-namespace preference within the same language and translation key priority across loaders.
    @Test
    public void testNamespaceAndKeyPrecedence() throws IOException {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("assets/other/lang/zh_cn.json", """
                {
                  "fml.menu.mods.info.displayname.my_mod": "其他命名空间名称",
                  "neoforge.screen.mods.info.description.my_mod": "NeoForge简介"
                }
                """);
        entries.put("assets/my_mod/lang/zh_cn.json", """
                {
                  "modmenu.nameTranslation.my_mod": "ModMenu名称",
                  "fml.menu.mods.info.displayname.my_mod": "FML名称"
                }
                """);

        assertEquals(
                new ModLocalization("FML名称", "NeoForge简介"),
                readFromArchive(entries, "my_mod", "zh-CN")
        );
    }

    /// Verifies that non-language JSON files, empty placeholders, comments, and malformed files are handled safely.
    @Test
    public void testIgnoresNonLanguageAndMalformedFiles() throws IOException {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("assets/example/lang/deprecated.json", """
                {"removed": [], "renamed": {}}
                """);
        entries.put("assets/example/lang/readme.json", """
                {"modmenu.nameTranslation.example": "Should Ignore"}
                """);
        entries.put("assets/example/lang/id_a_test.json", """
                {"modmenu.nameTranslation.example": "Should Ignore Extension"}
                """);
        entries.put("assets/example/lang/zh_CN.json", """
                {"modmenu.nameTranslation.example": "Should Ignore Uppercase"}
                """);
        entries.put("assets/example/lang/zh-cn.json", """
                {"modmenu.nameTranslation.example": "Should Ignore Hyphen"}
                """);
        entries.put("assets/Example/lang/zh_cn.json", """
                {"modmenu.nameTranslation.example": "Should Ignore Uppercase Namespace"}
                """);
        entries.put("assets/example/lang/sub/zh_cn.json", """
                {"modmenu.nameTranslation.example": "Should Ignore Subdir"}
                """);
        // Empty placeholder file for zh_hk
        entries.put("assets/example/lang/zh_hk.json", "");
        // Malformed file for zh_tw
        entries.put("assets/example/lang/zh_tw.json", "{ broken json");
        // Lenient JSON with comment in zh_cn
        entries.put("assets/example/lang/zh_cn.json", """
                {
                  // comment in language file
                  "modmenu.nameTranslation.example": "容错名称",
                  "modmenu.descriptionTranslation.example": "容错简介"
                }
                """);

        assertEquals(
                new ModLocalization("容错名称", "容错简介"),
                readFromArchive(entries, "example", "zh-HK")
        );
    }
}
