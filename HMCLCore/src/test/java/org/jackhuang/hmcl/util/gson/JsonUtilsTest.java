// SPDX-FileCopyrightText: Copyright (C) 2024 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.gson;

import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;
import org.jackhuang.hmcl.addon.RemoteAddon;
import org.jackhuang.hmcl.modpack.ModpackFile;
import org.jackhuang.hmcl.modpack.curse.CurseManifestFile;
import org.jackhuang.hmcl.modpack.modrinth.ModrinthManifest;
import org.junit.jupiter.api.Test;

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
}
