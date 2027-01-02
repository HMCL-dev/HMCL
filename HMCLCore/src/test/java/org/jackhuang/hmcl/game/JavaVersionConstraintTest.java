// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.game;

import org.jackhuang.hmcl.java.JavaInfo;
import org.jackhuang.hmcl.java.JavaRuntime;
import org.jackhuang.hmcl.util.platform.Architecture;
import org.jackhuang.hmcl.util.platform.NativePlatform;
import org.jackhuang.hmcl.util.platform.OperatingSystem;
import org.jackhuang.hmcl.util.platform.SystemInfo;
import org.jackhuang.hmcl.util.versioning.GameVersionNumber;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/// Tests manifest precedence over the legacy Linux Java ceiling.
@NotNullByDefault
public final class JavaVersionConstraintTest {
    /// The affected Minecraft version.
    private static final GameVersionNumber GAME = GameVersionNumber.asGameVersion("1.7.10");
    /// Synthetic Java 8 metadata; no executable is launched.
    private static final JavaRuntime JAVA_8 = new JavaRuntime(Path.of("java8"),
            new JavaInfo(NativePlatform.LINUX_X86_64, "1.8.0_402", "test"), false, true);
    /// Synthetic Java 25 metadata; no executable is launched.
    private static final JavaRuntime JAVA_25 = new JavaRuntime(Path.of("java25"),
            new JavaInfo(NativePlatform.LINUX_X86_64, "25", "test"), false, true);

    /// Modern manifest requirements suppress the ceiling for both discovery and explicit runtime validation.
    @Test
    public void testModernRequirementsTakePrecedence() {
        assumeTrue(SystemInfo.CURRENT_OS == OperatingSystem.LINUX && SystemInfo.SYSTEM_ARCH == Architecture.X86_64);
        for (int major : List.of(17, 25)) {
            GameInstanceManifest manifest = new GameInstanceManifest(new GameInstanceID("modern"))
                    .withJavaVersion(new GameJavaVersion("test", major));
            GameComponentAnalyzer analyzer = GameComponentAnalyzer.analyze(manifest, GAME);
            JavaRuntime runtime = new JavaRuntime(Path.of("java" + major),
                    new JavaInfo(NativePlatform.LINUX_X86_64, String.valueOf(major), "test"), false, true);

            assertFalse(JavaVersionConstraint.VANILLA_LINUX_JAVA_8.appliesToVersion(GAME, manifest, runtime, analyzer));
            assertFalse(JavaVersionConstraint.VANILLA_LINUX_JAVA_8.appliesToVersion(GAME, manifest, null, analyzer));
            assertTrue(JavaVersionConstraint.GAME_JSON.appliesToVersion(GAME, manifest, runtime, analyzer));
            assertFalse(JavaVersionConstraint.GAME_JSON.checkJava(GAME, manifest, JAVA_8, analyzer));
            assertTrue(JavaVersionConstraint.GAME_JSON.checkJava(GAME, manifest, runtime, analyzer));
        }
    }

    /// Missing metadata and Java 8 declarations retain the platform-specific ceiling.
    @Test
    public void testLegacyRequirementsRetainCeiling() {
        GameInstanceManifest manifest = new GameInstanceManifest(new GameInstanceID("legacy"));
        GameComponentAnalyzer analyzer = GameComponentAnalyzer.analyze(manifest, GAME);
        boolean affectedPlatform = SystemInfo.CURRENT_OS == OperatingSystem.LINUX && SystemInfo.SYSTEM_ARCH == Architecture.X86_64;
        for (int major : List.of(0, 8, -1)) {
            @Nullable GameInstanceManifest candidate = major == -1 ? null
                    : major == 0 ? manifest : manifest.withJavaVersion(GameJavaVersion.JAVA_8);
            assertEquals(affectedPlatform, JavaVersionConstraint.VANILLA_LINUX_JAVA_8.appliesToVersion(GAME, candidate, JAVA_25, analyzer));
            assertEquals(affectedPlatform, JavaVersionConstraint.VANILLA_LINUX_JAVA_8.appliesToVersion(GAME, candidate, null, analyzer));
        }
        assertTrue(JavaVersionConstraint.VANILLA_LINUX_JAVA_8.checkJava(GAME, manifest, JAVA_8, analyzer));
        assertFalse(JavaVersionConstraint.VANILLA_LINUX_JAVA_8.checkJava(GAME, manifest, JAVA_25, analyzer));
    }

    /// Newer games, other runtime architectures, and Cleanroom remain exempt.
    @Test
    public void testExistingExemptions() {
        assumeTrue(SystemInfo.CURRENT_OS == OperatingSystem.LINUX && SystemInfo.SYSTEM_ARCH == Architecture.X86_64);
        GameInstanceManifest manifest = new GameInstanceManifest(new GameInstanceID("legacy"));
        GameComponentAnalyzer analyzer = GameComponentAnalyzer.analyze(manifest, GAME);
        assertFalse(JavaVersionConstraint.VANILLA_LINUX_JAVA_8.appliesToVersion(
                GameVersionNumber.asGameVersion("1.13"), manifest, JAVA_25, analyzer));
        JavaRuntime armRuntime = new JavaRuntime(Path.of("java-arm"),
                new JavaInfo(NativePlatform.LINUX_ARM64, "25", "test"), false, true);
        assertFalse(JavaVersionConstraint.VANILLA_LINUX_JAVA_8.appliesToVersion(GAME, manifest, armRuntime, analyzer));
        GameInstanceManifest cleanroom = manifest.withLibraries(List.of(new Library("com.cleanroommc", "cleanroom", "0.3.0")));
        GameComponentAnalyzer cleanroomAnalyzer = GameComponentAnalyzer.analyze(cleanroom, GAME);
        assertTrue(cleanroomAnalyzer.has(GameComponentType.CLEANROOM));
        assertFalse(JavaVersionConstraint.VANILLA_LINUX_JAVA_8.appliesToVersion(GAME, cleanroom, JAVA_25, cleanroomAnalyzer));
    }

    /// Instances without a recognizable Minecraft version, such as custom JARs, still follow the declared Java version.
    @Test
    public void testDeclaredJavaVersionAppliesToUnknownGame() {
        GameVersionNumber unknown = GameVersionNumber.unknown();
        GameInstanceManifest manifest = new GameInstanceManifest(new GameInstanceID("custom"));
        GameInstanceManifest declared = manifest.withJavaVersion(GameJavaVersion.JAVA_17);
        GameComponentAnalyzer analyzer = GameComponentAnalyzer.analyze(declared, unknown);

        assertTrue(JavaVersionConstraint.GAME_JSON.appliesToVersion(unknown, declared, JAVA_8, analyzer));
        assertFalse(JavaVersionConstraint.GAME_JSON.checkJava(unknown, declared, JAVA_8, analyzer));
        assertTrue(JavaVersionConstraint.GAME_JSON.checkJava(unknown, declared, JAVA_25, analyzer));

        assertFalse(JavaVersionConstraint.GAME_JSON.appliesToVersion(unknown, manifest, JAVA_8, analyzer));
        assertFalse(JavaVersionConstraint.GAME_JSON.appliesToVersion(
                GameVersionNumber.asGameVersion("1.7.2"), declared, JAVA_8, analyzer));
    }
}
