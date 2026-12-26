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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Localized display name and description extracted from a mod archive's JSON language files.
///
/// @param name        the localized mod display name, or an empty string if absent
/// @param description the localized mod description, or an empty string if absent
/// @author Wulian233
@NotNullByDefault
public record ModLocalization(String name, String description) {
    public static final ModLocalization EMPTY = new ModLocalization("", "");

    private static final int MAX_LANGUAGE_FILE_BYTES = 1024 * 1024;
    private static final int MAX_NAME_LENGTH = 512;
    private static final int MAX_DESCRIPTION_LENGTH = 8192;

    private static final Pattern LANGUAGE_ENTRY_PATH = Pattern.compile(
            "assets/(?<namespace>[a-z0-9_.-]+)/lang/(?<language>[a-z]{2,3})(?:_(?<subtag>[a-z]{2}|[0-9]{3}|[a-z]{4}))?\\.json");

    private static final Comparator<LanguageEntry> CANDIDATE_MATCH_COMPARATOR = Comparator
            .comparingInt(ModLocalization::regionPriority)
            .thenComparing(LanguageEntry::region)
            .thenComparing(entry -> !entry.ownNamespace());

    public ModLocalization {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(description, "description");
    }

    /// Reads the mod's localized name and description from the archive in candidate order.
    /// Later entries fill missing fields until both are found or the candidates are exhausted.
    /// Returns [#EMPTY] for a blank mod ID, no candidates, or no matching language entries.
    public static ModLocalization read(ZipFileTree tree, String modId, List<Locale> candidateLocales) {
        if (StringUtils.isBlank(modId) || candidateLocales.isEmpty()) {
            return EMPTY;
        }

        List<LanguageEntry> availableEntries = scanLanguageEntries(tree, modId);
        ModLocalization result = EMPTY;
        for (LanguageEntry languageEntry : selectByCandidateLocales(availableEntries, candidateLocales)) {
            result = readEntry(tree, languageEntry.entry(), modId, result);
            if (!result.name().isEmpty() && !result.description().isEmpty()) {
                return result;
            }
        }
        return result;
    }

    /// Scans the archive's central directory for valid `assets/<namespace>/lang/<lang>.json` file entries.
    private static List<LanguageEntry> scanLanguageEntries(ZipFileTree tree, String modId) {
        List<LanguageEntry> entries = new ArrayList<>();
        var matcher = LANGUAGE_ENTRY_PATH.matcher("");
        for (ZipArchiveEntry entry : tree.getReader().getEntries()) {
            if (entry.isDirectory() || !matcher.reset(entry.getName()).matches()) {
                continue;
            }

            Locale locale = languageFileLocale(matcher.group("language"), matcher.group("subtag"));
            String rawLanguage = LocaleUtils.normalizeLanguage(locale.getLanguage());
            String preferredLanguage = LocaleUtils.getPreferredLanguage(rawLanguage);
            String script = LocaleUtils.getScript(locale);
            String region = locale.getCountry();
            boolean ownNamespace = matcher.group("namespace").equalsIgnoreCase(modId);

            entries.add(new LanguageEntry(entry, ownNamespace, rawLanguage, preferredLanguage, script, region));
        }
        return entries;
    }

    /// Builds a [Locale] from the validated language code and optional region or script of a resource path.
    private static Locale languageFileLocale(String language, @Nullable String subtag) {
        Locale.Builder builder = new Locale.Builder().setLanguage(language);
        if (subtag != null) {
            if (subtag.length() == 4) {
                builder.setScript(subtag);
            } else {
                builder.setRegion(subtag);
            }
        }
        return builder.build();
    }

    /// Orders matching language entries by their first matching candidate, then by priority within that candidate.
    private static List<LanguageEntry> selectByCandidateLocales(List<LanguageEntry> availableEntries, List<Locale> candidateLocales) {
        List<LanguageEntry> ordered = new ArrayList<>();
        List<LanguageEntry> remaining = new ArrayList<>(availableEntries);
        remaining.sort(CANDIDATE_MATCH_COMPARATOR);

        for (Locale candidate : candidateLocales) {
            if (candidate.getLanguage().isEmpty() || !candidate.getVariant().isEmpty()) {
                continue;
            }

            String language = LocaleUtils.normalizeLanguage(candidate.getLanguage());
            String region = candidate.getCountry();
            String script = candidate.getScript();
            // Move matches in priority order so later candidates only see unmatched entries.
            remaining.removeIf(entry -> {
                if (!matchesCandidate(entry, language, region, script)) {
                    return false;
                }
                ordered.add(entry);
                return true;
            });

            if (remaining.isEmpty()) {
                break;
            }
        }

        return ordered;
    }

    /// Checks whether `entry` matches a normalized language and the candidate's explicit region and script.
    private static boolean matchesCandidate(LanguageEntry entry, String language, String region, String script) {
        if (!language.equals(entry.rawLanguage()) && !language.equals(entry.preferredLanguage())) {
            return false;
        }

        boolean hasRegion = !region.isEmpty();
        if (hasRegion && !region.equalsIgnoreCase(entry.region())) {
            return false;
        }
        // Pirate Speak (en_pt) requires an explicit region even when the script matches.
        if (!hasRegion && "en".equals(entry.rawLanguage()) && "PT".equals(entry.region())) {
            return false;
        }
        if (!script.isEmpty()) {
            return script.equals(entry.script());
        }
        // Upside Down text requires an explicit script or a matching region.
        return hasRegion || !"Qabs".equals(entry.script());
    }

    /// Computes region priority within a regionless candidate step:
    /// `0` for regionless files, `1` for the language's default region, and `2` for other regions.
    private static int regionPriority(LanguageEntry entry) {
        String region = entry.region();
        if (region.isEmpty()) {
            return 0;
        }

        String language = entry.rawLanguage();
        String preferredRegion = switch (language) {
            case "zh" -> "Hant".equals(entry.script()) ? "TW" : "CN";
            case "en" -> "US";
            case "ar" -> "SA";
            case "cs" -> "CZ";
            case "da" -> "DK";
            case "el" -> "GR";
            case "he" -> "IL";
            case "ja" -> "JP";
            case "ko" -> "KR";
            case "sv" -> "SE";
            case "uk" -> "UA";
            case "vi" -> "VN";
            default -> language;
        };
        return region.equalsIgnoreCase(preferredRegion) ? 1 : 2;
    }

    /// Reads a size-limited JSON entry to fill missing fields in `result`, retaining existing values on failure.
    private static ModLocalization readEntry(ZipFileTree tree, ZipArchiveEntry entry, String modId, ModLocalization result) {
        if (entry.getSize() > MAX_LANGUAGE_FILE_BYTES) {
            return result;
        }

        try (var input = tree.getInputStream(entry)) {
            byte [] bytes = input.readNBytes(MAX_LANGUAGE_FILE_BYTES + 1);
            if (bytes.length > MAX_LANGUAGE_FILE_BYTES) {
                return result;
            }
            return parseEntry(bytes, entry.getName(), modId, result);
        } catch (IOException | JsonParseException | IllegalStateException e) {
            LOG.warning("Failed to read mod language file " + entry.getName(), e);
            return result;
        }
    }

    private static ModLocalization parseEntry(byte [] bytes, String entryName, String modId,
                                              ModLocalization result) throws IOException {
        String name = result.name();
        String description = result.description();
        List<String> nameKeys = name.isEmpty()
                ? List.of("fml.menu.mods.info.displayname." + modId, "modmenu.nameTranslation." + modId)
                : List.of();
        List<String> descriptionKeys = description.isEmpty()
                ? List.of("fml.menu.mods.info.description." + modId, "modmenu.descriptionTranslation." + modId,
                "neoforge.screen.mods.info.description." + modId)
                : List.of();
        int namePriority = nameKeys.size();
        int descriptionPriority = descriptionKeys.size();

        try (var jsonReader = new JsonReader(new InputStreamReader(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8))) {
            jsonReader.setStrictness(Strictness.LENIENT);
            JsonToken rootToken = jsonReader.peek();
            if (rootToken == JsonToken.END_DOCUMENT || rootToken == JsonToken.NULL) {
                return result;
            }
            if (rootToken != JsonToken.BEGIN_OBJECT) {
                LOG.warning("Unexpected JSON token " + rootToken + " in mod language file " + entryName);
                return result;
            }

            jsonReader.beginObject();
            while (jsonReader.hasNext()) {
                String key = jsonReader.nextName();
                if (namePriority == 0 && descriptionPriority == 0) {
                    jsonReader.skipValue();
                    continue;
                }
                int nameIndex = nameKeys.indexOf(key);
                int descriptionIndex = descriptionKeys.indexOf(key);
                // An equally ranked value can replace an earlier occurrence of the same key.
                boolean updatesName = nameIndex >= 0 && nameIndex <= namePriority;
                boolean updatesDescription = descriptionIndex >= 0 && descriptionIndex <= descriptionPriority;
                if ((!updatesName && !updatesDescription) || jsonReader.peek() != JsonToken.STRING) {
                    jsonReader.skipValue();
                    continue;
                }

                String value = jsonReader.nextString();
                if (value.length() > (updatesName ? MAX_NAME_LENGTH : MAX_DESCRIPTION_LENGTH) || value.isBlank()) {
                    continue;
                }
                if (updatesName) {
                    name = value;
                    namePriority = nameIndex;
                } else {
                    description = value;
                    descriptionPriority = descriptionIndex;
                }
            }
            jsonReader.endObject();
            if (jsonReader.peek() != JsonToken.END_DOCUMENT) {
                return result;
            }
        }

        return new ModLocalization(name, description);
    }

    private record LanguageEntry(ZipArchiveEntry entry, boolean ownNamespace, String rawLanguage,
                                 String preferredLanguage, String script, String region) {
    }
}
