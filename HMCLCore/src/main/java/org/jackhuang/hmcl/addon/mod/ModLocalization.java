// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod;

import com.google.gson.JsonParseException;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import kala.compress.archivers.zip.ZipArchiveEntry;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.i18n.LocaleUtils;
import org.jackhuang.hmcl.util.tree.ZipFileTree;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Localized display name and description extracted from a mod archive's JSON language files.
///
/// @param name        the localized mod display name, or an empty string if absent
/// @param description the localized mod description, or an empty string if absent
/// @author Wulian233
@NotNullByDefault
public record ModLocalization(String name, String description) {
    /// Empty localization result used when no localized metadata is found.
    public static final ModLocalization EMPTY = new ModLocalization("", "");

    /// Prefix of resource namespaces inside a mod archive.
    private static final String ASSETS_PREFIX = "assets/";
    /// Directory segment containing language files under a namespace.
    private static final String LANG_SEGMENT = "/lang/";
    /// File extension of Minecraft 1.13+ JSON language files.
    private static final String JSON_SUFFIX = ".json";

    /// Ordering within a single candidate-locale match step:
    /// prefers regionless files, then the language's default region, groups identical regions together,
    /// and prefers the mod's own namespace within the same region.
    private static final Comparator<LanguageEntry> CANDIDATE_MATCH_COMPARATOR = Comparator
            .comparingInt(ModLocalization::regionPriority)
            .thenComparing(LanguageEntry::region)
            .thenComparing(entry -> !entry.ownNamespace());

    /// Ensures record components are non-null.
    public ModLocalization {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(description, "description");
    }

    /// Scans `assets/<namespace>/lang/*.json` entries in `tree` and resolves the localized name and
    /// description for `modId` following the fallback order of `candidateLocales`.
    ///
    /// Missing fields in a higher-priority language file are filled from lower-priority fallback entries.
    /// The root locale (`Locale.ROOT`) in `candidateLocales` is ignored so unrelated languages are never
    /// selected when no matching translation exists.
    ///
    /// @param tree             the open mod archive
    /// @param modId            the mod identifier used to look up translation keys and prioritize its namespace
    /// @param candidateLocales ordered candidate locales from most specific to most general
    /// @return the resolved localization, or [#EMPTY] if `modId` is blank, `candidateLocales` is empty,
    ///         or no matching translations exist
    public static ModLocalization read(ZipFileTree tree, String modId, List<Locale> candidateLocales) {
        if (StringUtils.isBlank(modId) || candidateLocales.isEmpty()) {
            return EMPTY;
        }

        List<LanguageEntry> availableEntries = scanLanguageEntries(tree, modId);
        if (availableEntries.isEmpty()) {
            return EMPTY;
        }

        List<LanguageEntry> orderedEntries = selectByCandidateLocales(availableEntries, candidateLocales);
        if (orderedEntries.isEmpty()) {
            return EMPTY;
        }

        ModLocalization result = EMPTY;
        for (LanguageEntry languageEntry : orderedEntries) {
            result = readEntry(tree, languageEntry.entry(), modId, result);
            if (!result.name().isEmpty() && !result.description().isEmpty()) {
                break;
            }
        }
        return result;
    }

    /// Scans the archive's central directory for valid `assets/<namespace>/lang/<lang>.json` file entries.
    private static List<LanguageEntry> scanLanguageEntries(ZipFileTree tree, String modId) {
        List<LanguageEntry> entries = new ArrayList<>();
        for (ZipArchiveEntry entry : tree.getReader().getEntries()) {
            if (entry.isDirectory()) {
                continue;
            }

            String path = entry.getName();
            if (!path.startsWith(ASSETS_PREFIX) || !path.endsWith(JSON_SUFFIX)) {
                continue;
            }

            int namespaceEnd = path.indexOf('/', ASSETS_PREFIX.length());
            if (namespaceEnd <= ASSETS_PREFIX.length() || !path.startsWith(LANG_SEGMENT, namespaceEnd)) {
                continue;
            }

            int langStart = namespaceEnd + LANG_SEGMENT.length();
            int langEnd = path.length() - JSON_SUFFIX.length();
            if (langEnd <= langStart || path.indexOf('/', langStart) >= 0) {
                continue;
            }

            String namespace = path.substring(ASSETS_PREFIX.length(), namespaceEnd);
            if (!isValidNamespace(namespace)) {
                continue;
            }

            String fileName = path.substring(langStart, langEnd);
            @Nullable Locale locale = parseLanguageFileName(fileName);
            if (locale == null) {
                continue;
            }

            String rawLanguage = LocaleUtils.normalizeLanguage(locale.getLanguage());
            String preferredLanguage = LocaleUtils.getPreferredLanguage(rawLanguage);
            String script = LocaleUtils.getScript(locale);
            String region = locale.getCountry();
            boolean ownNamespace = namespace.equalsIgnoreCase(modId);

            entries.add(new LanguageEntry(
                    entry,
                    ownNamespace,
                    rawLanguage,
                    preferredLanguage,
                    script,
                    region
            ));
        }
        return entries;
    }

    /// Checks whether `namespace` conforms to Minecraft 1.13+ resource namespace characters (`[a-z0-9_.-]+`).
    private static boolean isValidNamespace(String namespace) {
        for (int i = 0; i < namespace.length(); i++) {
            char ch = namespace.charAt(i);
            if (!((ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9') || ch == '_' || ch == '.' || ch == '-')) {
                return false;
            }
        }
        return !namespace.isEmpty();
    }

    /// Parses a Minecraft 1.13+ language JSON base name into a [Locale].
    ///
    /// Accepts only lowercase 1-segment (`[a-z]{2,3}`, such as `lzh` or `tok`) and 2-segment
    /// (`[a-z]{2,3}_(?:[a-z]{2}|[0-9]{3}|[a-z]{4})`, such as `zh_cn`, `fil_ph`, `es_419`, or `zlm_arab`)
    /// names, returning `null` for uppercase, hyphenated, multi-segment, or non-language filenames.
    private static @Nullable Locale parseLanguageFileName(String fileName) {
        int separator = fileName.indexOf('_');
        String langPart = separator < 0 ? fileName : fileName.substring(0, separator);
        if (langPart.length() < 2 || langPart.length() > 3 || !isLowerAlpha(langPart)) {
            return null;
        }

        Locale.Builder builder = new Locale.Builder().setLanguage(langPart);
        if (separator >= 0) {
            String subtag = fileName.substring(separator + 1);
            int subtagLength = subtag.length();
            if (subtagLength == 2 && isLowerAlpha(subtag)) {
                builder.setRegion(subtag);
            } else if (subtagLength == 3 && isAsciiDigits(subtag)) {
                builder.setRegion(subtag);
            } else if (subtagLength == 4 && isLowerAlpha(subtag)) {
                builder.setScript(subtag);
            } else {
                return null;
            }
        }
        return builder.build();
    }

    /// Returns whether every character in `value` is a lowercase ASCII letter (`a-z`).
    private static boolean isLowerAlpha(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch < 'a' || ch > 'z') {
                return false;
            }
        }
        return !value.isEmpty();
    }

    /// Returns whether every character in `value` is an ASCII digit (`0-9`).
    private static boolean isAsciiDigits(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch < '0' || ch > '9') {
                return false;
            }
        }
        return !value.isEmpty();
    }

    /// Orders matching language entries according to `candidateLocales`, deduplicating entries that match
    /// multiple fallback steps.
    private static List<LanguageEntry> selectByCandidateLocales(
            List<LanguageEntry> availableEntries,
            List<Locale> candidateLocales) {
        List<LanguageEntry> ordered = new ArrayList<>();
        HashSet<LanguageEntry> seen = new HashSet<>();
        List<LanguageEntry> stepMatches = new ArrayList<>();

        for (Locale candidate : candidateLocales) {
            if (candidate.getLanguage().isEmpty() || !candidate.getVariant().isEmpty()) {
                continue;
            }

            stepMatches.clear();
            for (LanguageEntry entry : availableEntries) {
                if (!seen.contains(entry) && matchesCandidate(candidate, entry)) {
                    stepMatches.add(entry);
                }
            }

            if (!stepMatches.isEmpty()) {
                if (stepMatches.size() > 1) {
                    stepMatches.sort(CANDIDATE_MATCH_COMPARATOR);
                }
                for (LanguageEntry match : stepMatches) {
                    seen.add(match);
                    ordered.add(match);
                }
            }
        }

        return ordered;
    }

    /// Checks whether `entry` satisfies the language, script, and region constraints of a variant-free `candidate`.
    private static boolean matchesCandidate(Locale candidate, LanguageEntry entry) {
        String candidateLanguage = LocaleUtils.normalizeLanguage(candidate.getLanguage());
        if (!candidateLanguage.equals(entry.rawLanguage()) && !candidateLanguage.equals(entry.preferredLanguage())) {
            return false;
        }

        String candidateRegion = candidate.getCountry();
        if (!candidateRegion.isEmpty()) {
            if (!candidateRegion.equalsIgnoreCase(entry.region())) {
                return false;
            }
        } else {
            // Avoid matching Minecraft Pirate Speak (en_pt) during generic English fallback.
            if ("en".equals(entry.rawLanguage()) && "PT".equals(entry.region())) {
                return false;
            }
        }

        String candidateScript = candidate.getScript();
        if (!candidateScript.isEmpty()) {
            return candidateScript.equals(entry.script());
        } else {
            // Avoid matching Upside Down text (Qabs, e.g. en_ud) unless Qabs script or UD region was requested.
            return !"Qabs".equals(entry.script())
                    || (!candidateRegion.isEmpty() && candidateRegion.equalsIgnoreCase(entry.region()));
        }
    }

    /// Computes region priority within a regionless candidate step:
    /// `0` for regionless files, `1` for the language's default region, and `2` for other regions.
    private static int regionPriority(LanguageEntry entry) {
        String region = entry.region();
        if (region.isEmpty()) {
            return 0;
        }
        return isPreferredRegion(entry.rawLanguage(), entry.script(), region) ? 1 : 2;
    }

    /// Returns whether `region` is the conventional primary region for `language` and `script`.
    private static boolean isPreferredRegion(String language, String script, String region) {
        return switch (language) {
            case "zh" -> "Hant".equals(script) ? "TW".equals(region) : "CN".equals(region);
            case "en" -> "US".equals(region);
            case "ar" -> "SA".equals(region);
            case "cs" -> "CZ".equals(region);
            case "da" -> "DK".equals(region);
            case "el" -> "GR".equals(region);
            case "he" -> "IL".equals(region);
            case "ja" -> "JP".equals(region);
            case "ko" -> "KR".equals(region);
            case "sv" -> "SE".equals(region);
            case "uk" -> "UA".equals(region);
            case "vi" -> "VN".equals(region);
            default -> region.equalsIgnoreCase(language);
        };
    }

    /// Streams a single JSON language entry to fill missing fields in `result`, retaining existing values on failure.
    private static ModLocalization readEntry(
            ZipFileTree tree,
            ZipArchiveEntry entry,
            String modId,
            ModLocalization result) {
        boolean needName = result.name().isEmpty();
        boolean needDescription = result.description().isEmpty();

        String fmlNameKey = "fml.menu.mods.info.displayname." + modId;
        String modmenuNameKey = "modmenu.nameTranslation." + modId;

        String fmlDescKey = "fml.menu.mods.info.description." + modId;
        String modmenuDescKey = "modmenu.descriptionTranslation." + modId;
        String neoforgeDescKey = "neoforge.screen.mods.info.description." + modId;

        String fmlName = "";
        String modmenuName = "";
        String fmlDesc = "";
        String modmenuDesc = "";
        String neoforgeDesc = "";

        try (var reader = tree.getBufferedReader(entry);
             var jsonReader = new JsonReader(reader)) {
            jsonReader.setStrictness(Strictness.LENIENT);
            JsonToken rootToken = jsonReader.peek();
            if (rootToken == JsonToken.END_DOCUMENT || rootToken == JsonToken.NULL) {
                return result;
            }
            if (rootToken != JsonToken.BEGIN_OBJECT) {
                LOG.warning("Unexpected JSON token " + rootToken + " in mod language file " + entry.getName());
                return result;
            }

            jsonReader.beginObject();
            while (jsonReader.hasNext()) {
                String key = jsonReader.nextName();
                if (needName && key.equals(fmlNameKey)) {
                    String value = readNonBlankString(jsonReader);
                    if (!value.isEmpty()) {
                        fmlName = value;
                    }
                } else if (needName && key.equals(modmenuNameKey)) {
                    String value = readNonBlankString(jsonReader);
                    if (!value.isEmpty()) {
                        modmenuName = value;
                    }
                } else if (needDescription && key.equals(fmlDescKey)) {
                    String value = readNonBlankString(jsonReader);
                    if (!value.isEmpty()) {
                        fmlDesc = value;
                    }
                } else if (needDescription && key.equals(modmenuDescKey)) {
                    String value = readNonBlankString(jsonReader);
                    if (!value.isEmpty()) {
                        modmenuDesc = value;
                    }
                } else if (needDescription && key.equals(neoforgeDescKey)) {
                    String value = readNonBlankString(jsonReader);
                    if (!value.isEmpty()) {
                        neoforgeDesc = value;
                    }
                } else {
                    jsonReader.skipValue();
                    continue;
                }

                // Stop reading early once the highest-priority candidates for all needed fields are found.
                if ((!needName || !fmlName.isEmpty()) && (!needDescription || !fmlDesc.isEmpty())) {
                    break;
                }
            }
        } catch (IOException | JsonParseException | IllegalStateException | OutOfMemoryError e) {
            LOG.warning("Failed to read mod language file " + entry.getName(), e);
            return result;
        }

        String name = needName ? (!fmlName.isEmpty() ? fmlName : modmenuName) : result.name();
        String description = needDescription
                ? (!fmlDesc.isEmpty() ? fmlDesc : (!modmenuDesc.isEmpty() ? modmenuDesc : neoforgeDesc))
                : result.description();
        return new ModLocalization(name, description);
    }

    /// Reads the next JSON value if it is a non-blank string, or skips it and returns an empty string otherwise.
    private static String readNonBlankString(JsonReader jsonReader) throws IOException {
        if (jsonReader.peek() != JsonToken.STRING) {
            jsonReader.skipValue();
            return "";
        }
        String text = jsonReader.nextString();
        return text.isBlank() ? "" : text;
    }

    /// Parsed metadata for a single language JSON entry inside a mod archive.
    ///
    /// @param entry             the underlying ZIP archive entry
    /// @param ownNamespace      whether the entry resides under `assets/<modId>/lang/`
    /// @param rawLanguage       normalized ISO 639 language code from the filename
    /// @param preferredLanguage preferred individual language code (e.g. `cmn` for `zh`)
    /// @param script            explicit or inferred ISO 15924 script code
    /// @param region            uppercase region code, or empty if absent
    private record LanguageEntry(
            ZipArchiveEntry entry,
            boolean ownNamespace,
            String rawLanguage,
            String preferredLanguage,
            String script,
            String region
    ) {
    }
}
