// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.parse;

import org.jetbrains.annotations.NotNullByDefault;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.jar.Attributes;
import java.util.jar.Manifest;

/// Reads the `ContainedDeps` and `Embedded-Dependencies-Mod` attributes of `META-INF/MANIFEST.MF`.
///
/// Legacy Forge and Sinytra Connector declare embedded jars there instead of using JarJar.
@NotNullByDefault
public final class ManifestReader implements IJarMetadataReader {

    @Override
    public String entryPath() {
        return "META-INF/MANIFEST.MF";
    }

    @Override
    public void read(byte[] content, IJarMetadataSink sink) {
        Attributes attributes;
        try {
            attributes = new Manifest(new ByteArrayInputStream(content)).getMainAttributes();
        } catch (IOException e) {
            throw new IllegalArgumentException("Malformed manifest", e);
        }

        String containedDeps = attributes.getValue("ContainedDeps");
        if (containedDeps != null) {
            for (String path : containedDeps.trim().split("[\\s,]+")) {
                if (!path.isBlank())
                    sink.addNestedJar(path.trim(), JiJSource.MANIFEST);
            }
        }

        String embeddedDependenciesMod = attributes.getValue("Embedded-Dependencies-Mod");
        if (embeddedDependenciesMod != null && !embeddedDependenciesMod.isBlank())
            sink.addNestedJar(embeddedDependenciesMod.trim(), JiJSource.MANIFEST);
    }
}
