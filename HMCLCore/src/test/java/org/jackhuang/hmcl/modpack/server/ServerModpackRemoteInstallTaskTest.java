// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.modpack.server;

import com.sun.net.httpserver.HttpServer;
import org.jackhuang.hmcl.download.CacheRepository;
import org.jackhuang.hmcl.download.ComponentRemoteVersion;
import org.jackhuang.hmcl.download.ComponentRemoteVersionList;
import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.game.DefaultGameInstance;
import org.jackhuang.hmcl.game.DefaultGameRepository;
import org.jackhuang.hmcl.game.DefaultGameRepositoryLayout;
import org.jackhuang.hmcl.game.DefaultGameRepositorySnapshot;
import org.jackhuang.hmcl.game.DownloadInfo;
import org.jackhuang.hmcl.game.DownloadType;
import org.jackhuang.hmcl.game.GameComponentAnalyzer;
import org.jackhuang.hmcl.game.GameComponentType;
import org.jackhuang.hmcl.game.GameInstanceID;
import org.jackhuang.hmcl.game.GameInstanceManifest;
import org.jackhuang.hmcl.game.GameInstancePatch;
import org.jackhuang.hmcl.modpack.ModpackConfiguration;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.versioning.GameVersionNumber;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/// Tests remote server modpack updates in [ServerModpackRemoteInstallTask].
@NotNullByDefault
public final class ServerModpackRemoteInstallTaskTest {

    /// Ensures updating from a remote manifest updates changed files, removes obsolete files,
    /// downloads new files, and preserves user-edited files.
    @Test
    public void updateReconcilesFilesAgainstPreviousConfiguration(@TempDir Path tempDirectory) throws Exception {
        String v1Hash = sha1("v1-content");
        String v2Hash = sha1("v2-content");
        String addedHash = sha1("new-mod");
        String removedHash = sha1("old-mod");

        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ServerModpackManifest v2Manifest = new ServerModpackManifest(
                    "pack-v2",
                    "author",
                    "2.0",
                    "",
                    baseUrl,
                    List.of(
                            new ModpackConfiguration.FileInformation("config/updated.txt", v2Hash),
                            new ModpackConfiguration.FileInformation("config/user-edited.txt", v2Hash),
                            new ModpackConfiguration.FileInformation("mods/added.jar", addedHash)),
                    List.of(new ServerModpackManifest.Addon(GameComponentType.GAME.getPatchId(), "1.20.1")));

            registerText(server, "/server-manifest.json", JsonUtils.GSON.toJson(v2Manifest));
            registerText(server, "/overrides/config/updated.txt", "v2-content");
            registerText(server, "/overrides/config/user-edited.txt", "v2-content");
            registerText(server, "/overrides/mods/added.jar", "new-mod");
            server.start();

            TestRepository repository = new TestRepository(tempDirectory.resolve("game"));
            DefaultDependencyManager manager = offlineGameManager(repository, tempDirectory);
            GameInstanceID id = new GameInstanceID("pack");
            repository.save(new GameInstanceManifest(id));
            Path root = repository.getLayout().getInstanceRoot(id);
            Files.createDirectories(root.resolve("config"));
            Files.createDirectories(root.resolve("mods"));
            Files.writeString(root.resolve("config/updated.txt"), "v1-content");
            Files.writeString(root.resolve("config/user-edited.txt"), "user-custom");
            Files.writeString(root.resolve("mods/removed.jar"), "old-mod");

            ServerModpackManifest v1Manifest = new ServerModpackManifest(
                    "pack",
                    "author",
                    "1.0",
                    "",
                    "http://old.invalid",
                    List.of(
                            new ModpackConfiguration.FileInformation("config/updated.txt", v1Hash),
                            new ModpackConfiguration.FileInformation("config/user-edited.txt", v1Hash),
                            new ModpackConfiguration.FileInformation("mods/removed.jar", removedHash)),
                    List.of(new ServerModpackManifest.Addon(GameComponentType.GAME.getPatchId(), "1.20.1")));
            Path configFile = repository.getLayout().getModpackConfigurationFile(id);
            JsonUtils.writeToJsonFile(configFile,
                    new ModpackConfiguration<>(v1Manifest, ServerModpackRemoteInstallTask.MODPACK_TYPE, "pack", "1.0", v1Manifest.getFiles()));

            DefaultGameInstance instance = repository.getInstance(id);
            new ServerModpackRemoteInstallTask(manager, v2Manifest, instance).run();

            assertEquals("v2-content", Files.readString(root.resolve("config/updated.txt")));
            assertFalse(Files.exists(root.resolve("mods/removed.jar")));
            assertEquals("new-mod", Files.readString(root.resolve("mods/added.jar")));
            assertEquals("user-custom", Files.readString(root.resolve("config/user-edited.txt")));

            ModpackConfiguration<ServerModpackManifest> updatedConfig = JsonUtils.fromNonNullJson(
                    Files.readString(configFile),
                    ModpackConfiguration.typeOf(ServerModpackManifest.class));
            assertEquals("pack-v2", updatedConfig.getName());
            assertEquals("2.0", updatedConfig.getVersion());
            assertEquals(baseUrl, updatedConfig.getManifest().getFileApi());
        } finally {
            server.stop(0);
        }
    }

    /// Ensures fresh install downloads all files and writes the manifest configuration.
    @Test
    public void installDownloadsFilesAndWritesConfiguration(@TempDir Path tempDirectory) throws Exception {
        String configHash = sha1("hello");
        String modHash = sha1("mod-bytes");

        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ServerModpackManifest manifest = new ServerModpackManifest(
                    "pack",
                    "author",
                    "1.0",
                    "",
                    baseUrl,
                    List.of(
                            new ModpackConfiguration.FileInformation("config/a.txt", configHash),
                            new ModpackConfiguration.FileInformation("mods/example.jar", modHash)),
                    List.of(new ServerModpackManifest.Addon(GameComponentType.GAME.getPatchId(), "1.20.1")));

            registerText(server, "/server-manifest.json", JsonUtils.GSON.toJson(manifest));
            registerText(server, "/overrides/config/a.txt", "hello");
            registerText(server, "/overrides/mods/example.jar", "mod-bytes");
            server.start();

            TestRepository repository = new TestRepository(tempDirectory.resolve("game"));
            DefaultDependencyManager manager = offlineGameManager(repository, tempDirectory);
            GameInstanceID id = new GameInstanceID("pack");

            new ServerModpackRemoteInstallTask(manager, manifest, id).run();

            Path root = repository.getLayout().getInstanceRoot(id);
            assertEquals("hello", Files.readString(root.resolve("config/a.txt")));
            assertEquals("mod-bytes", Files.readString(root.resolve("mods/example.jar")));

            ModpackConfiguration<ServerModpackManifest> savedConfig = JsonUtils.fromNonNullJson(
                    Files.readString(repository.getLayout().getModpackConfigurationFile(id)),
                    ModpackConfiguration.typeOf(ServerModpackManifest.class));
            assertEquals("pack", savedConfig.getName());
            assertEquals("1.0", savedConfig.getVersion());
            assertEquals(baseUrl, savedConfig.getManifest().getFileApi());
        } finally {
            server.stop(0);
        }
    }

    /// Computes the SHA-1 digest of UTF-8 text.
    private static String sha1(String content) {
        return DigestUtils.digestToString("SHA-1", content.getBytes(StandardCharsets.UTF_8));
    }

    /// Serves a UTF-8 response body for the supplied HTTP path.
    private static void registerText(HttpServer server, String path, String body) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        server.createContext(path, exchange -> {
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
    }

    /// Supplies a local game patch and cached client JAR for offline update tests.
    private static DefaultDependencyManager offlineGameManager(TestRepository repository, Path directory) throws IOException {
        CacheRepository cache = new CacheRepository(directory.resolve("cache"));
        Path jar = directory.resolve("client.jar");
        try (ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(jar))) {
            output.putNextEntry(new ZipEntry("version.json"));
            output.write("{\"id\":\"1.20.1\"}".getBytes(StandardCharsets.UTF_8));
            output.closeEntry();
        }
        String sha1 = DigestUtils.digestToString("SHA-1", jar);
        cache.cacheFile(jar, "SHA-1", sha1);
        var remote = new ComponentRemoteVersion(GameComponentType.GAME, GameVersionNumber.asGameVersion("1.20.1"),
                "1.20.1", null, ComponentRemoteVersion.Type.RELEASE, List.of()) {
            /// Supplies a patch that references the cached client JAR.
            @Override
            public Task<GameInstancePatch> getInstallTask(DefaultDependencyManager manager,
                                                          GameInstanceManifest manifest, Path modsDirectory) {
                return Task.completed(GameInstancePatch.fromManifest(
                        manifest.withMainClass(GameComponentAnalyzer.VANILLA_MAIN)
                                .withDownloads(Map.of(DownloadType.CLIENT,
                                        new DownloadInfo("https://example.invalid/client.jar", sha1))),
                        GameComponentType.GAME.getPatchId(), getSelfVersion(), GameInstancePatch.PRIORITY_MC));
            }
        };
        return new DefaultDependencyManager(repository, new DownloadProvider() {
            /// Returns only the local game version without touching the network.
            @Override
            public Task<ComponentRemoteVersionList<?>> getVersionsAsync(GameComponentType type,
                                                                        @Nullable GameVersionNumber gameVersion,
                                                                        boolean refresh) {
                return Task.completed(ComponentRemoteVersionList.of(type, new TreeSet<>(List.of(remote))));
            }
        }, cache);
    }

    /// Minimal repository implementation for offline server modpack update tests.
    @NotNullByDefault
    private static final class TestRepository extends DefaultGameRepository {
        /// Creates a test repository rooted at `baseDirectory`.
        private TestRepository(Path baseDirectory) {
            super(baseDirectory);
        }

        /// {@inheritDoc}
        @Override
        protected DefaultGameRepositoryLayout createLayout(Path baseDirectory) {
            return new DefaultGameRepositoryLayout(baseDirectory);
        }

        /// {@inheritDoc}
        @Override
        protected TestGameInstance createInstance(
                DefaultGameRepositorySnapshot snapshot,
                GameInstanceID id,
                GameInstanceManifest manifest,
                @Nullable Path manifestFile) {
            return new TestGameInstance(snapshot, id, manifest, manifestFile);
        }
    }

    /// Minimal snapshot-bound instance implementation for offline server modpack update tests.
    @NotNullByDefault
    private static final class TestGameInstance extends DefaultGameInstance {
        /// Creates a test instance.
        private TestGameInstance(
                DefaultGameRepositorySnapshot snapshot,
                GameInstanceID id,
                GameInstanceManifest manifest,
                @Nullable Path manifestFile) {
            super(snapshot, id, manifest, manifestFile);
        }

        /// Creates a test instance sharing the prior session metadata.
        private TestGameInstance(
                DefaultGameRepositorySnapshot snapshot,
                GameInstanceID id,
                GameInstanceManifest manifest,
                TestGameInstance shareSession) {
            super(snapshot, id, manifest, shareSession);
        }

        /// {@inheritDoc}
        @Override
        protected TestGameInstance withNewSnapshot(DefaultGameRepositorySnapshot newSnapshot) {
            return new TestGameInstance(newSnapshot, id, manifest, this);
        }

        /// {@inheritDoc}
        @Override
        protected TestGameInstance withManifest(
                DefaultGameRepositorySnapshot newSnapshot,
                GameInstanceManifest manifest) {
            return new TestGameInstance(newSnapshot, id, manifest, this);
        }

        /// Uses the layout's `modpack.cfg` path, matching `HMCLGameInstance`.
        @Override
        public Path getModpackConfigurationFile() {
            return getLayout().getModpackConfigurationFile(getId());
        }
    }
}
