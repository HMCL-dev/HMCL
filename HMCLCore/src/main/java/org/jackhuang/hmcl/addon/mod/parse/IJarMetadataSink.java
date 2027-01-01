// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.parse;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

/// Receives what a [IJarMetadataReader] finds in one jar.
@NotNullByDefault
public interface IJarMetadataSink {

    /// Returns the `Implementation-Version` of the jar manifest, or `null` when it declares none.
    ///
    /// Readers use it to resolve the `${file.jarVersion}` placeholder of Forge and NeoForge.
    @Nullable String jarVersion();

    /// Adds a mod declared by the metadata.
    void addMod(ModInfo mod);

    /// Declares an embedded jar without Maven coordinates.
    default void addNestedJar(String path, JiJSource source) {
        addNestedJar(path, source, null);
    }

    /// Declares an embedded jar.
    ///
    /// @param path the entry path of the jar inside the declaring jar
    /// @param source the mechanism that declares it
    /// @param artifact the Maven coordinates declared for it, or `null`
    void addNestedJar(String path, JiJSource source, @Nullable MavenArtifact artifact);
}
