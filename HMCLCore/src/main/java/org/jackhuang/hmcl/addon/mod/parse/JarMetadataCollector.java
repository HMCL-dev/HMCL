// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.parse;

import org.jackhuang.hmcl.addon.mod.ModLoaderType;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/// Collects what every metadata reader reports for one jar.
///
/// Two formats may describe the same mod, for instance `mods.toml` and `mcmod.info`, so additions
/// are merged instead of duplicated: the format applied first keeps its values and the later one
/// only fills the gaps.
@NotNullByDefault
final class JarMetadataCollector implements IJarMetadataSink {
    /// The manifest version, used to resolve the jar version placeholder.
    private final @Nullable String jarVersion;
    /// The mods declared so far, in declaration order.
    private final List<ModInfo> mods = new ArrayList<>(2);
    /// The embedded jars declared so far, keyed by normalized entry path.
    private final Map<String, NestedJar> nestedJars = new LinkedHashMap<>(2);

    JarMetadataCollector(@Nullable String jarVersion) {
        this.jarVersion = jarVersion;
    }

    @Override
    public @Nullable String jarVersion() {
        return jarVersion;
    }

    @Override
    public void addMod(ModInfo mod) {
        for (int i = 0; i < mods.size(); i++) {
            ModInfo existing = mods.get(i);
            if (describes(existing, mod)) {
                mods.set(i, merge(existing, mod));
                return;
            }
        }
        mods.add(mod);
    }

    @Override
    public void addNestedJar(String path, JiJSource source, @Nullable MavenArtifact artifact) {
        String normalized = normalize(path);
        if (normalized == null)
            return;

        NestedJar existing = nestedJars.get(normalized);
        if (existing == null) {
            nestedJars.put(normalized, new NestedJar(normalized, EnumSet.of(source), artifact));
        } else {
            Set<JiJSource> sources = EnumSet.copyOf(existing.sources());
            sources.add(source);
            nestedJars.put(normalized, new NestedJar(normalized, sources, existing.artifact() != null ? existing.artifact() : artifact));
        }
    }

    /// Returns the declared mods, in declaration order.
    @Unmodifiable List<ModInfo> getMods() {
        return List.copyOf(mods);
    }

    /// Returns the declared embedded jars, in declaration order.
    @Unmodifiable List<NestedJar> getNestedJars() {
        return List.copyOf(nestedJars.values());
    }

    /// Returns whether the incoming mod describes the same mod as the collected one.
    private static boolean describes(ModInfo existing, ModInfo incoming) {
        String existingId = existing.getId();
        String incomingId = incoming.getId();
        if (existingId == null || incomingId == null || !existingId.equalsIgnoreCase(incomingId))
            return false;

        if (existing.getLoader() == incoming.getLoader())
            return true;

        // A LiteLoader mod often carries an mcmod.info that only describes it.
        return existing.getLoader() == ModLoaderType.LITE_LOADER && incoming.getLoader() == ModLoaderType.FORGE;
    }

    /// Returns the collected mod with the gaps filled from the incoming one.
    private static ModInfo merge(ModInfo base, ModInfo extra) {
        ModInfo.Builder builder = ModInfo.builder(base.getLoader())
                .id(firstNonNull(base.getId(), extra.getId()))
                .name(firstNonNull(base.getName(), extra.getName()))
                .version(firstNonNull(base.getVersion(), extra.getVersion()))
                .description(firstNonNull(base.getDescription(), extra.getDescription()))
                .url(firstNonNull(base.getUrl(), extra.getUrl()))
                .iconPath(firstNonNull(base.getIconPath(), extra.getIconPath()))
                .authors(base.getAuthors())
                .dependencies(base.getDependencies())
                .provides(base.getProvides());

        builder.authors(extra.getAuthors())
                .dependencies(extra.getDependencies())
                .provides(extra.getProvides());
        return builder.build();
    }

    private static @Nullable String firstNonNull(@Nullable String first, @Nullable String second) {
        return first != null ? first : second;
    }

    /// Normalizes an entry path declared by metadata, or returns `null` when it names nothing usable.
    private static @Nullable String normalize(String path) {
        String normalized = path.trim().replace('\\', '/');
        while (normalized.startsWith("./") || normalized.startsWith("/"))
            normalized = normalized.substring(normalized.startsWith("./") ? 2 : 1);

        return normalized.isEmpty() || normalized.endsWith("/") ? null : normalized;
    }

    /// An embedded jar declared by at least one metadata format.
    ///
    /// @param path the normalized entry path inside the declaring jar
    /// @param sources the mechanisms that declared it
    /// @param artifact the Maven coordinates declared for it, or `null`
    @NotNullByDefault
    record NestedJar(String path, Set<JiJSource> sources, @Nullable MavenArtifact artifact) {
    }
}
