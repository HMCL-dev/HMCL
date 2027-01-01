// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.modpack.server;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import org.jackhuang.hmcl.download.CacheRepository;
import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.game.DefaultGameInstance;
import org.jackhuang.hmcl.game.DefaultGameRepository;
import org.jackhuang.hmcl.game.DefaultGameRepositoryLayout;
import org.jackhuang.hmcl.game.DefaultGameRepositorySnapshot;
import org.jackhuang.hmcl.game.GameComponentType;
import org.jackhuang.hmcl.game.GameInstanceID;
import org.jackhuang.hmcl.game.GameInstanceManifest;
import org.jackhuang.hmcl.modpack.ModpackConfiguration;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/// Tests for [ServerModpackCompletionTask].
@NotNullByDefault
public final class ServerModpackCompletionTaskTest {

    /// Completing against a remote manifest should update the top-level version in `modpack.cfg`.
    @ParameterizedTest
    @CsvSource(value = {
            "1.0, 1.0.11",
            "1.0, 1.0",
            "NULL, 1.0.11",
            "1.0, ''",
            "1.0, NULL"
    }, nullValues = "NULL")
    public void testCompletionUpdatesTopLevelVersion(
            @Nullable String initialVersion,
            @Nullable String remoteVersion,
            @TempDir Path directory) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            String fileApi = "http://127.0.0.1:" + server.getAddress().getPort();
            List<ServerModpackManifest.Addon> addons = List.of(
                    new ServerModpackManifest.Addon(GameComponentType.GAME.getPatchId(), "1.20.1"));
            ServerModpackManifest remoteManifest = new ServerModpackManifest(
                    "remote-pack", "author", remoteVersion, "", fileApi, List.of(), addons);
            JsonObject manifestJson = JsonUtils.GSON.toJsonTree(remoteManifest).getAsJsonObject();
            if (remoteVersion == null) {
                manifestJson.add("version", JsonNull.INSTANCE);
            }
            byte[] manifestBytes = manifestJson.toString().getBytes(StandardCharsets.UTF_8);

            server.createContext("/server-manifest.json", exchange -> {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, manifestBytes.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(manifestBytes);
                }
            });
            server.start();

            TestRepository repository = new TestRepository(directory.resolve("game"));
            GameInstanceID id = new GameInstanceID("pack");
            repository.save(new GameInstanceManifest(id));
            DefaultGameInstance instance = repository.getInstance(id);

            ServerModpackManifest localManifest = new ServerModpackManifest(
                    "pack", "author", initialVersion, "", fileApi, List.of(), addons);
            Path configFile = instance.getModpackConfigurationFile();
            Files.createDirectories(configFile.getParent());
            JsonUtils.writeToJsonFile(configFile, new ModpackConfiguration<>(
                    localManifest,
                    ServerModpackRemoteInstallTask.MODPACK_TYPE,
                    "pack",
                    initialVersion,
                    List.of()));

            DefaultDependencyManager dependencyManager = createDependencyManager(repository);
            new ServerModpackCompletionTask(dependencyManager, instance).run();

            @Nullable ModpackConfiguration<ServerModpackManifest> updated = JsonUtils.fromJsonFile(
                    configFile, ModpackConfiguration.typeOf(ServerModpackManifest.class));
            assertNotNull(updated);
            assertEquals(ServerModpackRemoteInstallTask.MODPACK_TYPE, updated.getType());
            assertEquals("pack", updated.getName());
            assertEquals(remoteVersion, updated.getVersion());
            // JsonUtils omits null fields, and ServerModpackManifest() defaults missing version to "".
            assertEquals(remoteVersion == null ? "" : remoteVersion, updated.getManifest().getVersion());
        } finally {
            server.stop(0);
        }
    }

    /// Updating a tracked file and the manifest version should write both to disk.
    @Test
    public void testCompletionUpdatesFilesAndVersionTogether(@TempDir Path directory) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            String fileApi = "http://127.0.0.1:" + server.getAddress().getPort();
            byte[] oldBytes = "old-config".getBytes(StandardCharsets.UTF_8);
            byte[] newBytes = "new-config".getBytes(StandardCharsets.UTF_8);
            String oldHash = DigestUtils.digestToString("SHA-1", oldBytes);
            String newHash = DigestUtils.digestToString("SHA-1", newBytes);

            List<ServerModpackManifest.Addon> addons = List.of(
                    new ServerModpackManifest.Addon(GameComponentType.GAME.getPatchId(), "1.20.1"));
            ModpackConfiguration.FileInformation oldFile =
                    new ModpackConfiguration.FileInformation("config/test.txt", oldHash);
            ModpackConfiguration.FileInformation newFile =
                    new ModpackConfiguration.FileInformation("config/test.txt", newHash);
            ServerModpackManifest remoteManifest = new ServerModpackManifest(
                    "pack", "author", "1.0.11", "", fileApi, List.of(newFile), addons);
            byte[] manifestBytes = JsonUtils.GSON.toJson(remoteManifest).getBytes(StandardCharsets.UTF_8);

            server.createContext("/server-manifest.json", exchange -> {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, manifestBytes.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(manifestBytes);
                }
            });
            server.createContext("/overrides/config/test.txt", exchange -> {
                exchange.sendResponseHeaders(200, newBytes.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(newBytes);
                }
            });
            server.start();

            TestRepository repository = new TestRepository(directory.resolve("game"));
            GameInstanceID id = new GameInstanceID("pack");
            repository.save(new GameInstanceManifest(id));
            DefaultGameInstance instance = repository.getInstance(id);

            Path trackedFile = instance.getInstanceRoot().resolve("config/test.txt");
            Files.createDirectories(trackedFile.getParent());
            Files.write(trackedFile, oldBytes);

            ServerModpackManifest localManifest = new ServerModpackManifest(
                    "pack", "author", "1.0", "", fileApi, List.of(oldFile), addons);
            Path configFile = instance.getModpackConfigurationFile();
            Files.createDirectories(configFile.getParent());
            JsonUtils.writeToJsonFile(configFile, new ModpackConfiguration<>(
                    localManifest,
                    ServerModpackRemoteInstallTask.MODPACK_TYPE,
                    "pack",
                    "1.0",
                    List.of(oldFile)));

            DefaultDependencyManager dependencyManager = createDependencyManager(repository);
            new ServerModpackCompletionTask(dependencyManager, instance).run();

            assertEquals("new-config", Files.readString(trackedFile, StandardCharsets.UTF_8));
            @Nullable ModpackConfiguration<ServerModpackManifest> updated = JsonUtils.fromJsonFile(
                    configFile, ModpackConfiguration.typeOf(ServerModpackManifest.class));
            assertNotNull(updated);
            assertEquals("1.0.11", updated.getVersion());
            assertEquals("1.0.11", updated.getManifest().getVersion());
            assertEquals(1, updated.getOverrides().size());
            assertEquals(newHash, updated.getOverrides().get(0).getHash());
        } finally {
            server.stop(0);
        }
    }

    /// Creates a dependency manager with a cache inside the test repository directory.
    private static DefaultDependencyManager createDependencyManager(TestRepository repository) {
        CacheRepository cacheRepository = new CacheRepository(repository.getBaseDirectory().resolve("cache"));
        return new DefaultDependencyManager(repository, new TestDownloadProvider(cacheRepository), cacheRepository);
    }

    /// Download provider returning the test cache.
    @NotNullByDefault
    private static final class TestDownloadProvider extends DownloadProvider {

        /// Isolated cache repository.
        private final CacheRepository cacheRepository;

        /// Creates a provider for the given cache.
        private TestDownloadProvider(CacheRepository cacheRepository) {
            this.cacheRepository = cacheRepository;
        }

        /// {@inheritDoc}
        @Override
        public CacheRepository getCacheRepository() {
            return cacheRepository;
        }
    }

    /// Minimal repository for tests.
    @NotNullByDefault
    private static final class TestRepository extends DefaultGameRepository {

        /// Creates a repository at `baseDirectory`.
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
        protected DefaultGameInstance createInstance(
                DefaultGameRepositorySnapshot snapshot,
                GameInstanceID id,
                GameInstanceManifest manifest,
                @Nullable Path manifestFile) {
            return new TestGameInstance(snapshot, id, manifest, manifestFile);
        }

        /// {@inheritDoc}
        @Override
        protected boolean moveToTrash(Path directory) {
            return false;
        }
    }

    /// Minimal instance for tests.
    @NotNullByDefault
    private static final class TestGameInstance extends DefaultGameInstance {

        /// Creates an instance from stored metadata.
        private TestGameInstance(
                DefaultGameRepositorySnapshot snapshot,
                GameInstanceID id,
                GameInstanceManifest manifest,
                @Nullable Path manifestFile) {
            super(snapshot, id, manifest, manifestFile);
        }

        /// Creates an instance reusing session state from a previous snapshot.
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
    }
}
