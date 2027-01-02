// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.meta;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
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
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

@Immutable
public final class QuiltModMetadata {
    private static final class QuiltLoader {
        private static final class Metadata {
            private final @Nullable String name;
            private final @Nullable String description;
            private final @Nullable JsonObject contributors;
            private final @Nullable JsonElement icon;
            private final @Nullable JsonObject contact;

            public Metadata(@Nullable String name, @Nullable String description, @Nullable JsonObject contributors, @Nullable JsonElement icon, @Nullable JsonObject contact) {
                this.name = name;
                this.description = description;
                this.contributors = contributors;
                this.icon = icon;
                this.contact = contact;
            }
        }

        private final String id;
        private final String version;
        private final @Nullable Metadata metadata;

        public QuiltLoader(String id, String version, @Nullable Metadata metadata) {
            this.id = id;
            this.version = version;
            this.metadata = metadata;
        }
    }

    private final int schema_version;
    private final QuiltLoader quilt_loader;

    public QuiltModMetadata(int schemaVersion, QuiltLoader quiltLoader) {
        this.schema_version = schemaVersion;
        this.quilt_loader = quiltLoader;
    }

    public static LocalModFile fromFile(ModManager modManager, Path modFile, ZipFileTree tree) throws IOException, JsonParseException {
        ZipArchiveEntry path = tree.getEntry("quilt.mod.json");
        if (path == null) {
            throw new IOException("File " + modFile + " is not a Quilt mod.");
        }

        QuiltModMetadata root = JsonUtils.fromNonNullJsonFully(tree.getInputStream(path), QuiltModMetadata.class);
        if (root.schema_version != 1 || root.quilt_loader == null || StringUtils.isBlank(root.quilt_loader.id)) {
            throw new IOException("File " + modFile + " is not a supported Quilt mod.");
        }

        QuiltLoader loader = root.quilt_loader;
        QuiltLoader.@Nullable Metadata metadata = loader.metadata;
        String name = metadata != null && StringUtils.isNotBlank(metadata.name) ? metadata.name : loader.id;
        String description = metadata != null && metadata.description != null ? metadata.description : "";
        String authors = formatContributors(metadata != null ? metadata.contributors : null);
        String version = loader.version != null ? loader.version : "";
        String homepage = "";
        if (metadata != null && metadata.contact != null) {
            homepage = Optional.ofNullable(metadata.contact.get("homepage"))
                    .filter(JsonElement::isJsonPrimitive)
                    .map(JsonElement::getAsString)
                    .orElse("");
        }
        String icon = metadata != null ? FabricModMetadata.resolveIconPath(metadata.icon) : "";

        return new LocalModFile(
                modManager,
                modManager.getLocalMod(loader.id, ModLoaderType.QUILT),
                modFile,
                name,
                new LocalAddonFile.Description(description),
                authors,
                version,
                "",
                homepage,
                icon
        );
    }

    /// Formats the optional Quilt `contributors` map, where each role value may be a string or an array of strings.
    private static String formatContributors(@Nullable JsonObject contributors) {
        if (contributors == null || contributors.isEmpty()) {
            return "";
        }
        List<String> formatted = new ArrayList<>();
        for (Map.Entry<String, JsonElement> entry : contributors.entrySet()) {
            JsonElement value = entry.getValue();
            if (value.isJsonPrimitive()) {
                formatted.add(String.format("%s (%s)", entry.getKey(), value.getAsString()));
            } else if (value.isJsonArray()) {
                String roles = value.getAsJsonArray().asList().stream()
                        .filter(JsonElement::isJsonPrimitive)
                        .map(JsonElement::getAsString)
                        .collect(Collectors.joining(", "));
                formatted.add(roles.isEmpty() ? entry.getKey() : String.format("%s (%s)", entry.getKey(), roles));
            } else {
                formatted.add(entry.getKey());
            }
        }
        return String.join(", ", formatted);
    }
}
