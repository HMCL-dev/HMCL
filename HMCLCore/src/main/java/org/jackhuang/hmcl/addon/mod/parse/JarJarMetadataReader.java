// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.parse;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;


/// Reads `META-INF/jarjar/metadata.json`, the JarJar declaration used by Forge since 1.18.2 and by
/// NeoForge.
///
/// Each entry names the jar it embeds and, usually, its Maven coordinates.
@NotNullByDefault
public final class JarJarMetadataReader implements IJarMetadataReader {

    @Override
    public String entryPath() {
        return "META-INF/jarjar/metadata.json";
    }

    @Override
    public void read(byte[] content, IJarMetadataSink sink) {
        JsonObject root = JsonValues.asObject(JsonValues.parse(content));
        if (root == null)
            return;

        JsonArray jars = JsonValues.asArray(root.get("jars"));
        if (jars == null)
            return;

        for (JsonElement element : jars) {
            JsonObject jar = JsonValues.asObject(element);
            if (jar == null)
                continue;

            String path = JsonValues.string(jar, "path");
            if (path != null)
                sink.addNestedJar(path, JiJSource.JAR_JAR, artifact(jar));
        }
    }

    /// Returns the Maven coordinates declared for the jar, or `null` when they are incomplete.
    private static @Nullable MavenArtifact artifact(JsonObject jar) {
        JsonObject identifier = JsonValues.asObject(jar.get("identifier"));
        if (identifier == null)
            return null;

        String group = JsonValues.string(identifier, "group");
        String name = JsonValues.string(identifier, "artifact");
        if (group == null || name == null)
            return null;

        return new MavenArtifact(group, name, JsonValues.string(identifier, "version"));
    }
}
