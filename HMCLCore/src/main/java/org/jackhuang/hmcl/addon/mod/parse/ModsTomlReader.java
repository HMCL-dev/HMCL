// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.parse;

import org.jackhuang.hmcl.addon.mod.ModLoaderType;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/// Reads `META-INF/mods.toml` and `META-INF/neoforge.mods.toml`.
///
/// One file may declare several mods and the dependencies of each of them. The loader is taken
/// from the declaration itself, because NeoForge reuses the Forge format.
///
/// The file is read with [TomlScanner] rather than a strict TOML parser: real mod metadata often
/// contains constructs the specification rejects, and rejecting the file would hide a mod that the
/// game itself loads.
@NotNullByDefault
public final class ModsTomlReader implements IJarMetadataReader {
    /// The entry path this reader reads.
    private final String entryPath;
    /// The loader assumed when the file does not name one.
    private final ModLoaderType preferredLoader;

    /// Creates a reader for the given entry path.
    public ModsTomlReader(String entryPath, ModLoaderType preferredLoader) {
        this.entryPath = entryPath;
        this.preferredLoader = preferredLoader;
    }

    /// Returns the reader for Forge mods.
    public static ModsTomlReader forge() {
        return new ModsTomlReader("META-INF/mods.toml", ModLoaderType.FORGE);
    }

    /// Returns the reader for NeoForge mods.
    public static ModsTomlReader neoForge() {
        return new ModsTomlReader("META-INF/neoforge.mods.toml", ModLoaderType.NEO_FORGE);
    }

    @Override
    public String entryPath() {
        return entryPath;
    }

    @Override
    public void read(byte[] content, IJarMetadataSink sink) {
        TomlScanner.Document toml = TomlScanner.parse(content);

        List<Map<String, Object>> mods = toml.array("mods");
        if (mods.isEmpty())
            return;

        ModLoaderType loader = resolveLoader(toml);
        String defaultLogo = string(toml.value("", "logoFile"));
        Map<String, ModInfo.Builder> builders = new LinkedHashMap<>();

        for (Map<String, Object> table : mods) {
            String modId = string(table.get("modId"));
            // An unfilled build template is not a mod: NeoForge reads the file next to it instead.
            if (modId == null || modId.contains("${"))
                continue;

            String logo = string(table.get("logoFile"));
            builders.put(modId, ModInfo.builder(loader)
                    .id(modId)
                    .name(string(table.get("displayName")))
                    .version(resolveVersion(string(table.get("version")), sink))
                    .description(string(table.get("description")))
                    .url(string(table.get("displayURL")))
                    .iconPath(logo != null ? logo : defaultLogo)
                    .authors(strings(table.get("authors"))));
        }

        for (Map<String, Object> table : toml.array("dependencies")) {
            ModInfo.Builder target = builders.get(string(table.get(TomlScanner.OWNER)));
            if (target == null) {
                if (builders.size() != 1)
                    continue;
                target = builders.values().iterator().next();
            }

            addDependency(target, table);
        }

        for (ModInfo.Builder builder : builders.values()) {
            sink.addMod(builder.build());
        }
    }

    /// Replaces the Forge placeholder for the jar version.
    private static @Nullable String resolveVersion(@Nullable String version, IJarMetadataSink sink) {
        if (version == null)
            return null;

        String jarVersion = sink.jarVersion();
        return jarVersion != null ? version.replace("${file.jarVersion}", jarVersion) : version;
    }

    /// Determines the loader from the declared dependencies, falling back to the entry path.
    private ModLoaderType resolveLoader(TomlScanner.Document toml) {
        for (Map<String, Object> table : toml.array("dependencies")) {
            String modId = string(table.get("modId"));
            if ("neoforge".equals(modId))
                return ModLoaderType.NEO_FORGE;
            if ("forge".equals(modId))
                return ModLoaderType.FORGE;
        }

        return preferredLoader;
    }

    /// Adds one dependency table to the given mod.
    private static void addDependency(ModInfo.Builder target, Map<String, Object> table) {
        String modId = string(table.get("modId"));
        if (modId == null)
            return;

        target.dependencyIfAbsent(new ModDependency(
                modId,
                string(table.get("versionRange")),
                dependencyKind(table),
                dependencySide(string(table.get("side")))));
    }

    /// Returns the declared dependency kind, falling back to the `mandatory` flag.
    private static DependencyKind dependencyKind(Map<String, Object> table) {
        String type = string(table.get("type"));
        if (type != null) {
            return switch (type) {
                case "optional" -> DependencyKind.OPTIONAL;
                case "incompatible" -> DependencyKind.INCOMPATIBLE;
                case "discouraged" -> DependencyKind.DISCOURAGED;
                default -> DependencyKind.REQUIRED;
            };
        }

        return Boolean.TRUE.equals(table.get("mandatory")) ? DependencyKind.REQUIRED : DependencyKind.OPTIONAL;
    }

    /// Returns the declared dependency side.
    private static DependencySide dependencySide(@Nullable String side) {
        if (side == null)
            return DependencySide.BOTH;

        return switch (side) {
            case "CLIENT" -> DependencySide.CLIENT;
            case "SERVER" -> DependencySide.SERVER;
            default -> DependencySide.BOTH;
        };
    }

    /// Returns a scalar as text, or `null` when it is absent.
    private static @Nullable String string(@Nullable Object value) {
        if (value instanceof String text) {
            String trimmed = text.trim();
            return trimmed.isEmpty() ? null : trimmed;
        }

        return value != null ? value.toString() : null;
    }

    /// Returns the `authors` value, which may be a string or an array.
    private static List<String> strings(@Nullable Object value) {
        if (value instanceof List<?> list) {
            List<String> authors = new ArrayList<>(list.size());
            for (Object element : list) {
                String name = string(element);
                if (name != null)
                    authors.add(name);
            }
            return authors;
        }

        String name = string(value);
        return name != null ? List.of(name) : List.of();
    }
}
