// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.parse;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/// Tolerating accessors shared by the JSON metadata readers.
///
/// Mod metadata in the wild is loosely typed: a field that should hold a string often holds an
/// array or an object, so every accessor degrades instead of throwing.
@NotNullByDefault
final class JsonValues {

    private JsonValues() {
    }

    /// Parses the UTF-8 content of a metadata entry.
    ///
    /// The bytes are decoded by the parser as it reads, so no copy of the whole document is made.
    static JsonElement parse(byte[] content) {
        return JsonParser.parseReader(new InputStreamReader(
                new ByteArrayInputStream(content), StandardCharsets.UTF_8));
    }

    /// Returns the element as an object, or `null` when it is not one.
    static @Nullable JsonObject asObject(@Nullable JsonElement element) {
        return element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
    }

    /// Returns the element as an array, or `null` when it is not one.
    static @Nullable JsonArray asArray(@Nullable JsonElement element) {
        return element != null && element.isJsonArray() ? element.getAsJsonArray() : null;
    }

    /// Returns the trimmed string value of the member, or `null` when it is missing or not a primitive.
    static @Nullable String string(@Nullable JsonObject object, String member) {
        return object != null ? asString(object.get(member)) : null;
    }

    /// Returns the trimmed string value of the nested member, or `null`.
    static @Nullable String nestedString(@Nullable JsonObject object, String parent, String member) {
        return string(asObject(object != null ? object.get(parent) : null), member);
    }

    /// Returns the element as a trimmed string, or `null` when it is missing, empty or not a primitive.
    static @Nullable String asString(@Nullable JsonElement element) {
        if (element == null || !element.isJsonPrimitive())
            return null;

        JsonPrimitive primitive = element.getAsJsonPrimitive();
        if (!primitive.isString() && !primitive.isNumber())
            return null;

        String value = primitive.getAsString().trim();
        return value.isEmpty() ? null : value;
    }

    /// Returns the element as a dependency range: a string, or an array of alternatives joined with `||`.
    static @Nullable String asRange(@Nullable JsonElement element) {
        if (element == null)
            return null;

        if (element.isJsonArray()) {
            List<String> alternatives = new ArrayList<>();
            for (JsonElement child : element.getAsJsonArray()) {
                String value = asString(child);
                if (value != null)
                    alternatives.add(value);
            }
            return alternatives.isEmpty() ? null : String.join(" || ", alternatives);
        }

        JsonObject object = asObject(element);
        if (object != null)
            return nestedRange(object);

        return asString(element);
    }

    /// Returns a member of an object that may also carry a `version` member, as range text.
    private static @Nullable String nestedRange(JsonObject object) {
        String version = string(object, "version");
        return version != null ? version : string(object, "versions");
    }

    /// Returns the element as a list of names.
    ///
    /// A primitive yields one entry; an array yields an entry per string primitive or per object
    /// carrying a `name` member.
    static @Unmodifiable List<String> asStringList(@Nullable JsonElement element) {
        if (element == null)
            return List.of();

        if (element.isJsonArray()) {
            List<String> result = new ArrayList<>();
            for (JsonElement child : element.getAsJsonArray()) {
                String value = child != null && child.isJsonObject() ? string(child.getAsJsonObject(), "name") : asString(child);
                if (value != null)
                    result.add(value);
            }
            return List.copyOf(result);
        }

        String value = asString(element);
        return value != null ? List.of(value) : List.of();
    }
}
