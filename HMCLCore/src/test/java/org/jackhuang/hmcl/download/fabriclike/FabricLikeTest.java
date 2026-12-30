// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download.fabriclike;

import org.jackhuang.hmcl.addon.RemoteAddon;
import org.jackhuang.hmcl.download.ComponentRemoteVersion;
import org.jackhuang.hmcl.download.DefaultCacheRepository;
import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.download.fabric.FabricInstallTask;
import org.jackhuang.hmcl.download.fabric.FabricRemoteVersion;
import org.jackhuang.hmcl.download.legacyfabric.LegacyFabricInstallTask;
import org.jackhuang.hmcl.download.legacyfabric.LegacyFabricRemoteVersion;
import org.jackhuang.hmcl.download.quilt.QuiltInstallTask;
import org.jackhuang.hmcl.download.quilt.QuiltRemoteVersion;
import org.jackhuang.hmcl.game.DefaultGameInstance;
import org.jackhuang.hmcl.game.DefaultGameRepository;
import org.jackhuang.hmcl.game.DefaultGameRepositoryLayout;
import org.jackhuang.hmcl.game.DefaultGameRepositorySnapshot;
import org.jackhuang.hmcl.game.GameComponentAnalyzer;
import org.jackhuang.hmcl.game.GameComponentType;
import org.jackhuang.hmcl.game.GameInstanceID;
import org.jackhuang.hmcl.game.GameInstanceManifest;
import org.jackhuang.hmcl.game.GameInstancePatch;
import org.jackhuang.hmcl.game.Library;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.versioning.GameVersionNumber;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;

/// Tests for shared Fabric-like loader and API version/install behavior.
@NotNullByDefault
public final class FabricLikeTest {

    /// Verifies [FabricAPILikeRemoteVersion#compareTo] ordering across component types, dates,
    /// `null` dates, and identical timestamps in a [TreeSet].
    @Test
    public void testApiRemoteVersionCompareTo() {
        Instant older = Instant.parse("2025-01-01T00:00:00Z");
        Instant newer = Instant.parse("2025-06-01T00:00:00Z");

        FabricAPILikeRemoteVersion fabricOlder = apiVersion(GameComponentType.FABRIC_API, "0.100.0", older, "fabric-api-0.100.0.jar");
        FabricAPILikeRemoteVersion fabricNewerA = apiVersion(GameComponentType.FABRIC_API, "0.101.0", newer, "fabric-api-0.101.0.jar");
        FabricAPILikeRemoteVersion fabricNewerB = apiVersion(GameComponentType.FABRIC_API, "0.102.0", newer, "fabric-api-0.102.0.jar");
        FabricAPILikeRemoteVersion fabricUnknownDate = apiVersion(GameComponentType.FABRIC_API, "0.103.0", null, "fabric-api-0.103.0.jar");
        FabricAPILikeRemoteVersion quiltApi = apiVersion(GameComponentType.QUILT_API, "7.0.0", newer, "qfapi-7.0.0.jar");
        FabricRemoteVersion fabricLoader = new FabricRemoteVersion(
                GameVersionNumber.asGameVersion("1.21.1"), "0.16.0", List.of("https://example.invalid/loader"));

        // Component type takes precedence and remains anti-symmetric across component classes.
        assertTrue(fabricNewerA.compareTo(quiltApi) < 0);
        assertTrue(quiltApi.compareTo(fabricNewerA) > 0);
        assertEquals(
                Integer.signum(fabricNewerA.compareTo(fabricLoader)),
                -Integer.signum(fabricLoader.compareTo(fabricNewerA)));

        // Newer dates come first, equal dates tie-break by version, and null dates come last.
        TreeSet<ComponentRemoteVersion> sorted = new TreeSet<>();
        sorted.add(fabricOlder);
        sorted.add(fabricNewerA);
        sorted.add(fabricNewerB);
        sorted.add(fabricUnknownDate);

        assertEquals(
                List.of(fabricNewerB, fabricNewerA, fabricOlder, fabricUnknownDate),
                List.copyOf(sorted));
        assertTrue(fabricOlder.compareTo(fabricUnknownDate) < 0);
        assertTrue(fabricUnknownDate.compareTo(fabricOlder) > 0);
    }

    /// Rejects invalid or escaping Modrinth filenames without throwing or writing files.
    @ParameterizedTest
    @ValueSource(strings = {"", ".", "..", "../escape.jar", "nested/mod.jar", "/abs/mod.jar"})
    public void testApiInstallTaskSkipsInvalidFilename(String filename, @TempDir Path tempDir) throws Exception {
        Path modsDir = tempDir.resolve("mods");
        Files.createDirectories(modsDir);
        FabricAPILikeRemoteVersion remote = apiVersion(
                GameComponentType.FABRIC_API,
                "0.100.0",
                Instant.parse("2025-01-01T00:00:00Z"),
                filename);

        FabricAPILikeInstallTask task = new FabricAPILikeInstallTask(remote, modsDir);
        assertNull(task.run());
        try (var modsEntries = Files.list(modsDir)) {
            assertEquals(0, modsEntries.count());
        }
        assertTrue(Files.notExists(tempDir.resolve("escape.jar")));
    }

    /// Verifies patch construction, Maven repository routing, and Quilt metadata deserialization
    /// without `stable` or `intermediary`.
    @Test
    public void testFabricLikePatchBuilding(@TempDir Path tempDir) {
        DefaultGameRepository repository = new DefaultGameRepository(tempDir.resolve("game")) {
            /// Creates a standard layout rooted at the temporary directory.
            @Override
            protected DefaultGameRepositoryLayout createLayout(Path baseDirectory) {
                return new DefaultGameRepositoryLayout(baseDirectory);
            }

            /// Not invoked by patch-building unit tests.
            @Override
            protected DefaultGameInstance createInstance(
                    DefaultGameRepositorySnapshot snapshot,
                    GameInstanceID id,
                    GameInstanceManifest manifest,
                    @Nullable Path manifestFile) {
                throw new UnsupportedOperationException();
            }
        };
        DefaultDependencyManager manager = new DefaultDependencyManager(
                repository,
                new DownloadProvider(),
                new DefaultCacheRepository(tempDir.resolve("cache")));
        GameInstanceManifest manifest = new GameInstanceManifest(new GameInstanceID("test"))
                .withMainClass(GameComponentAnalyzer.VANILLA_MAIN);
        GameVersionNumber mc = GameVersionNumber.asGameVersion("1.21.1");

        String quiltJsonWithoutIntermediary = """
                {
                  "loader": {
                    "separator": ".",
                    "build": 1,
                    "maven": "org.quiltmc:quilt-loader:0.26.4",
                    "version": "0.26.4"
                  },
                  "launcherMeta": {
                    "mainClass": {
                      "client": "org.quiltmc.loader.impl.launch.knot.KnotClient"
                    },
                    "libraries": {
                      "common": [],
                      "server": []
                    }
                  }
                }
                """;
        FabricLikeInstallTask.FabricInfo quiltInfo = Objects.requireNonNull(
                JsonUtils.GSON.fromJson(quiltJsonWithoutIntermediary, FabricLikeInstallTask.FabricInfo.class));
        assertNull(quiltInfo.intermediary());

        FabricLikeInstallTask quiltTask = new QuiltInstallTask(
                manager, manifest, new QuiltRemoteVersion(mc, "0.26.4", List.of("https://example.invalid/quilt")));
        GameInstancePatch quiltPatch = quiltTask.getPatch(quiltInfo, "0.26.4");
        assertEquals(GameComponentType.QUILT.getPatchId(), quiltPatch.id());
        assertEquals("org.quiltmc.loader.impl.launch.knot.KnotClient", quiltPatch.mainClass());
        assertEquals(1, quiltPatch.getLibraries().size());
        Library quiltLoaderLib = quiltPatch.getLibraries().get(0);
        assertEquals("https://maven.quiltmc.org/repository/release/", quiltLoaderLib.url());
        assertTrue(quiltTask.requiresVanillaMainClass());

        String legacyJson = """
                {
                  "loader": {
                    "separator": ".",
                    "build": 1,
                    "maven": "net.fabricmc:fabric-loader:0.16.0",
                    "version": "0.16.0",
                    "stable": true
                  },
                  "intermediary": {
                    "maven": "net.legacyfabric:intermediary:1.8.9",
                    "version": "1.8.9",
                    "stable": true
                  },
                  "launcherMeta": {
                    "mainClass": "net.fabricmc.loader.impl.launch.knot.KnotClient",
                    "libraries": {
                      "common": [],
                      "server": []
                    }
                  }
                }
                """;
        FabricLikeInstallTask.FabricInfo legacyInfo = Objects.requireNonNull(
                JsonUtils.GSON.fromJson(legacyJson, FabricLikeInstallTask.FabricInfo.class));
        FabricLikeInstallTask legacyTask = new LegacyFabricInstallTask(
                manager, manifest, new LegacyFabricRemoteVersion(mc, "0.16.0", List.of("https://example.invalid/lf")));
        GameInstancePatch legacyPatch = legacyTask.getPatch(legacyInfo, "0.16.0");
        assertEquals(GameComponentType.LEGACY_FABRIC.getPatchId(), legacyPatch.id());
        assertEquals(2, legacyPatch.getLibraries().size());
        assertEquals("https://maven.legacyfabric.net/", legacyPatch.getLibraries().get(0).url());
        assertEquals("https://maven.fabricmc.net/", legacyPatch.getLibraries().get(1).url());
        assertFalse(legacyTask.requiresVanillaMainClass());

        FabricLikeInstallTask fabricTask = new FabricInstallTask(
                manager, manifest, new FabricRemoteVersion(mc, "0.16.0", List.of("https://example.invalid/fabric")));
        assertTrue(fabricTask.requiresVanillaMainClass());
    }

    /// Creates a synthetic [FabricAPILikeRemoteVersion] for unit tests.
    private static FabricAPILikeRemoteVersion apiVersion(
            GameComponentType type,
            String version,
            @Nullable Instant datePublished,
            String filename) {
        RemoteAddon.File file = new RemoteAddon.File(Map.of(), "https://example.invalid/" + filename, filename);
        RemoteAddon.Version addonVersion = new RemoteAddon.Version(
                RemoteAddon.Source.MODRINTH,
                "ver-" + version,
                "proj",
                version,
                version,
                datePublished,
                RemoteAddon.VersionType.Release,
                file,
                List.of(),
                List.of("1.21.1"),
                List.of());
        return new FabricAPILikeRemoteVersion(
                type,
                GameVersionNumber.asGameVersion("1.21.1"),
                version,
                version,
                datePublished,
                addonVersion,
                List.of(file.url()));
    }
}
