// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.shader;

import org.jackhuang.hmcl.addon.AddonLoaderType;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Unmodifiable;

import java.util.Set;

/// Identifies shader loaders named in addon repository metadata.
@NotNullByDefault
public enum ShaderLoaderType implements AddonLoaderType {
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
