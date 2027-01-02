// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.parse;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.jackhuang.hmcl.addon.mod.ModLoaderType;
import org.jetbrains.annotations.NotNullByDefault;

import java.util.Map;

/// Reads `litemod.json`.
///
/// The `name` member is the mod id. Its `mcversion` becomes a required dependency on `minecraft`,
/// and `dependsOn` and `requiredAPIs` become required dependencies.
@NotNullByDefault
public final class LiteModReader implements IJarMetadataReader {

    @Override
    public String entryPath() {
        return "litemod.json";
    }

    @Override
    public void read(byte[] content, IJarMetadataSink sink) {
        JsonObject object = JsonValues.asObject(JsonValues.parse(content));
        if (object == null)
            return;

        String id = JsonValues.string(object, "name");
        if (id == null)
            return;

        ModInfo.Builder mod = ModInfo.builder(ModLoaderType.LITE_LOADER)
                .id(id)
                .name(id)
                .version(JsonValues.string(object, "version"))
                .description(JsonValues.string(object, "description"))
                .url(JsonValues.string(object, "url"))
                .author(JsonValues.string(object, "author"));

        String minecraft = JsonValues.string(object, "mcversion");
        if (minecraft != null)
            mod.dependencyIfAbsent(ModDependency.required("minecraft", minecraft));

        for (String dependency : JsonValues.asStringList(object.get("dependsOn"))) {
            mod.dependencyIfAbsent(ModDependency.required(dependency));
        }

        JsonObject requiredApis = JsonValues.asObject(object.get("requiredAPIs"));
        if (requiredApis != null) {
            for (Map.Entry<String, JsonElement> entry : requiredApis.entrySet()) {
                if (!entry.getKey().isBlank())
                    mod.dependencyIfAbsent(ModDependency.required(entry.getKey(), JsonValues.asString(entry.getValue())));
            }
        }

        sink.addMod(mod.build());
    }
}
