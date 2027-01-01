// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.relation;

import org.jackhuang.hmcl.addon.mod.parse.DependencySide;
import org.jackhuang.hmcl.addon.mod.parse.JarNode;
import org.jackhuang.hmcl.addon.mod.parse.LoaderFamily;
import org.jackhuang.hmcl.addon.mod.parse.ModDependency;
import org.jackhuang.hmcl.addon.mod.parse.ModInfo;
import org.jackhuang.hmcl.addon.mod.relation.VersionRangeMatcher.Match;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/// Finds the mods that one installed file embeds several times and picks the copy that applies.
///
/// Mods that support several game versions in one file embed one copy of a library per version and
/// let the game version decide which copy loads. Picking that copy keeps the other copies from being
/// read as missing or mismatched dependencies.
@NotNullByDefault
final class MultiVersionBundleSelector {
    /// The game id every metadata format agrees on.
    private static final String MINECRAFT = "minecraft";

    private MultiVersionBundleSelector() {
    }

    /// Returns one bundle per mod id that the file embeds more than once.
    ///
    /// Copies are grouped per loader family, so the same id declared for Fabric and for Forge is not
    /// a bundle. Bundles keep tree order.
    static @Unmodifiable List<MultiVersionBundle> detect(Path file, JarNode jar, @Nullable String gameVersion) {
        Map<String, List<JarNode>> groups = new LinkedHashMap<>();
        Map<String, String> ids = new LinkedHashMap<>();

        for (JarNode node : jar.descendantsAndSelf()) {
            for (ModInfo mod : node.getMods()) {
                String id = mod.getId();
                if (id == null || id.isBlank())
                    continue;

                String group = LoaderFamily.of(mod.getLoader()) + "|" + id.toLowerCase(Locale.ROOT);
                ids.putIfAbsent(group, id.trim());
                List<JarNode> copies = groups.computeIfAbsent(group, key -> new ArrayList<>(2));
                if (copies.isEmpty() || copies.get(copies.size() - 1) != node)
                    copies.add(node);
            }
        }

        List<MultiVersionBundle> bundles = new ArrayList<>(0);
        for (Map.Entry<String, List<JarNode>> group : groups.entrySet()) {
            if (group.getValue().size() < 2)
                continue;

            String modId = ids.get(group.getKey());
            List<JarNode> copies = List.copyOf(group.getValue());
            bundles.add(new MultiVersionBundle(file, modId, copies, select(modId, copies, gameVersion)));
        }
        return List.copyOf(bundles);
    }

    /// Returns the copy the game version selects, or `null` when no copy applies.
    ///
    /// Copies that all declare the same version are interchangeable, so the first one is used. When
    /// several distinct copies match, the highest version wins, so the choice stays deterministic.
    private static @Nullable JarNode select(String modId, @Unmodifiable List<JarNode> copies, @Nullable String gameVersion) {
        if (copies.isEmpty())
            return null;

        String shared = versionOf(copies.get(0), modId);
        boolean identical = shared != null;
        for (int i = 1; i < copies.size() && identical; i++) {
            identical = Objects.equals(shared, versionOf(copies.get(i), modId));
        }
        if (identical)
            return copies.get(0);

        if (gameVersion == null)
            return null;

        JarNode best = null;
        String bestVersion = null;
        for (JarNode copy : copies) {
            if (minecraftMatch(copy, gameVersion) != Match.SATISFIED)
                continue;

            String version = versionOf(copy, modId);
            if (best == null || isHigher(version, bestVersion)) {
                best = copy;
                bestVersion = version;
            }
        }
        return best;
    }

    /// Returns whether the first version orders above the second; unreadable versions never win.
    private static boolean isHigher(@Nullable String first, @Nullable String second) {
        if (second == null)
            return first != null;

        Integer comparison = VersionRangeMatcher.compare(first, second);
        return comparison != null && comparison > 0;
    }

    /// Checks the first game version requirement the copy declares.
    private static Match minecraftMatch(JarNode copy, String gameVersion) {
        for (ModInfo mod : copy.getMods()) {
            for (ModDependency dependency : mod.getDependencies()) {
                if (!MINECRAFT.equalsIgnoreCase(dependency.modId()))
                    continue;
                if (dependency.side() == DependencySide.SERVER)
                    continue;

                return VersionRangeMatcher.check(dependency.versionRange(), gameVersion);
            }
        }
        return Match.UNKNOWN;
    }

    /// Returns the version the copy declares for the mod, or its first declared version.
    private static @Nullable String versionOf(JarNode copy, String modId) {
        String fallback = null;
        for (ModInfo mod : copy.getMods()) {
            String version = mod.getVersion();
            if (version == null)
                continue;

            if (modId.equalsIgnoreCase(mod.getId()))
                return version;
            if (fallback == null)
                fallback = version;
        }
        return fallback;
    }
}
