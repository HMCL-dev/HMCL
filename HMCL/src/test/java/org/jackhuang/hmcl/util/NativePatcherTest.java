// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Verifies native library replacements bundled in `natives.json`.
@NotNullByDefault
final class NativePatcherTest {
    /// Mojang's LWJGL 3.4.3 native artifacts must be replaced on Linux ARM64.
    ///
    /// Minecraft 26.4.1 declares natives as `3.4.3-mojang` instead of plain
    /// `3.4.3`. Without a replacement entry for the Mojang coordinates, the
    /// x86_64 natives are kept and the game fails to load `liblwjgl.so`.
    @Test
    void mojangLwjglNativesAreReplacedOnLinuxArm64() throws IOException {
        @Nullable InputStream stream = NativePatcherTest.class.getResourceAsStream("/assets/natives.json");
        assertNotNull(stream);
        JsonObject linuxArm64;
        try (Reader reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
            linuxArm64 = JsonParser.parseReader(reader).getAsJsonObject().getAsJsonObject("linux-arm64");
        }
        assertNotNull(linuxArm64);

        for (String module : List.of(
                "lwjgl", "lwjgl-jemalloc", "lwjgl-openal", "lwjgl-opengl", "lwjgl-sdl",
                "lwjgl-shaderc", "lwjgl-spvc", "lwjgl-stb", "lwjgl-vma")) {
            String mojangKey = "org.lwjgl:" + module + ":3.4.3-mojang:natives-linux";
            String plainKey = "org.lwjgl:" + module + ":3.4.3:natives-linux";
            assertTrue(linuxArm64.has(mojangKey), mojangKey);
            assertEquals(linuxArm64.get(plainKey), linuxArm64.get(mojangKey), mojangKey);
            assertEquals("org.lwjgl:" + module + ":3.4.3:natives-linux-arm64",
                    linuxArm64.getAsJsonObject(mojangKey).get("name").getAsString(), mojangKey);
        }
    }
}
