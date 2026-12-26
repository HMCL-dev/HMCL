// SPDX-FileCopyrightText: Copyright (C) 2024 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.gson;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.reflect.TypeToken;
import org.jackhuang.hmcl.addon.RemoteAddon;
import org.jackhuang.hmcl.modpack.ModpackFile;
import org.jackhuang.hmcl.modpack.curse.CurseManifestFile;
import org.jackhuang.hmcl.modpack.modrinth.ModrinthManifest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.jackhuang.hmcl.util.gson.JsonUtils.listTypeOf;
import static org.jackhuang.hmcl.util.gson.JsonUtils.mapTypeOf;
import static org.junit.jupiter.api.Assertions.*;

/**
 * @author Glavo
 */
public class JsonUtilsTest {

    /// Checks that both shared serializers omit addon metadata and ignore it in older manifests.
    @Test
    public void testIgnoredManifestFields() {
        var curseFile = new CurseManifestFile(1, 2, "example.jar", null, true).withAddon(RemoteAddon.BROKEN);
        var modrinthFile = new ModrinthManifest.File("mods/example.jar", Map.of("sha512", "a".repeat(128)),
                null, List.of("https://example.org/example.jar"), 42).withAddon(RemoteAddon.BROKEN);

        for (var gson : List.of(JsonUtils.GSON, JsonUtils.UGLY_GSON)) {
            for (ModpackFile file : List.of(curseFile, modrinthFile)) {
                var json = gson.toJsonTree(file).getAsJsonObject();
                assertFalse(json.has("remoteAddon"));
                assertFalse(json.has("addonQueried"));

                json.add("remoteAddon", new JsonObject());
                json.addProperty("addonQueried", true);
                var restored = JsonUtils.fromNonNullJson(gson, json.toString(), file.getClass());
                assertEquals(file, restored);
                assertNull(restored.remoteAddon());
                assertFalse(restored.addonQueried());
            }
        }
    }

    @Test
    public void testGetTypeToken() {
        assertEquals(new TypeToken<List<Object>>(){}, listTypeOf(Object.class));
        assertEquals(new TypeToken<List<String>>(){}, listTypeOf(String.class));
        assertEquals(new TypeToken<List<Map<String, Integer>>>(){}, listTypeOf(mapTypeOf(String.class, Integer.class)));
        assertEquals(new TypeToken<List<Map<String, List<Integer>>>>(){}, listTypeOf(mapTypeOf(String.class, listTypeOf(Integer.class))));
    }

    /// Verifies strict optional string reading preserves whitespace and rejects non-string values.
    @Test
    public void testReadOptionalString() {
        JsonObject object = new JsonObject();
        object.addProperty("raw", "  padded  ");
        object.add("nullValue", JsonNull.INSTANCE);
        object.addProperty("number", 42);
        object.addProperty("bool", true);
        object.add("array", new JsonArray());
        object.add("nested", new JsonObject());

        assertEquals("  padded  ", JsonUtils.readOptionalString(object, "raw"));
        assertNull(JsonUtils.readOptionalString(object, "missing"));
        assertNull(JsonUtils.readOptionalString(object, "nullValue"));

        for (String key : List.of("number", "bool", "array", "nested")) {
            assertThrows(JsonParseException.class, () -> JsonUtils.readOptionalString(object, key), key);
        }
    }

    /// Verifies strict optional boolean reading applies defaults only for absent or null values.
    @Test
    public void testReadOptionalBoolean() {
        JsonObject object = new JsonObject();
        object.addProperty("trueValue", true);
        object.addProperty("falseValue", false);
        object.add("nullValue", JsonNull.INSTANCE);
        object.addProperty("string", "true");
        object.addProperty("number", 1);
        object.add("array", new JsonArray());
        object.add("nested", new JsonObject());

        assertTrue(JsonUtils.readOptionalBoolean(object, "trueValue", false));
        assertFalse(JsonUtils.readOptionalBoolean(object, "falseValue", true));
        assertTrue(JsonUtils.readOptionalBoolean(object, "missing", true));
        assertFalse(JsonUtils.readOptionalBoolean(object, "nullValue", false));

        for (String key : List.of("string", "number", "array", "nested")) {
            assertThrows(JsonParseException.class, () -> JsonUtils.readOptionalBoolean(object, key, false), key);
        }
    }

    /// Verifies strict optional object reading returns nested objects and rejects non-object values.
    @Test
    public void testReadOptionalObject() {
        JsonObject nested = new JsonObject();
        nested.addProperty("ok", true);

        JsonObject object = new JsonObject();
        object.add("nested", nested);
        object.add("nullValue", JsonNull.INSTANCE);
        object.addProperty("string", "{}");
        object.addProperty("number", 1);
        object.addProperty("bool", true);
        object.add("array", new JsonArray());

        assertSame(nested, JsonUtils.readOptionalObject(object, "nested"));
        assertNull(JsonUtils.readOptionalObject(object, "missing"));
        assertNull(JsonUtils.readOptionalObject(object, "nullValue"));

        for (String key : List.of("string", "number", "bool", "array")) {
            assertThrows(JsonParseException.class, () -> JsonUtils.readOptionalObject(object, key), key);
        }
    }

    /// Verifies non-null file deserialization reads valid objects and rejects empty or null JSON files.
    @Test
    public void testFromNonNullJsonFile(@TempDir Path tempDir) throws IOException {
        Path validFile = Files.writeString(tempDir.resolve("valid.json"), "{\"name\":\"hmcl\"}");
        JsonObject parsed = JsonUtils.fromNonNullJsonFile(validFile, JsonObject.class);
        assertEquals("hmcl", JsonUtils.readOptionalString(parsed, "name"));

        Path emptyFile = Files.writeString(tempDir.resolve("empty.json"), "");
        assertThrows(JsonParseException.class, () -> JsonUtils.fromNonNullJsonFile(emptyFile, JsonObject.class));

        Path nullFile = Files.writeString(tempDir.resolve("null.json"), "null");
        assertThrows(JsonParseException.class, () -> JsonUtils.fromNonNullJsonFile(nullFile, JsonObject.class));
    }
}
