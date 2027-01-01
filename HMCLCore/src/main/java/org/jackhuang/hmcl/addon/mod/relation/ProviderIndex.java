// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.relation;

import org.jackhuang.hmcl.addon.mod.parse.JarNode;
import org.jackhuang.hmcl.addon.mod.parse.LoaderFamily;
import org.jackhuang.hmcl.addon.mod.parse.ModInfo;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Unmodifiable;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/// The mods the active installed files provide, indexed by loader family and mod id.
///
/// Every id is compared without regard to case, because loaders treat `FabricAPI` and `fabricapi` as
/// the same mod. Mods of a disabled file are not indexed, since they do not load.
@NotNullByDefault
final class ProviderIndex {
    /// One mod and the jar declaring it.
    ///
    /// @param file the installed file
    /// @param node the jar declaring the mod
    /// @param mod the declared mod
    /// @param order the position of the mod in scan order
    record Provider(Path file, JarNode node, ModInfo mod, int order) {
    }

    /// The providers of each id, grouped by loader family.
    private final Map<LoaderFamily, Map<String, List<Provider>>> byFamily = new EnumMap<>(LoaderFamily.class);

    /// Creates an empty index.
    private ProviderIndex() {
    }

    /// Indexes the given files, which must be active and parsed, in iteration order.
    static ProviderIndex of(Map<Path, JarNode> files) {
        ProviderIndex index = new ProviderIndex();
        int order = 0;

        for (Map.Entry<Path, JarNode> file : files.entrySet()) {
            for (JarNode node : file.getValue().descendantsAndSelf()) {
                for (ModInfo mod : node.getMods()) {
                    Provider provider = new Provider(file.getKey(), node, mod, order++);
                    LoaderFamily family = LoaderFamily.of(mod.getLoader());

                    String id = mod.getId();
                    if (id != null && !id.isBlank())
                        index.register(family, id, provider);

                    for (String alias : mod.getProvides()) {
                        index.register(family, alias, provider);
                    }
                }
            }
        }

        return index;
    }

    /// Registers one provider under one id.
    private void register(LoaderFamily family, String modId, Provider provider) {
        if (modId.isBlank())
            return;

        byFamily.computeIfAbsent(family, key -> new LinkedHashMap<>())
                .computeIfAbsent(key(modId), key -> new ArrayList<>(2))
                .add(provider);
    }

    /// Returns the providers of the id in the given family, in scan order.
    @Unmodifiable List<Provider> providers(LoaderFamily family, String modId) {
        Map<String, List<Provider>> byId = byFamily.get(family);
        if (byId == null)
            return List.of();

        List<Provider> providers = byId.get(key(modId));
        return providers == null ? List.of() : providers;
    }

    /// Returns whether a family other than the given one provides the id.
    boolean providesInOtherFamily(LoaderFamily family, String modId) {
        for (Map.Entry<LoaderFamily, Map<String, List<Provider>>> entry : byFamily.entrySet()) {
            if (entry.getKey() != family && entry.getValue().containsKey(key(modId)))
                return true;
        }
        return false;
    }

    /// Normalizes a mod id for comparison.
    private static String key(String modId) {
        return modId.toLowerCase(Locale.ROOT);
    }
}
