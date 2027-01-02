// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.meta;

import com.google.gson.*;
import com.google.gson.annotations.JsonAdapter;
import kala.compress.archivers.zip.ZipArchiveEntry;
import org.jackhuang.hmcl.addon.LocalAddonFile;
import org.jackhuang.hmcl.addon.mod.LocalModFile;
import org.jackhuang.hmcl.addon.mod.ModLoaderType;
import org.jackhuang.hmcl.addon.mod.ModManager;
import org.jackhuang.hmcl.util.Immutable;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.tree.ZipFileTree;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Immutable
public final class FabricModMetadata {
    private final String id;
    private final String name;
    private final String version;
    private final String description;
    private final @Nullable JsonElement icon;
    private final List<FabricModAuthor> authors;
    private final Map<String, String> contact;

    public FabricModMetadata() {
        this("", "", "", (JsonElement) null, "", Collections.emptyList(), Collections.emptyMap());
    }

    public FabricModMetadata(String id, String name, String version, String icon, String description, List<FabricModAuthor> authors, Map<String, String> contact) {
        this(id, name, version, icon == null ? null : new JsonPrimitive(icon), description, authors, contact);
    }

    private FabricModMetadata(String id, String name, String version, @Nullable JsonElement icon, String description, List<FabricModAuthor> authors, Map<String, String> contact) {
        this.id = id;
        this.name = name;
        this.version = version;
        this.icon = icon;
        this.description = description;
        this.authors = authors;
        this.contact = contact;
    }

    public static LocalModFile fromFile(ModManager modManager, Path modFile, ZipFileTree tree) throws IOException, JsonParseException {
        ZipArchiveEntry mcmod = tree.getEntry("fabric.mod.json");
        if (mcmod == null)
            throw new IOException("File " + modFile + " is not a Fabric mod.");
        FabricModMetadata metadata = JsonUtils.fromNonNullJsonFully(tree.getInputStream(mcmod), FabricModMetadata.class);
        String id = metadata.id == null ? "" : metadata.id;
        String name = StringUtils.isBlank(metadata.name) ? id : metadata.name;
        String description = metadata.description == null ? "" : metadata.description;
        String version = metadata.version == null ? "" : metadata.version;
        String authors = metadata.authors == null ? "" : metadata.authors.stream().map(author -> author.name).collect(Collectors.joining(", "));
        return new LocalModFile(modManager, modManager.getLocalMod(id, ModLoaderType.FABRIC), modFile, name, new LocalAddonFile.Description(description),
                authors, version, "", metadata.contact != null ? metadata.contact.getOrDefault("homepage", "") : "", resolveIconPath(metadata.icon));
    }

    /// Resolves a Fabric or Quilt `icon` field, which may be a single path string or a size-to-path object.
    /// When an object is supplied, prefers the largest numeric size key, falling back to the first string value.
    static String resolveIconPath(@Nullable JsonElement icon) {
        if (icon == null || icon.isJsonNull()) {
            return "";
        }
        if (icon.isJsonPrimitive() && icon.getAsJsonPrimitive().isString()) {
            return icon.getAsString();
        }
        if (icon.isJsonObject()) {
            String bestPath = null;
            int bestSize = Integer.MIN_VALUE;
            String fallbackPath = null;
            for (Map.Entry<String, JsonElement> entry : icon.getAsJsonObject().entrySet()) {
                JsonElement value = entry.getValue();
                if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
                    continue;
                }
                String path = value.getAsString();
                if (fallbackPath == null) {
                    fallbackPath = path;
                }
                try {
                    int size = Integer.parseInt(entry.getKey());
                    if (size > bestSize) {
                        bestSize = size;
                        bestPath = path;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
            if (bestPath != null) {
                return bestPath;
            }
            return fallbackPath != null ? fallbackPath : "";
        }
        return "";
    }

    @JsonAdapter(FabricModAuthorSerializer.class)
    public static final class FabricModAuthor {
        private final String name;

        public FabricModAuthor() {
            this("");
        }

        public FabricModAuthor(String name) {
            this.name = name;
        }
    }

    public static final class FabricModAuthorSerializer implements JsonSerializer<FabricModAuthor>, JsonDeserializer<FabricModAuthor> {
        @Override
        public FabricModAuthor deserialize(JsonElement json, Type typeOfT, JsonDeserializationContext context) throws JsonParseException {
            return json.isJsonPrimitive() ? new FabricModAuthor(json.getAsString()) : new FabricModAuthor(json.getAsJsonObject().getAsJsonPrimitive("name").getAsString());
        }

        @Override
        public JsonElement serialize(FabricModAuthor src, Type typeOfSrc, JsonSerializationContext context) {
            return src == null ? JsonNull.INSTANCE : new JsonPrimitive(src.name);
        }
    }
}
