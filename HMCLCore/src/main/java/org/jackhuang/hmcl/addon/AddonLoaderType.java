// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon;

import org.jackhuang.hmcl.addon.mod.ModLoaderType;
import org.jackhuang.hmcl.addon.shader.ShaderLoaderType;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/// A mod or shader loader type and the names used to identify it in addon repositories.
@NotNullByDefault
public interface AddonLoaderType {

    /// The built-in loader types in lookup order.
    @Unmodifiable List<AddonLoaderType> VALUES = Stream.<AddonLoaderType>concat(
            Arrays.stream(ModLoaderType.values()),
            Arrays.stream(ShaderLoaderType.values())
    ).toList();

    /// Finds the first built-in type with a matching [name][#names()], ignoring case.
    ///
    /// @param name the loader name reported by the repository
    /// @return the matching type, or `null` if the name is unknown
    static @Nullable AddonLoaderType of(String name) {
        for (var type : VALUES) {
            for (String alias : type.names()) {
                if (name.equalsIgnoreCase(alias))
                    return type;
            }
        }
        return null;
    }

    /// Returns the default display name of this loader type.
    String displayName();

    /// Returns the unmodifiable set of repository names for this type, possibly empty.
    @Unmodifiable Set<String> names();
}
