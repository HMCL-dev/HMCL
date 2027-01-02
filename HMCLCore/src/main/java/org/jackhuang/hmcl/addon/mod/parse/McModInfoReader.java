// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.parse;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.jackhuang.hmcl.addon.mod.ModLoaderType;
import org.jetbrains.annotations.NotNullByDefault;


/// Reads `mcmod.info`, the Forge metadata used up to Minecraft 1.12.2.
///
/// The file holds either an array of mods or an object with a `modList` array. Its `mcversion`
/// becomes a required dependency on `minecraft`, as on newer loaders.
@NotNullByDefault
public final class McModInfoReader implements IJarMetadataReader {

    @Override
    public String entryPath() {
        return "mcmod.info";
    }

    @Override
    public void read(byte[] content, IJarMetadataSink sink) {
        JsonElement root = JsonValues.parse(content);
        JsonArray mods = JsonValues.asArray(root);
        if (mods == null) {
            JsonObject object = JsonValues.asObject(root);
            mods = object != null ? JsonValues.asArray(object.get("modList")) : null;
        }
        if (mods == null)
            return;

        for (JsonElement element : mods) {
            JsonObject object = JsonValues.asObject(element);
            if (object == null)
                continue;

            String id = JsonValues.string(object, "modid");
            if (id == null)
                continue;

            ModInfo.Builder mod = ModInfo.builder(ModLoaderType.FORGE)
                    .id(id)
                    .name(JsonValues.string(object, "name"))
                    .version(JsonValues.string(object, "version"))
                    .description(JsonValues.string(object, "description"))
                    .url(JsonValues.string(object, "url"))
                    .authors(JsonValues.asStringList(object.get("authorList")));

            String minecraft = JsonValues.string(object, "mcversion");
            if (minecraft != null)
                mod.dependencyIfAbsent(ModDependency.required("minecraft", minecraft));

            addDependencies(mod, object.get("dependencies"));
            addDependencies(mod, object.get("requiredMods"));
            sink.addMod(mod.build());
        }
    }

    /// Adds dependencies declared as an array of ids or of `id@range` entries.
    private static void addDependencies(ModInfo.Builder mod, JsonElement element) {
        for (String declaration : JsonValues.asStringList(element)) {
            int separator = declaration.indexOf('@');
            String modId = separator >= 0 ? declaration.substring(0, separator) : declaration;
            String range = separator >= 0 ? declaration.substring(separator + 1) : null;
            if (!modId.isBlank())
                mod.dependencyIfAbsent(ModDependency.required(modId.trim(), range));
        }
    }
}
