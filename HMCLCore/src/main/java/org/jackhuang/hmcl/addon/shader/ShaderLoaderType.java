// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.shader;

import org.jackhuang.hmcl.addon.AddonLoaderType;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.util.Set;

/// Identifies a shader loader reported by a repository or inferred from a local pack.
@NotNullByDefault
public enum ShaderLoaderType implements AddonLoaderType {
    /// A local pack whose directory layout does not distinguish OptiFine from Iris.
    /// Repository names resolve to [#OPTIFINE] and [#IRIS] separately.
    OPTIFINE_IRIS("OptiFine/Iris"),

    /// The OptiFine shader loader.
    OPTIFINE("OptiFine", "optifine"),

    /// The Iris shader loader.
    IRIS("Iris", "iris"),

    /// The Aperture shader loader.
    APERTURE("Aperture", "aperture");

    /// The default display name of the loader.
    private final String displayName;

    /// The repository names that identify this loader.
    private final @Unmodifiable Set<String> names;

    /// Associates the loader's display name with its repository names.
    ShaderLoaderType(String displayName, String... names) {
        this.displayName = displayName;
        this.names = Set.of(names);
    }

    /// Tests whether a repository loader matches this local pack type.
    /// [#OPTIFINE_IRIS] accepts either loader. Unknown tags never match.
    boolean matches(@Nullable AddonLoaderType type) {
        return this == type || this == OPTIFINE_IRIS && (type == OPTIFINE || type == IRIS);
    }

    /// {@inheritDoc}
    @Override
    public String displayName() {
        return displayName;
    }

    /// {@inheritDoc}
    @Override
    public @Unmodifiable Set<String> names() {
        return names;
    }
}
