// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.parse;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.jackhuang.hmcl.addon.mod.ModLoaderType;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.Map;

/// Reads `fabric.mod.json`.
///
/// The metadata may declare one mod, its dependencies and the jars it embeds.
@NotNullByDefault
public final class FabricModJsonReader implements IJarMetadataReader {

    @Override
    public String entryPath() {
        return "fabric.mod.json";
    }

    @Override
    public void read(byte[] content, IJarMetadataSink sink) {
        JsonObject object = JsonValues.asObject(JsonValues.parse(content));
        if (object == null)
            return;

        String id = JsonValues.string(object, "id");
        if (id == null)
            return;

        ModInfo.Builder mod = ModInfo.builder(ModLoaderType.FABRIC)
                .id(id)
                .name(JsonValues.string(object, "name"))
                .version(JsonValues.string(object, "version"))
                .description(JsonValues.string(object, "description"))
                .iconPath(JsonValues.string(object, "icon"))
                .url(homepage(object))
                .authors(JsonValues.asStringList(object.get("authors")));

        readDependencies(mod, object, "depends", DependencyKind.REQUIRED);
        readDependencies(mod, object, "recommends", DependencyKind.RECOMMENDED);
        readDependencies(mod, object, "suggests", DependencyKind.OPTIONAL);
        readDependencies(mod, object, "conflicts", DependencyKind.DISCOURAGED);
        readDependencies(mod, object, "breaks", DependencyKind.INCOMPATIBLE);
        mod.provides(JsonValues.asStringList(object.get("provides")));

        sink.addMod(mod.build());

        JsonArray jars = JsonValues.asArray(object.get("jars"));
        if (jars != null) {
            for (JsonElement element : jars) {
                String file = JsonValues.string(JsonValues.asObject(element), "file");
                if (file != null)
                    sink.addNestedJar(file, JiJSource.FABRIC);
            }
        }
    }

    /// Returns the declared home page, falling back to the source repository.
    private static @Nullable String homepage(JsonObject object) {
        String homepage = JsonValues.nestedString(object, "contact", "homepage");
        return homepage != null ? homepage : JsonValues.nestedString(object, "contact", "sources");
    }

    /// Adds the dependencies declared by one member, such as `depends`.
    private static void readDependencies(ModInfo.Builder mod, JsonObject object, String member, DependencyKind kind) {
        JsonObject dependencies = JsonValues.asObject(object.get(member));
        if (dependencies == null)
            return;

        for (Map.Entry<String, JsonElement> entry : dependencies.entrySet()) {
            String modId = entry.getKey().trim();
            if (modId.isEmpty())
                continue;

            mod.dependencyIfAbsent(new ModDependency(modId, JsonValues.asRange(entry.getValue()), kind, DependencySide.BOTH));
        }
    }
}
