// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.parse;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.jackhuang.hmcl.addon.mod.ModLoaderType;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/// Reads `quilt.mod.json`.
///
/// The mod itself lives in `quilt_loader`, together with its dependencies, the ids it provides and
/// the jars it embeds.
@NotNullByDefault
public final class QuiltModJsonReader implements IJarMetadataReader {

    @Override
    public String entryPath() {
        return "quilt.mod.json";
    }

    @Override
    public void read(byte[] content, IJarMetadataSink sink) {
        JsonObject root = JsonValues.asObject(JsonValues.parse(content));
        if (root == null)
            return;

        JsonObject loader = JsonValues.asObject(root.get("quilt_loader"));
        if (loader == null)
            return;

        String id = JsonValues.string(loader, "id");
        if (id == null)
            return;

        JsonObject metadata = JsonValues.asObject(loader.get("metadata"));
        ModInfo.Builder mod = ModInfo.builder(ModLoaderType.QUILT)
                .id(id)
                .name(JsonValues.string(metadata, "name"))
                .version(JsonValues.string(loader, "version"))
                .description(JsonValues.string(metadata, "description"))
                .iconPath(JsonValues.string(metadata, "icon"))
                .url(JsonValues.nestedString(metadata, "contact", "homepage"))
                .authors(contributors(metadata));

        readDependencies(mod, loader, "depends", false);
        readDependencies(mod, loader, "breaks", true);
        readProvides(mod, loader);
        sink.addMod(mod.build());

        JsonArray jars = JsonValues.asArray(loader.get("jars"));
        if (jars != null) {
            for (JsonElement element : jars) {
                String file = JsonValues.string(JsonValues.asObject(element), "file");
                if (file != null)
                    sink.addNestedJar(file, JiJSource.QUILT);
            }
        }
    }

    /// Returns the contributor names, in declaration order.
    private static List<String> contributors(@Nullable JsonObject metadata) {
        JsonObject contributors = JsonValues.asObject(metadata != null ? metadata.get("contributors") : null);
        if (contributors == null)
            return List.of();

        List<String> names = new ArrayList<>(contributors.size());
        for (String name : contributors.keySet()) {
            names.add(name);
        }
        return names;
    }

    /// Adds the entries of a dependency array, such as `depends` or `breaks`.
    private static void readDependencies(ModInfo.Builder mod, JsonObject loader, String member, boolean incompatible) {
        JsonArray dependencies = JsonValues.asArray(loader.get(member));
        if (dependencies == null)
            return;

        for (JsonElement element : dependencies) {
            JsonObject dependency = JsonValues.asObject(element);
            if (dependency == null)
                continue;

            String modId = JsonValues.string(dependency, "id");
            if (modId == null)
                continue;

            DependencyKind kind = incompatible
                    ? DependencyKind.INCOMPATIBLE
                    : isOptional(dependency) ? DependencyKind.OPTIONAL : DependencyKind.REQUIRED;
            mod.dependencyIfAbsent(new ModDependency(modId, JsonValues.asRange(dependency.get("versions")), kind, DependencySide.BOTH));
        }
    }

    /// Returns whether the dependency is marked optional.
    private static boolean isOptional(JsonObject dependency) {
        JsonElement optional = dependency.get("optional");
        return optional != null && optional.isJsonPrimitive() && optional.getAsJsonPrimitive().isBoolean()
                && optional.getAsBoolean();
    }

    /// Adds the ids this mod answers to besides its own.
    private static void readProvides(ModInfo.Builder mod, JsonObject loader) {
        JsonArray provides = JsonValues.asArray(loader.get("provides"));
        if (provides == null)
            return;

        for (JsonElement element : provides) {
            String modId = element.isJsonObject()
                    ? JsonValues.string(element.getAsJsonObject(), "id")
                    : JsonValues.asString(element);
            if (modId != null)
                mod.provide(modId);
        }
    }
}
