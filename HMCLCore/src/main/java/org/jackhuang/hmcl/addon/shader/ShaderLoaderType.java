// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.shader;

import org.jackhuang.hmcl.addon.AddonLoaderType;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Unmodifiable;

import java.util.Set;

/// Groups shader loaders by the shader pack format they use.
@NotNullByDefault
public enum ShaderLoaderType implements AddonLoaderType {
    /// The shader pack format used by OptiFine and Iris.
    OPTIFINE_IRIS("OptiFine/Iris", "optifine", "iris"),

    /// The shader pack format used by Aperture.
    APERTURE("Aperture", "aperture");

    /// The default label for the format.
    private final String displayName;

    /// Repository loader names that identify this format.
    private final @Unmodifiable Set<String> names;

    /// Associates the format's display name with its repository names.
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
