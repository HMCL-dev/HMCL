// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.parse;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

/// Maven coordinates declared for an embedded jar, normally by JarJar metadata.
///
/// @param group the Maven group id
/// @param name the Maven artifact id
/// @param version the exact version, or `null` when the declaration leaves it open
@NotNullByDefault
public record MavenArtifact(String group, String name, @Nullable String version) {

    @Override
    public String toString() {
        return version != null ? group + ":" + name + ":" + version : group + ":" + name;
    }
}
