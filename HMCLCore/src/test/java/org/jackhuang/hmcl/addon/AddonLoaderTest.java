// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon;

import org.jackhuang.hmcl.addon.mod.ModLoaderType;
import org.jackhuang.hmcl.addon.shader.ShaderLoaderType;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.*;

/// Verifies recognition of loader tags supplied by addon repositories.
@NotNullByDefault
final class AddonLoaderTest {

    /// Shader tags pass the CurseForge filter and retain their spelling when resolved.
    @ParameterizedTest
    @CsvSource({
            "OptiFine, OPTIFINE_IRIS",
            "IRIS, OPTIFINE_IRIS",
            "aperture, APERTURE"
    })
    void recognizesShaderLoaders(String name, ShaderLoaderType expected) {
        assertTrue(AddonLoader.mightBeLoader(name));
        assertEquals(new AddonLoader(name, expected), AddonLoader.of(name));
    }

    /// Mod aliases still resolve independently of shader aliases.
    @Test
    void recognizesModLoaders() {
        assertSame(ModLoaderType.LEGACY_FABRIC, AddonLoader.of("Legacy-Fabric").type());
    }

    /// An unrecognized name remains available for display without an inferred type.
    @Test
    void preservesUnknownLoaderName() {
        assertEquals(new AddonLoader("OtherLoader", null), AddonLoader.of("OtherLoader"));
    }
}
