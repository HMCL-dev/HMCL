// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.game;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Unmodifiable;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/// Tests which library declarations survive launch manifest normalization.
@NotNullByDefault
public final class LaunchManifestNormalizerTest {

    /// The OSHI dependency shipped with Minecraft 1.12.2.
    private static final Library LEGACY_OSHI = new Library("oshi-project", "oshi-core", "1.1");

    /// The shared interfaces in the split OSHI distribution.
    private static final Library OSHI_COMMON = new Library("com.github.oshi", "oshi-common", "7.3.2");

    /// The FFM backend for the same OSHI release.
    private static final Library OSHI_FFM = new Library("com.github.oshi", "oshi-core-ffm", "7.3.2");

    /// Returns the launch libraries for an independent instance containing the given declarations.
    private static @Unmodifiable List<Library> normalize(List<Library> libraries) {
        var manifest = new GameInstanceManifest(new GameInstanceID("instance")).withLibraries(libraries);
        return LaunchManifestNormalizer.repairForLaunch(manifest).getLibraries();
    }

    /// Recognizes the OSHI group change and both backends of the split distribution.
    @Test
    public void testOshiCoordinateMigration() {
        Library monolithic = new Library("com.github.oshi", "oshi-core", "6.11.0");
        assertEquals(List.of(monolithic), normalize(List.of(LEGACY_OSHI, monolithic)));

        Library core = new Library("com.github.oshi", "oshi-core", "6.12.0");
        Library common = new Library("com.github.oshi", "oshi-common", "6.12.0");
        assertEquals(List.of(core, common), normalize(List.of(LEGACY_OSHI, core, common)));

        assertEquals(List.of(OSHI_COMMON), normalize(List.of(LEGACY_OSHI, OSHI_COMMON)));
        Library unrelated = new Library("example", "oshi-core", "9");
        assertEquals(List.of(OSHI_FFM, unrelated, OSHI_COMMON),
                normalize(List.of(LEGACY_OSHI, OSHI_FFM, unrelated, OSHI_COMMON)));
        assertEquals(List.of(OSHI_COMMON, unrelated, OSHI_FFM),
                normalize(List.of(OSHI_COMMON, unrelated, OSHI_FFM, LEGACY_OSHI)));
        Library jna = new Library("com.github.oshi", "oshi-core", OSHI_COMMON.version());
        assertEquals(List.of(OSHI_FFM, jna, OSHI_COMMON), normalize(List.of(OSHI_FFM, LEGACY_OSHI, jna, OSHI_COMMON)));
    }

    /// Retains the legacy JAR when the current platform lacks a successor providing the shared API.
    @Test
    public void testKeepOshiWithoutApiProvider() {
        Library disabled = new Library(OSHI_COMMON.artifact(), null, null, null, null, null,
                List.of(new CompatibilityRule(CompatibilityRule.Action.DISALLOW, null)), null, null);
        Library oldCore = new Library("com.github.oshi", "oshi-core", "6.11.0");
        Library splitCore = new Library("com.github.oshi", "oshi-core", "6.12.0");
        assertEquals(List.of(LEGACY_OSHI, splitCore), normalize(List.of(LEGACY_OSHI, oldCore, splitCore)));
        for (var libraries : List.of(
                List.of(LEGACY_OSHI),
                List.of(LEGACY_OSHI, new Library("example", "oshi-core", "6.11.0")),
                List.of(LEGACY_OSHI, splitCore),
                List.of(LEGACY_OSHI, OSHI_FFM),
                List.of(LEGACY_OSHI, OSHI_FFM, disabled),
                List.of(LEGACY_OSHI, OSHI_FFM, OSHI_COMMON.setClassifier("sources")))) {
            assertEquals(libraries, normalize(libraries));
        }
    }

    /// Recognizes the JNA platform artifact rename only when the successor can replace the old version.
    @Test
    public void testJnaPlatformCoordinateMigration() {
        Library old = new Library("net.java.dev.jna", "platform", "3.4.0");
        Library successor = new Library("net.java.dev.jna", "jna-platform", "5.19.1");
        Library older = new Library("net.java.dev.jna", "jna-platform", "3.3.0");
        assertEquals(List.of(successor), normalize(List.of(old, successor)));
        assertEquals(List.of(successor), normalize(List.of(successor, old)));
        assertEquals(List.of(old, older), normalize(List.of(old, older)));
    }

    /// NeoForge drops OptiFine's LaunchWrapper tweaker while preserving NeoForge arguments.
    @Test
    public void testNeoForgeRemovesOptiFineLaunchWrapperTweaker() {
        var manifest = new GameInstanceManifest(new GameInstanceID("instance"))
                .withMainClass(GameComponentAnalyzer.NEO_FORGE_BOOTSTRAP_MAIN)
                .withLibraries(List.of(
                        new Library("net.neoforged.fancymodloader", "loader", "21.1.1"),
                        new Library("optifine", "OptiFine", "1.21.1_HD_U_I9")))
                .withArguments(new Arguments(
                        List.of(
                                new StringArgument("--tweakClass"),
                                new StringArgument("optifine.OptiFineTweaker"),
                                new StringArgument("--launchTarget"),
                                new StringArgument("forgeclient")),
                        null));

        var gameArguments = LaunchManifestNormalizer.repairForLaunch(manifest).arguments().game();
        assertEquals(List.of("--launchTarget", "forgeclient"),
                gameArguments.stream().map(Argument::toString).toList());
    }

    /// Resolves versions within each classifier and extension independently.
    @Test
    public void testClassifierAndExtensionHaveIndependentVersions() {
        Library main = new Library("example", "library", "1");
        Library oldTests = new Library("example", "library", "2", "tests");
        Library archive = new Library(new Artifact("example", "library", "3", null, "zip"));
        Library newTests = new Library("example", "library", "4", "tests");

        assertEquals(List.of(main, newTests, archive), normalize(List.of(main, oldTests, archive, newTests)));
    }

    /// Collapses equivalent version strings consistently regardless of declaration order.
    @Test
    public void testEquivalentVersionsCollapseBeforeHigherVersion() {
        Library shortVersion = new Library("example", "library", "1.0");
        Library paddedVersion = new Library("example", "library", "1.0.0");
        Library newer = new Library("example", "library", "2.0");

        assertEquals(List.of(newer), normalize(List.of(shortVersion, paddedVersion, newer)));
        assertEquals(List.of(newer), normalize(List.of(newer, shortVersion, paddedVersion)));
    }

    /// Deduplicates active declarations across distinct rule spellings without letting inactive entries win.
    @Test
    public void testActiveRulesDeduplicateAndInactiveDoNotOverride() {
        Library unruled = new Library("example", "library", "1.0");
        Library explicitlyAllowed = new Library(new Artifact("example", "library", "2.0"),
                null, null, null, null, null,
                List.of(new CompatibilityRule(CompatibilityRule.Action.ALLOW, null)), null, null);
        Library disabledNewer = new Library(new Artifact("example", "library", "3.0"),
                null, null, null, null, null,
                List.of(new CompatibilityRule(CompatibilityRule.Action.DISALLOW, null)), null, null);

        assertEquals(List.of(explicitlyAllowed, disabledNewer),
                normalize(List.of(unruled, explicitlyAllowed, disabledNewer)));
    }

    /// Prefers declarations with download and integrity metadata over bare URL-only duplicates.
    @Test
    public void testPrefersRicherDownloadMetadataForEqualVersion() {
        Artifact artifact = new Artifact("example", "library", "1.0");
        Library urlOnly = new Library(artifact,
                "https://very-long-mirror-hostname.example.com/repository/maven-public/extra/path/",
                null);
        Library withDownload = new Library(artifact, null, new LibrariesDownloadInfo(
                new LibraryDownloadInfo("example/library/1.0/library-1.0.jar",
                        "https://example.com/lib.jar",
                        "0123456789abcdef0123456789abcdef01234567",
                        128)));

        @Unmodifiable List<Library> result = normalize(List.of(urlOnly, withDownload));
        assertEquals(1, result.size());
        assertEquals(withDownload.downloads(), result.get(0).downloads());
    }

    /// Drops active LWJGL 2 artifacts (including platform natives) when LWJGL 3 is active.
    @Test
    public void testLwjgl3SupersedesLwjgl2() {
        Library lwjgl2 = new Library("org.lwjgl.lwjgl", "lwjgl", "2.9.4-nightly-20150209");
        Library lwjgl2Util = new Library("org.lwjgl.lwjgl", "lwjgl_util", "2.9.4-nightly-20150209");
        Library lwjgl2Natives = new Library(
                new Artifact("org.lwjgl.lwjgl", "lwjgl-platform", "2.9.4-nightly-20150209"),
                null, null, null, null,
                Map.of("linux", "natives-linux", "windows", "natives-windows", "osx", "natives-osx"),
                null, null, null);
        Library inactiveLwjgl2 = new Library(
                new Artifact("org.lwjgl.lwjgl", "lwjgl", "2.9.2-nightly-20140822"),
                null, null, null, null, null,
                List.of(new CompatibilityRule(CompatibilityRule.Action.DISALLOW, null)),
                null, null);

        Library lwjgl3 = new Library("org.lwjgl", "lwjgl", "3.3.3");
        Library lwjgl3OpenGl = new Library("org.lwjgl", "lwjgl-opengl", "3.3.3");
        Library lwjgl3NativesOnly = new Library("org.lwjgl", "lwjgl", "3.3.3", "natives-linux");
        Library disabledLwjgl3 = new Library(
                lwjgl3.artifact(), null, null, null, null, null,
                List.of(new CompatibilityRule(CompatibilityRule.Action.DISALLOW, null)),
                null, null);

        assertEquals(
                List.of(inactiveLwjgl2, lwjgl3, lwjgl3OpenGl),
                normalize(List.of(lwjgl2, lwjgl2Util, lwjgl2Natives, inactiveLwjgl2, lwjgl3, lwjgl3OpenGl)));
        assertEquals(
                List.of(lwjgl3, lwjgl3OpenGl),
                normalize(List.of(lwjgl3, lwjgl2, lwjgl3OpenGl, lwjgl2Util, lwjgl2Natives)));

        // Without an active LWJGL 3 plain JAR, LWJGL 2 must remain intact.
        for (var libraries : List.of(
                List.of(lwjgl2, lwjgl2Util, lwjgl2Natives, disabledLwjgl3),
                List.of(lwjgl2, lwjgl2Util, lwjgl2Natives, lwjgl3NativesOnly))) {
            assertEquals(libraries, normalize(libraries));
        }
    }

    /// Drops `icu4j-core-mojang` when a newer or equal `icu4j` JAR is active.
    @Test
    public void testIcu4jSupersedesMojangCore() {
        Library legacy = new Library("com.ibm.icu", "icu4j-core-mojang", "51.2");
        Library successor = new Library("com.ibm.icu", "icu4j", "76.1");
        Library older = new Library("com.ibm.icu", "icu4j", "50.1");

        assertEquals(List.of(successor), normalize(List.of(legacy, successor)));
        assertEquals(List.of(successor), normalize(List.of(successor, legacy)));
        assertEquals(List.of(legacy, older), normalize(List.of(legacy, older)));
    }
}
