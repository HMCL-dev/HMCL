// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod;

import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import kala.compress.archivers.zip.ZipArchiveEntry;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.tree.ZipFileTree;

import java.io.IOException;
import java.util.Locale;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/**
 * @author Wulian233
 */
public record ModLocalization(String name, String description) {
    public static final ModLocalization EMPTY = new ModLocalization("", "");

    public static ModLocalization read(ZipFileTree tree, String modId, String language) {
        if (StringUtils.isBlank(modId))
            return EMPTY;

        String languagePath = "/lang/" + language.toLowerCase(Locale.ROOT) + ".json";
        var reader = tree.getReader();
        // ZipFileTree.getEntry falls back to building the directory tree on a miss.
        var ownEntry = modId.indexOf('/') < 0 ? reader.getEntry("assets/" + modId + languagePath) : null;
        ModLocalization result = ownEntry == null ? EMPTY : readEntry(tree, ownEntry, modId, EMPTY);
        for (var entry : reader.getEntries()) {
            if (!result.name().isEmpty() && !result.description().isEmpty())
                break;
            if (entry == ownEntry || entry.isDirectory())
                continue;

            String path = entry.getName();
            if (path.startsWith("assets/") && path.endsWith(languagePath)) {
                int namespaceEnd = path.indexOf('/', "assets/".length());
                if (namespaceEnd > "assets/".length() && namespaceEnd == path.length() - languagePath.length())
                    result = readEntry(tree, entry, modId, result);
            }
        }
        return result;
    }

    /// Fills missing fields from a single language entry and retains earlier translations on failure.
    private static ModLocalization readEntry(ZipFileTree tree, ZipArchiveEntry entry, String modId, ModLocalization result) {
        JsonObject translations;
        try {
            translations = JsonUtils.fromNonNullJsonFully(tree.getInputStream(entry), JsonObject.class);
        } catch (IOException | JsonParseException e) {
            LOG.warning("Failed to read mod language file " + entry.getName(), e);
            return result;
        }

        String name = result.name();
        if (name.isEmpty())
            name = translation(translations, modId, "fml.menu.mods.info.displayname.", "modmenu.nameTranslation.");
        String description = result.description();
        if (description.isEmpty())
            description = translation(translations, modId,
                    "fml.menu.mods.info.description.",
                    "modmenu.descriptionTranslation.",
                    "neoforge.screen.mods.info.description.");
        return new ModLocalization(name, description);
    }

    /// Returns the first available translation from two prefixes in order.
    private static String translation(JsonObject json, String modId, String firstPrefix, String secondPrefix) {
        String value = string(json, firstPrefix + modId);
        return value.isEmpty() ? string(json, secondPrefix + modId) : value;
    }

    /// Checks the third prefix if the first two have no translation.
    private static String translation(JsonObject json, String modId, String firstPrefix, String secondPrefix, String thirdPrefix) {
        String value = translation(json, modId, firstPrefix, secondPrefix);
        return value.isEmpty() ? string(json, thirdPrefix + modId) : value;
    }

    /// Returns a nonblank JSON string, or an empty string for an absent or unusable value.
    private static String string(JsonObject json, String key) {
        var value = json.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
            return "";
        String text = value.getAsString();
        return text.isBlank() ? "" : text;
    }
}
