// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.game;

import org.jackhuang.hmcl.download.DefaultCacheRepository;
import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.DefaultGameBuilder;
import org.jackhuang.hmcl.download.forge.ForgeNewInstallTask;
import org.jackhuang.hmcl.download.game.GameDownloadTask;
import org.jackhuang.hmcl.download.game.GameVerificationFixTask;
import org.jackhuang.hmcl.modpack.Modpack;
import org.jackhuang.hmcl.modpack.ModpackConfiguration;
import org.jackhuang.hmcl.modpack.ModpackConfiguration.FileInformation;
import org.jackhuang.hmcl.modpack.ModpackExportInfo;
import org.jackhuang.hmcl.modpack.ModpackUpdateTask;
import org.jackhuang.hmcl.modpack.curse.CurseCompletionTask;
import org.jackhuang.hmcl.modpack.mcbbs.McbbsModpackCompletionTask;
import org.jackhuang.hmcl.modpack.mcbbs.McbbsModpackExportTask;
import org.jackhuang.hmcl.modpack.modrinth.ModrinthCompletionTask;
import org.jackhuang.hmcl.modpack.modrinth.ModrinthModpackExportTask;
import org.jackhuang.hmcl.modpack.multimc.MultiMCInstanceConfiguration;
import org.jackhuang.hmcl.modpack.multimc.MultiMCModpackInstallTask;
import org.jackhuang.hmcl.modpack.server.ServerModpackCompletionTask;
import org.jackhuang.hmcl.modpack.server.ServerModpackExportTask;
import org.jackhuang.hmcl.modpack.server.ServerModpackLocalInstallTask;
import org.jackhuang.hmcl.modpack.server.ServerModpackManifest;
import org.jackhuang.hmcl.task.DownloadException;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.task.TaskListener;
import org.jackhuang.hmcl.task.TaskStage;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.versioning.GameVersionNumber;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests snapshot-bound behavior of [DefaultGameInstance].
@NotNullByDefault
public final class DefaultGameInstanceTest {

    /// Launch repair for ModLauncher adds support metadata without materializing bundled files.
    @Test
    public void testModLauncherLaunchRepairDoesNotWriteBundledLibraries(@TempDir Path tempDirectory) {
        TestRepository repository = new TestRepository(tempDirectory.resolve("game"));
        GameInstanceID instanceId = new GameInstanceID("instance");
        GameInstanceManifest manifest = new GameInstanceManifest(instanceId)
                .withMainClass(GameComponentAnalyzer.MOD_LAUNCHER_MAIN)
                .withLibraries(List.of(
                        new Library(new Artifact("net.minecraftforge", "forge", "1.0")),
                        new Library(new Artifact("optifine", "OptiFine", "1.0"))));
        TestGameInstance instance = repository.publish(instanceId, manifest);
        GameInstanceManifest launchManifest = instance.getResolvedManifest();
        assertTrue(launchManifest.getLibraries().stream()
                .noneMatch(library -> library.is(
                        "org.jackhuang.hmcl", "transformer-discovery-service")));

        GameInstanceManifest repaired = LaunchManifestNormalizer.repairForLaunch(launchManifest);
        Library transformerService = repaired.getLibraries().stream()
                .filter(library -> library.is(
                        "org.jackhuang.hmcl", "transformer-discovery-service"))
                .findAny()
                .orElseThrow();
        Path transformerFile = repository.getLayout().getLibraryFile(instanceId, transformerService);

        assertFalse(Files.exists(transformerFile));
        assertEquals(repaired, LaunchManifestNormalizer.repairForLaunch(repaired));
    }

    /// Loader libraries precede vanilla libraries while preserving their declared order.
    @Test
    public void testPatchLibraryOrder(@TempDir Path tempDirectory) {
        Library vanilla = new Library("oshi-project", "oshi-core", "1.1");
        Library ffm = new Library("com.github.oshi", "oshi-core-ffm", "7.3.2");
        Library common = new Library("com.github.oshi", "oshi-common", "7.3.2");
        GameInstancePatch game = new GameInstancePatch("game", "1.12.2", GameInstancePatch.PRIORITY_MC,
                null, null, List.of(vanilla));
        GameInstancePatch loader = new GameInstancePatch("cleanroom", "0.6.13-alpha", GameInstancePatch.PRIORITY_LOADER,
                null, null, List.of(ffm, common));
        GameInstanceManifest manifest = new GameInstanceManifest(new GameInstanceID("instance"));
        @Unmodifiable List<Library> expected = List.of(ffm, common, vanilla);

        TestRepository repository = new TestRepository(tempDirectory);
        GameInstanceManifest resolved = repository.getSnapshot().resolve(manifest.withPatches(List.of(loader, game)));
        assertEquals(expected, resolved.getLibraries());
        assertEquals(expected, manifest.withPatches(List.of(game, loader)).reconstructByPatches().getLibraries());
    }

    /// Repairs a missing patch-installed OptiFine library using the patch's self version.
    @Test
    public void testPatchCompletionUsesStoredOptiFineVersion(@TempDir Path tempDirectory) throws IOException {
        TestRepository repository = new TestRepository(tempDirectory.resolve("game"));
        DefaultCacheRepository cacheRepository = new DefaultCacheRepository(tempDirectory.resolve("cache"));
        CapturingDependencyManager dependencyManager = new CapturingDependencyManager(repository, cacheRepository);
        GameInstanceID instanceId = new GameInstanceID("instance");
        String gameVersion = "1.21.1";
        String optiFineVersion = "HD_U_I9";
        GameInstancePatch gamePatch = new GameInstancePatch(
                GameComponentType.GAME.getPatchId(),
                gameVersion,
                GameInstancePatch.PRIORITY_MC,
                null,
                GameComponentAnalyzer.VANILLA_MAIN,
                List.of());
        GameInstancePatch optiFinePatch = new GameInstancePatch(
                GameComponentType.OPTIFINE.getPatchId(),
                optiFineVersion,
                GameInstancePatch.PRIORITY_LOADER,
                null,
                null,
                List.of(new Library("optifine", "OptiFine", gameVersion + "_" + optiFineVersion)));
        GameInstanceManifest storedManifest = new GameInstanceManifest(instanceId)
                .withRoot(true)
                .withPatches(List.of(gamePatch, optiFinePatch))
                .reconstructByPatches();
        writeVersionJar(repository.getLayout().getInstanceJarFile(instanceId), gameVersion);
        TestGameInstance instance = repository.publish(instanceId, storedManifest);

        Task<?> repair = dependencyManager.checkPatchCompletionAsync(
                instance,
                LaunchManifestNormalizer.repairForLaunch(instance.getResolvedManifest()),
                true);

        assertTrue(repair.test());
        assertEquals(gameVersion, dependencyManager.requestedGameVersion);
        assertEquals(optiFineVersion, dependencyManager.requestedComponentVersion);
    }

    /// Saving a manifest preserves its root flag and pending patches without baking in normalization.
    @Test
    public void testSavePreservesManifestPatchStructure(@TempDir Path tempDirectory) throws Exception {
        TestRepository repository = new TestRepository(tempDirectory);
        GameInstanceID instanceId = new GameInstanceID("instance");
        List<GameInstancePatch> patches = List.of(new GameInstancePatch(
                "loader",
                null,
                0,
                null,
                null,
                List.of(new Library(new Artifact("example", "library", "1.0")))));
        GameInstanceManifest manifest = new GameInstanceManifest(instanceId)
                .withRoot(true)
                .withPatches(patches);

        repository.saveAsync(manifest).run();

        GameInstanceManifest savedManifest = repository.getInstance(instanceId).getManifest();
        assertTrue(savedManifest.isRoot());
        assertEquals(patches, savedManifest.getPatches());
        assertTrue(savedManifest.getLibraries().isEmpty());
    }

    /// Asset and modpack paths are resolved directly from the owning instance.
    @Test
    public void testInstanceOwnsAssetAndModpackPaths(@TempDir Path tempDirectory) throws IOException {
        TestRepository repository = new TestRepository(tempDirectory);
        GameInstanceID instanceId = new GameInstanceID("instance");
        TestGameInstance instance = repository.publish(instanceId, new GameInstanceManifest(instanceId));
        String assetId = "legacy";
        String assetName = "icons/minecraft.icns";
        String assetHash = "abcdef0123456789";
        Path indexFile = repository.getLayout().getAssetIndexFile(assetId);
        Files.createDirectories(indexFile.getParent());
        Files.writeString(indexFile, """
                {
                  "objects": {
                    "%s": {
                      "hash": "%s",
                      "size": 1
                    }
                  }
                }
                """.formatted(assetName, assetHash));

        AssetIndex index = instance.getAssetIndex(assetId);
        assertEquals(assetHash, index.getObjects().get(assetName).hash());
        assertEquals(
                Optional.of(repository.getLayout().getAssetObject(index.getObjects().get(assetName))),
                instance.getAssetObject(assetId, assetName));
        assertEquals(Optional.empty(), instance.getAssetObject(assetId, "missing"));
        assertEquals(repository.getLayout().getAssetDirectory(), instance.getActualAssetDirectory(assetId));
        assertEquals(instance.getInstanceRoot().resolve("modpack.json"), instance.getModpackConfigurationFile());
    }

    /// The selected primary jar follows the resolved manifest's `jar` field.
    @Test
    public void testPrimaryJarUsesResolvedJarField(@TempDir Path tempDirectory) {
        TestRepository repository = new TestRepository(tempDirectory);
        GameInstanceID instanceId = new GameInstanceID("instance");
        GameInstanceID jarId = new GameInstanceID("shared-jar");
        TestGameInstance instance = repository.publish(instanceId,
                new GameInstanceManifest(instanceId).withJar(jarId));

        assertEquals(repository.getLayout().getInstanceJarFile(jarId), instance.getInstanceJarFile());
    }

    /// Snapshot copies never reuse addon managers; only the version cache is shared for the same manifest.
    @Test
    public void testSnapshotCopyDoesNotShareAddonManagers(@TempDir Path tempDirectory) throws IOException {
        TestRepository repository = new TestRepository(tempDirectory);
        GameInstanceID instanceId = new GameInstanceID("instance");
        GameInstanceID oldJarId = new GameInstanceID("old-jar");
        GameInstanceID newJarId = new GameInstanceID("new-jar");
        writeVersionJar(repository.getLayout().getInstanceJarFile(oldJarId), "1.20.1");
        writeVersionJar(repository.getLayout().getInstanceJarFile(newJarId), "1.21.1");

        GameInstanceManifest oldManifest = new GameInstanceManifest(instanceId).withJar(oldJarId);
        TestGameInstance original = repository.publish(instanceId, oldManifest);
        assertEquals(GameVersionNumber.asGameVersion("1.20.1"), original.getVersion());
        var originalModManager = original.getModManager();
        var originalResourcePackManager = original.getResourcePackManager();

        TestGameInstance sameManifestCopy = original.withNewSnapshot(repository.newSnapshot());
        assertSame(original.cachedVersion(), sameManifestCopy.cachedVersion());
        assertNotSame(originalModManager, sameManifestCopy.getModManager());
        assertNotSame(originalResourcePackManager, sameManifestCopy.getResourcePackManager());

        GameInstanceManifest newManifest = oldManifest.withJar(newJarId);
        TestGameInstance updated = original.withManifest(repository.newSnapshot(), newManifest);
        assertNull(updated.cachedVersion());
        assertNotSame(originalModManager, updated.getModManager());
        assertNotSame(originalResourcePackManager, updated.getResourcePackManager());
        assertEquals(GameVersionNumber.asGameVersion("1.21.1"), updated.getVersion());
    }

    /// A cached game download can be materialized at an explicit destination.
    @Test
    public void testGameDownloadMaterializesExplicitDestination(@TempDir Path tempDirectory)
            throws Exception {
        TestRepository repository = new TestRepository(tempDirectory.resolve("game"));
        DefaultCacheRepository cacheRepository =
                new DefaultCacheRepository(tempDirectory.resolve("cache"));
        DefaultDependencyManager dependencyManager = new DefaultDependencyManager(
                repository,
                new TestDownloadProvider(cacheRepository),
                cacheRepository);
        Path source = tempDirectory.resolve("client.jar");
        Files.writeString(source, "client");
        String sha1 = DigestUtils.digestToString("SHA-1", source);
        Path cached = cacheRepository.cacheFile(source, "SHA-1", sha1);
        GameInstanceManifest manifest = new GameInstanceManifest(new GameInstanceID("instance"))
                .withDownloads(Map.of(
                        DownloadType.CLIENT,
                        new DownloadInfo("https://example.invalid/client.jar", sha1)));
        Path destination = tempDirectory.resolve("fixed.jar");

        var task = new GameDownloadTask(dependencyManager, manifest)
                .thenAcceptAsync(cachedJar -> Files.copy(cachedJar, destination));

        assertTrue(task.test());
        assertEquals("client", Files.readString(destination));
        assertEquals("client", Files.readString(cached));
    }

    /// A game download returns the content-addressed cache file without a version-named copy.
    @Test
    public void testGameDownloadReturnsContentAddressedCacheFile(@TempDir Path tempDirectory)
            throws Exception {
        TestRepository repository = new TestRepository(tempDirectory.resolve("game"));
        Path cacheDirectory = tempDirectory.resolve("cache");
        DefaultCacheRepository cacheRepository = new DefaultCacheRepository(cacheDirectory);
        DefaultDependencyManager dependencyManager = new DefaultDependencyManager(
                repository,
                new TestDownloadProvider(cacheRepository),
                cacheRepository);
        Path source = tempDirectory.resolve("client.jar");
        Files.writeString(source, "client");
        String sha1 = DigestUtils.digestToString("SHA-1", source);
        Path cached = cacheRepository.cacheFile(source, "SHA-1", sha1);
        GameInstanceManifest manifest = new GameInstanceManifest(new GameInstanceID("instance"))
                .withDownloads(Map.of(
                        DownloadType.CLIENT,
                        new DownloadInfo("https://example.invalid/client.jar", sha1)));

        GameDownloadTask task = new GameDownloadTask(dependencyManager, manifest);

        assertTrue(task.test());
        assertEquals(cached, task.resultNow());
        assertFalse(Files.exists(cacheDirectory.resolve("jars")));
        assertFalse(cached.startsWith(repository.getLayout().getInstanceRoot(manifest.id())));
    }

    /// Keeps the detached client JAR path distinct from the Minecraft version processor variable.
    @Test
    public void testForgeProcessorSeparatesMinecraftJarAndVersion(@TempDir Path tempDirectory)
            throws IOException {
        Path versionMarker = tempDirectory.resolve("minecraft-version");
        Files.writeString(versionMarker, "version");
        String markerSha1 = DigestUtils.digestToString("SHA-1", versionMarker);

        Path minecraftJar = tempDirectory.resolve("cache/client.jar");
        Files.createDirectories(minecraftJar.getParent());
        Files.writeString(minecraftJar, "client");

        Path installer = tempDirectory.resolve("forge-installer.jar");
        writeForgeProcessorFixture(
                installer,
                versionMarker.toAbsolutePath().normalize().toString(),
                "{MINECRAFT_VERSION}",
                markerSha1);

        TestRepository repository = new TestRepository(tempDirectory.resolve("game"));
        DefaultCacheRepository cacheRepository = new DefaultCacheRepository(tempDirectory.resolve("download-cache"));
        DefaultDependencyManager dependencyManager = new DefaultDependencyManager(
                repository,
                new TestDownloadProvider(cacheRepository),
                cacheRepository);
        ForgeNewInstallTask task = new ForgeNewInstallTask(
                dependencyManager,
                new GameInstanceManifest(new GameInstanceID("instance")),
                minecraftJar,
                "forge-test",
                installer);

        assertTrue(task.test(), () -> String.valueOf(task.exceptionNowOrNull()));
        assertTrue(Files.isRegularFile(minecraftJar));
    }

    /// Prevents processor output handling from deleting the source Minecraft JAR.
    @Test
    public void testForgeProcessorUsesDisposableMinecraftJar(@TempDir Path tempDirectory)
            throws IOException {
        Path minecraftJar = tempDirectory.resolve("cache/client.jar");
        Files.createDirectories(minecraftJar.getParent());
        Files.writeString(minecraftJar, "client");

        Path installer = tempDirectory.resolve("forge-installer.jar");
        writeForgeProcessorFixture(
                installer,
                "1.20.1",
                "{MINECRAFT_JAR}",
                "0000000000000000000000000000000000000000");

        TestRepository repository = new TestRepository(tempDirectory.resolve("game"));
        DefaultCacheRepository cacheRepository = new DefaultCacheRepository(tempDirectory.resolve("download-cache"));
        DefaultDependencyManager dependencyManager = new DefaultDependencyManager(
                repository,
                new TestDownloadProvider(cacheRepository),
                cacheRepository);
        ForgeNewInstallTask task = new ForgeNewInstallTask(
                dependencyManager,
                new GameInstanceManifest(new GameInstanceID("instance")),
                minecraftJar,
                "forge-test",
                installer);

        assertFalse(task.test());
        assertEquals("client", Files.readString(minecraftJar));
    }

    /// Legacy verification fixes the captured instance jar rather than a newer same-id snapshot.
    @Test
    public void testVerificationFixKeepsCapturedInstance(@TempDir Path tempDirectory) throws Exception {
        TestRepository repository = new TestRepository(tempDirectory);
        GameInstanceID instanceId = new GameInstanceID("instance");
        GameInstanceManifest manifest = new GameInstanceManifest(instanceId).withLibraries(List.of(
                new Library(new Artifact("net.minecraftforge", "forge", "1.5.2-7.8.1.738"))));

        TestGameInstance captured = repository.publish(
                instanceId,
                manifest,
                tempDirectory.resolve("versions/instance/captured.json"));
        writeSignedJar(captured.getInstanceJarFile());

        TestGameInstance current = repository.publish(
                instanceId,
                manifest,
                tempDirectory.resolve("versions/instance/current.json"));
        writeSignedJar(current.getInstanceJarFile());

        new GameVerificationFixTask(captured, GameVersionNumber.asGameVersion("1.5.2"), manifest).run();

        assertFalse(hasZipEntry(captured.getInstanceJarFile(), "META-INF/MOJANG_C.DSA"));
        assertFalse(hasZipEntry(captured.getInstanceJarFile(), "META-INF/MOJANG_C.SF"));
        assertTrue(hasZipEntry(current.getInstanceJarFile(), "META-INF/MOJANG_C.DSA"));
        assertTrue(hasZipEntry(current.getInstanceJarFile(), "META-INF/MOJANG_C.SF"));
    }

    /// Dependency managers and modpack completion tasks reject cross-repository instances.
    @Test
    public void testDependencyManagerValidatesInstanceRepository(@TempDir Path tempDirectory) {
        TestRepository instanceRepository = new TestRepository(tempDirectory.resolve("instance"));
        TestRepository managerRepository = new TestRepository(tempDirectory.resolve("manager"));
        TestGameInstance instance = instanceRepository.publish(
                new GameInstanceID("instance"),
                new GameInstanceManifest(new GameInstanceID("instance")));
        DefaultCacheRepository cacheRepository = new DefaultCacheRepository(tempDirectory.resolve("cache"));
        DefaultDependencyManager dependencyManager = new DefaultDependencyManager(
                managerRepository,
                new TestDownloadProvider(cacheRepository),
                cacheRepository);

        assertThrows(IllegalArgumentException.class, () -> dependencyManager.validateGameInstance(instance));
        assertThrows(IllegalArgumentException.class, () -> dependencyManager.newGameBuilder(instance));
        assertThrows(IllegalArgumentException.class, () -> new CurseCompletionTask(dependencyManager, instance));
        assertThrows(IllegalArgumentException.class, () -> new McbbsModpackCompletionTask(dependencyManager, instance));
        assertThrows(IllegalArgumentException.class, () -> new ModrinthCompletionTask(dependencyManager, instance));
        assertThrows(IllegalArgumentException.class, () -> new ServerModpackCompletionTask(dependencyManager, instance));
    }

    /// A new-install builder rejects an id that is already present when its draft opens.
    @Test
    public void testGameBuilderRejectsNewInstallationOverExistingInstance(@TempDir Path tempDirectory)
            throws IOException {
        TestRepository repository = new TestRepository(tempDirectory.resolve("game"));
        GameInstanceID instanceId = new GameInstanceID("instance");
        repository.publish(instanceId, new GameInstanceManifest(instanceId));
        DefaultCacheRepository cacheRepository = new DefaultCacheRepository(tempDirectory.resolve("cache"));
        DefaultDependencyManager dependencyManager = new DefaultDependencyManager(
                repository,
                new TestDownloadProvider(cacheRepository),
                cacheRepository);

        IllegalStateException exception = assertThrows(
                IllegalStateException.class,
                () -> dependencyManager.newGameBuilder(instanceId));

        assertEquals("Game instance already exists: instance", exception.getMessage());
        try (DefaultGameRepositoryDraft draft = repository.openDraft()) {
            assertTrue(draft.isOpen());
        }
    }

    /// An update builder rejects a target that disappeared before construction.
    @Test
    public void testGameBuilderRejectsMissingUpdateTarget(@TempDir Path tempDirectory)
            throws IOException {
        TestRepository repository = new TestRepository(tempDirectory.resolve("game"));
        GameInstanceID instanceId = new GameInstanceID("instance");
        TestGameInstance instance = repository.publish(
                instanceId,
                new GameInstanceManifest(instanceId));
        DefaultCacheRepository cacheRepository = new DefaultCacheRepository(tempDirectory.resolve("cache"));
        DefaultDependencyManager dependencyManager = new DefaultDependencyManager(
                repository,
                new TestDownloadProvider(cacheRepository),
                cacheRepository);
        repository.publishEmpty();

        IllegalStateException exception = assertThrows(
                IllegalStateException.class,
                () -> dependencyManager.newGameBuilder(instance));

        assertEquals("Game instance no longer exists: instance", exception.getMessage());
        try (DefaultGameRepositoryDraft draft = repository.openDraft()) {
            assertTrue(draft.isOpen());
        }
    }

    /// An update builder rejects a snapshot-bound instance replaced under the same id.
    @Test
    public void testGameBuilderRejectsChangedUpdateTarget(@TempDir Path tempDirectory)
            throws IOException {
        TestRepository repository = new TestRepository(tempDirectory.resolve("game"));
        GameInstanceID instanceId = new GameInstanceID("instance");
        TestGameInstance instance = repository.publish(
                instanceId,
                new GameInstanceManifest(instanceId));
        repository.publish(instanceId, new GameInstanceManifest(instanceId));
        DefaultCacheRepository cacheRepository = new DefaultCacheRepository(tempDirectory.resolve("cache"));
        DefaultDependencyManager dependencyManager = new DefaultDependencyManager(
                repository,
                new TestDownloadProvider(cacheRepository),
                cacheRepository);

        IllegalStateException exception = assertThrows(
                IllegalStateException.class,
                () -> dependencyManager.newGameBuilder(instance));

        assertEquals("Game instance has changed: instance", exception.getMessage());
        try (DefaultGameRepositoryDraft draft = repository.openDraft()) {
            assertTrue(draft.isOpen());
        }
    }

    /// Closing an unused builder releases its exclusive draft and prevents further configuration.
    @Test
    public void testGameBuilderCloseAbortsReservedDraft(@TempDir Path tempDirectory)
            throws IOException {
        TestRepository repository = new TestRepository(tempDirectory.resolve("game"));
        DefaultCacheRepository cacheRepository = new DefaultCacheRepository(tempDirectory.resolve("cache"));
        DefaultDependencyManager dependencyManager = new DefaultDependencyManager(
                repository,
                new TestDownloadProvider(cacheRepository),
                cacheRepository);
        DefaultGameBuilder builder = dependencyManager.newGameBuilder(new GameInstanceID("instance"));

        assertThrows(IllegalStateException.class, repository::openDraft);
        builder.close();
        builder.close();

        IllegalStateException exception = assertThrows(
                IllegalStateException.class,
                () -> builder.component(GameComponentType.GAME, "1.21.1"));
        assertEquals("GameBuilder is closed", exception.getMessage());
        try (DefaultGameRepositoryDraft draft = repository.openDraft()) {
            assertTrue(draft.isOpen());
        }
    }

    /// A synchronous build-configuration failure aborts the builder's reserved draft.
    @Test
    public void testGameBuilderBuildFailureAbortsReservedDraft(@TempDir Path tempDirectory)
            throws IOException {
        TestRepository repository = new TestRepository(tempDirectory.resolve("game"));
        DefaultCacheRepository cacheRepository = new DefaultCacheRepository(tempDirectory.resolve("cache"));
        DefaultDependencyManager dependencyManager = new DefaultDependencyManager(
                repository,
                new TestDownloadProvider(cacheRepository),
                cacheRepository);
        DefaultGameBuilder builder = dependencyManager.newGameBuilder(new GameInstanceID("instance"));

        IllegalStateException exception = assertThrows(IllegalStateException.class, builder::buildAsync);

        assertEquals("GameBuilder.gameVersion must be set", exception.getMessage());
        try (DefaultGameRepositoryDraft draft = repository.openDraft()) {
            assertTrue(draft.isOpen());
        }
    }

    /// Cancelling a builder's task before starting still releases its transferred repository draft.
    @Test
    public void testGameBuilderBuildTaskCancelledBeforeStartAbortsReservedDraft(@TempDir Path tempDirectory)
            throws IOException {
        TestRepository repository = new TestRepository(tempDirectory.resolve("game"));
        DefaultCacheRepository cacheRepository = new DefaultCacheRepository(tempDirectory.resolve("cache"));
        DefaultDependencyManager dependencyManager = new DefaultDependencyManager(
                repository,
                new TestDownloadProvider(cacheRepository),
                cacheRepository);
        Task<?> buildTask;
        try (DefaultGameBuilder builder = dependencyManager.newGameBuilder(new GameInstanceID("instance"))) {
            builder.component(GameComponentType.GAME, "1.21.1");
            buildTask = builder.buildAsync();
        }

        buildTask.cancel();
        assertFalse(buildTask.test());
        assertTrue(buildTask.isCancelled());
        try (DefaultGameRepositoryDraft draft = repository.openDraft()) {
            assertTrue(draft.isOpen());
        }
    }

    /// A queued install must not split its files between the original and replacement directories.
    @Test
    public void testQueuedModpackInstallRejectsChangedLayout(@TempDir Path tempDirectory) throws Exception {
        TestRepository repository = new TestRepository(tempDirectory.resolve("original"));
        DefaultCacheRepository cache = new DefaultCacheRepository(tempDirectory.resolve("cache"));
        DefaultDependencyManager manager = new DefaultDependencyManager(repository, new TestDownloadProvider(cache), cache);
        GameInstanceID id = new GameInstanceID("instance");
        Path original = repository.getLayout().getInstanceRoot(id);
        ServerModpackManifest manifest = new ServerModpackManifest("test", "", "1", "", "",
                List.of(), List.of(new ServerModpackManifest.Addon("game", "1")));
        ServerModpackLocalInstallTask install = new ServerModpackLocalInstallTask(manager,
                tempDirectory.resolve("pack.zip"), manifest.toModpack(), manifest, id);

        repository.setBaseDirectory(tempDirectory.resolve("replacement"));
        assertThrows(IllegalStateException.class, install::run);
        assertFalse(install.hasModifiedInstance());
        assertFalse(Files.exists(original));
        assertFalse(Files.exists(repository.getLayout().getInstanceRoot(id)));
        try (DefaultGameRepositoryDraft draft = repository.openDraft()) {
            assertTrue(draft.isOpen());
        }
    }

    /// Cancelling during publication must retain the committed component version for later syncs.
    @Test
    public void testServerModpackCancellationDuringCommit(@TempDir Path tempDirectory) throws Exception {
        TestRepository repository = new TestRepository(tempDirectory.resolve("game"));
        DefaultCacheRepository cache = new DefaultCacheRepository(tempDirectory.resolve("cache"));
        GameInstanceID id = new GameInstanceID("instance");
        repository.save(new GameInstanceManifest(id));
        DefaultGameInstance instance = repository.getInstance(id);
        DefaultDependencyManager manager = new DefaultDependencyManager(repository, new TestDownloadProvider(cache), cache) {
            /// Publishes a local manifest without fetching game metadata or a client JAR.
            @Override
            public DefaultGameBuilder newGameBuilder(GameInstance target) {
                GameInstanceManifest updated = new GameInstanceManifest(id).withMainClass("Updated");
                DefaultGameRepositoryDraft draft = openGameBuilderDraft(updated, (DefaultGameInstance) target);
                return new DefaultGameBuilder(this, id, (DefaultGameInstance) target, draft, updated) {
                    /// Commits the same draft that the sync observes on cancellation.
                    @Override
                    public Task<?> buildAsync() {
                        return Task.supplyAsync(draft::commit);
                    }
                };
            }
        };
        Path config = instance.getModpackConfigurationFile();
        String api = tempDirectory.toUri().toString().replaceFirst("/$", "");
        ServerModpackManifest installed = new ServerModpackManifest("test", "", "1", "", api,
                List.of(), List.of(new ServerModpackManifest.Addon("game", "1")));
        JsonUtils.writeToJsonFile(config, new ModpackConfiguration<>(installed, "Server", "test", "1", List.of()));
        JsonUtils.writeToJsonFile(tempDirectory.resolve("server-manifest.json"),
                new ServerModpackManifest("test", "", "2", "", api,
                        List.of(), List.of(new ServerModpackManifest.Addon("game", "2"))));

        ServerModpackCompletionTask sync = new ServerModpackCompletionTask(manager, instance);
        repository.snapshotProperty().addListener((observable, previous, current) -> sync.cancel());
        assertThrows(CancellationException.class, sync::run);
        assertEquals("Updated", repository.getInstanceManifest(id).mainClass());
        assertEquals("2", JsonUtils.fromNonNullJson(Files.readString(config),
                ModpackConfiguration.typeOf(ServerModpackManifest.class)).getManifest().getAddons().get(0).getVersion());
    }

    /// A queued retry uses the hashes recorded by the preceding partially successful sync.
    @Test
    public void testPartialServerModpackUpdate(@TempDir Path tempDirectory) throws Exception {
        TestRepository repository = new TestRepository(tempDirectory.resolve("game"));
        DefaultCacheRepository cache = new DefaultCacheRepository(tempDirectory.resolve("cache"));
        DefaultDependencyManager manager = new DefaultDependencyManager(repository, new TestDownloadProvider(cache), cache);
        GameInstanceID id = new GameInstanceID("instance");
        repository.save(new GameInstanceManifest(id));
        DefaultGameInstance instance = repository.getInstance(id);
        Path root = instance.getInstanceRoot();
        Path remote = Files.createDirectories(tempDirectory.resolve("remote/overrides"));
        Path manifestFile = remote.resolveSibling("server-manifest.json");
        String api = remote.getParent().toUri().toString().replaceFirst("/$", "");
        ServerModpackManifest installed = new ServerModpackManifest("test", "", "1", "", api,
                List.of(serverFile("a", "1"), serverFile("b", "1"), serverFile("c", "1")), List.of());
        JsonUtils.writeToJsonFile(instance.getModpackConfigurationFile(),
                new ModpackConfiguration<>(installed, "Server", "test", "1", installed.getFiles()));
        Files.writeString(root.resolve("a"), "1");
        Files.writeString(root.resolve("b"), "1");
        Files.writeString(root.resolve("c"), "user");

        ServerModpackCompletionTask retry = new ServerModpackCompletionTask(manager, instance);
        Files.writeString(remote.resolve("a"), "2");
        JsonUtils.writeToJsonFile(manifestFile, new ServerModpackManifest("test", "", "2", "", api,
                List.of(serverFile("a", "2"), serverFile("b", "2"), serverFile("c", "2")), List.of()));
        assertThrows(DownloadException.class, () -> new ServerModpackCompletionTask(manager, instance).run());
        assertEquals("2", Files.readString(root.resolve("a")));
        assertEquals("1", Files.readString(root.resolve("b")));

        Files.writeString(remote.resolve("a"), "3");
        Files.writeString(remote.resolve("b"), "3");
        JsonUtils.writeToJsonFile(manifestFile, new ServerModpackManifest("test", "", "3", "", api,
                List.of(serverFile("a", "3"), serverFile("b", "3"), serverFile("c", "3")), List.of()));
        retry.run();
        assertEquals("3", Files.readString(root.resolve("a")));
        assertEquals("3", Files.readString(root.resolve("b")));
        assertEquals("user", Files.readString(root.resolve("c")));
    }

    /// Describes the expected UTF-8 content of a server modpack file.
    private static FileInformation serverFile(String path, String content) {
        return new FileInformation(path, DigestUtils.digestToString("SHA-1", content.getBytes(StandardCharsets.UTF_8)));
    }

    /// Cancellation stops compression and removes only archives opened by the cancelled task.
    @Test
    public void testCancelledModpackExport(@TempDir Path tempDirectory) throws IOException {
        TestRepository repository = new TestRepository(tempDirectory.resolve("game"));
        GameInstanceID id = new GameInstanceID("instance");
        writeVersionJar(repository.getLayout().getInstanceJarFile(id), "1.20.1");
        DefaultGameInstance instance = repository.publish(id, new GameInstanceManifest(id));
        Files.writeString(instance.getRunDirectory().resolve("sample.txt"), "sample");
        ModpackExportInfo info = new ModpackExportInfo().setName("test").setVersion("1").setFileApi("");
        Path output = tempDirectory.resolve("export.zip");
        for (Task<?> export : List.of(new ServerModpackExportTask(instance, info, output),
                new McbbsModpackExportTask(instance, info, output), new ModrinthModpackExportTask(instance, info, output))) {
            export.addTaskListener(new TaskListener() {
                /// Cancels as soon as the archive is open.
                @Override
                public void onTaskProgress(Task<?> task, double fraction) {
                    export.cancel();
                }
            });
            assertThrows(CancellationException.class, export::run);
            assertFalse(Files.exists(output));
        }

        Files.writeString(output, "existing");
        Task<?> cancelled = new ServerModpackExportTask(instance, info, output);
        cancelled.cancel();
        assertThrows(CancellationException.class, cancelled::run);
        assertEquals("existing", Files.readString(output));
    }

    /// Modpack update does not roll back over user changes when the target changes before mutation starts.
    @Test
    public void testModpackUpdateSkipsRollbackWhenTargetChangesBeforeModification(@TempDir Path tempDirectory)
            throws IOException {
        TestRepository repository = new TestRepository(tempDirectory.resolve("game"));
        GameInstanceID instanceId = new GameInstanceID("instance");
        repository.save(new GameInstanceManifest(instanceId));
        DefaultGameInstance original = repository.getInstance(instanceId);
        Path userFile = original.getInstanceRoot().resolve("user.txt");
        Files.writeString(userFile, "before");
        DefaultCacheRepository cacheRepository = new DefaultCacheRepository(tempDirectory.resolve("cache"));
        DefaultDependencyManager dependencyManager = new DefaultDependencyManager(
                repository,
                new TestDownloadProvider(cacheRepository),
                cacheRepository);

        /// Simulates an update task whose target changes after backup and before draft reservation.
        final class ChangingTargetUpdateTask extends Task<@Nullable Void> implements ModpackUpdateTask.TrackedUpdate {
            /// Executes after backup has been created and fails while reserving the stale target.
            @Override
            public @Nullable Void execute(TaskExecutionContext context) throws Exception {
                Files.writeString(userFile, "after");
                repository.refresh();
                try (DefaultGameBuilder ignored = dependencyManager.newGameBuilder(original)) {
                    throw new AssertionError("Expected stale target reservation to fail");
                }
            }

            /// {@inheritDoc}
            @Override
            public boolean hasModifiedInstance() {
                return false;
            }
        }

        ModpackUpdateTask updateTask = new ModpackUpdateTask(original, new ChangingTargetUpdateTask());
        assertFalse(updateTask.test());
        assertEquals("Game instance has changed: instance", updateTask.exceptionNow().getMessage());
        assertEquals("after", Files.readString(userFile));
    }

    /// Backup restoration failure takes precedence over cancellation so callers report the broken rollback.
    @Test
    public void testModpackUpdatePropagatesRestoreFailureOverCancellation(@TempDir Path tempDirectory)
            throws IOException {
        TestRepository repository = new TestRepository(tempDirectory.resolve("game")) {
            /// Simulates a failed removal during rollback after a partial update.
            @Override
            public boolean removeInstanceFromDisk(GameInstanceID id) {
                return false;
            }
        };
        GameInstanceID instanceId = new GameInstanceID("instance");
        repository.save(new GameInstanceManifest(instanceId));
        DefaultGameInstance instance = repository.getInstance(instanceId);

        /// Marks the instance modified and then reports cancellation.
        final class CancelledAfterModifyTask extends Task<@Nullable Void> implements ModpackUpdateTask.TrackedUpdate {
            /// Whether the target instance has been marked modified.
            private volatile boolean modified;

            /// Marks modification and throws cancellation.
            @Override
            public @Nullable Void execute(TaskExecutionContext context) {
                modified = true;
                throw new CancellationException("Cancelled by user");
            }

            /// {@inheritDoc}
            @Override
            public boolean hasModifiedInstance() {
                return modified;
            }
        }

        ModpackUpdateTask updateTask = new ModpackUpdateTask(instance, new CancelledAfterModifyTask());
        assertFalse(updateTask.test());
        assertFalse(updateTask.isCancelled());
        Throwable failure = updateTask.exceptionNow();
        assertTrue(failure instanceof IOException, () -> "Expected IOException but got " + failure);
        assertTrue(failure.getMessage().contains("Failed to restore modpack backup from "));
        assertEquals(1, failure.getSuppressed().length);
        assertTrue(failure.getSuppressed()[0] instanceof CancellationException);
    }

    /// Modpack update clears thread interruption while restoring its backup, and skips removal if the game directory changed.
    @Test
    public void testModpackUpdateRestoresBackupSafelyOnInterruptAndDirectoryChange(@TempDir Path tempDirectory)
            throws IOException {
        TestRepository repository = new TestRepository(tempDirectory.resolve("game")) {
            /// Mirrors HMCLGameRepository, where flushing pending writes fails if the current thread is interrupted.
            @Override
            protected void flushPendingInstanceWrites() throws IOException {
                if (Thread.currentThread().isInterrupted()) {
                    throw new IOException("Interrupted while waiting for pending instance writes");
                }
            }
        };
        GameInstanceID instanceId = new GameInstanceID("instance");
        repository.save(new GameInstanceManifest(instanceId));
        DefaultGameInstance original = repository.getInstance(instanceId);
        Path marker = original.getInstanceRoot().resolve("marker.txt");
        Files.writeString(marker, "before");

        /// Modifies the instance, interrupts the worker thread, and fails via interruption.
        final class InterruptedUpdateTask extends Task<@Nullable Void> implements ModpackUpdateTask.TrackedUpdate {
            /// Whether the target instance has been modified.
            private volatile boolean modified;

            /// {@inheritDoc}
            @Override
            public @Nullable Void execute(TaskExecutionContext context) throws Exception {
                modified = true;
                Files.writeString(marker, "mutated");
                Thread.currentThread().interrupt();
                throw new InterruptedException("Interrupted during update");
            }

            /// {@inheritDoc}
            @Override
            public boolean hasModifiedInstance() {
                return modified;
            }
        }

        ModpackUpdateTask interruptedUpdate = new ModpackUpdateTask(original, new InterruptedUpdateTask());
        assertFalse(interruptedUpdate.test());
        assertTrue(interruptedUpdate.isCancelled());
        assertEquals("before", Files.readString(marker));

        DefaultGameInstance current = repository.getInstance(instanceId);
        Path replacementDir = tempDirectory.resolve("replacement");

        /// Modifies the instance, switches the repository directory, and fails.
        final class DirectorySwitchingUpdateTask extends Task<@Nullable Void> implements ModpackUpdateTask.TrackedUpdate {
            /// Whether the target instance has been modified.
            private volatile boolean modified;

            /// {@inheritDoc}
            @Override
            public @Nullable Void execute(TaskExecutionContext context) throws Exception {
                modified = true;
                Files.writeString(current.getInstanceRoot().resolve("marker.txt"), "mutated");
                repository.setBaseDirectory(replacementDir);
                repository.save(new GameInstanceManifest(instanceId));
                Files.writeString(repository.getInstance(instanceId).getInstanceRoot().resolve("keep.txt"), "safe");
                throw new IOException("Update failed after directory switch");
            }

            /// {@inheritDoc}
            @Override
            public boolean hasModifiedInstance() {
                return modified;
            }
        }

        ModpackUpdateTask switchedUpdate = new ModpackUpdateTask(current, new DirectorySwitchingUpdateTask());
        assertFalse(switchedUpdate.test());
        assertEquals("safe", Files.readString(repository.getInstance(instanceId).getInstanceRoot().resolve("keep.txt")));
    }

    /// Modpack update restores its backup when cancellation arrives as the inner update finishes.
    @Test
    public void testModpackUpdateRestoresBackupOnPostUpdateCancellation(@TempDir Path tempDirectory)
            throws IOException {
        TestRepository repository = new TestRepository(tempDirectory.resolve("game"));
        GameInstanceID instanceId = new GameInstanceID("instance");
        repository.save(new GameInstanceManifest(instanceId));
        DefaultGameInstance instance = repository.getInstance(instanceId);
        Path marker = instance.getInstanceRoot().resolve("marker.txt");
        Files.writeString(marker, "before");

        /// Completes its mutation and requests cancellation on the enclosing update task before returning.
        final class MutatingTask extends Task<@Nullable Void> implements ModpackUpdateTask.TrackedUpdate {
            /// Enclosing update task cancelled once mutation completes.
            private @Nullable ModpackUpdateTask owner;
            /// Whether the target instance has been modified.
            private volatile boolean modified;

            /// {@inheritDoc}
            @Override
            public @Nullable Void execute(TaskExecutionContext context) throws Exception {
                modified = true;
                Files.writeString(marker, "mutated");
                Objects.requireNonNull(owner).cancel();
                return null;
            }

            /// {@inheritDoc}
            @Override
            public boolean hasModifiedInstance() {
                return modified;
            }
        }

        MutatingTask inner = new MutatingTask();
        ModpackUpdateTask updateTask = new ModpackUpdateTask(instance, inner);
        inner.owner = updateTask;

        assertFalse(updateTask.test());
        assertTrue(updateTask.isCancelled());
        assertEquals("before", Files.readString(marker));
    }

    /// Cancelling ModpackUpdateTask after its inner update succeeds does not roll back over a replacement instance.
    @Test
    public void testModpackUpdateDoesNotRollbackAfterInnerSuccess(@TempDir Path tempDirectory)
            throws IOException {
        TestRepository repository = new TestRepository(tempDirectory.resolve("game"));
        GameInstanceID instanceId = new GameInstanceID("instance");
        repository.save(new GameInstanceManifest(instanceId));
        DefaultGameInstance original = repository.getInstance(instanceId);
        Path marker = original.getInstanceRoot().resolve("marker.txt");
        Files.writeString(marker, "before");

        /// Completes successfully after updating the instance.
        final class SucceedingUpdateTask extends Task<@Nullable Void> implements ModpackUpdateTask.TrackedUpdate {
            /// Whether the target instance has been modified.
            private volatile boolean modified;

            /// {@inheritDoc}
            @Override
            public @Nullable Void execute(TaskExecutionContext context) throws Exception {
                modified = true;
                Files.writeString(marker, "updated");
                return null;
            }

            /// {@inheritDoc}
            @Override
            public boolean hasModifiedInstance() {
                return modified;
            }
        }

        SucceedingUpdateTask inner = new SucceedingUpdateTask();
        ModpackUpdateTask updateTask = new ModpackUpdateTask(original, inner);
        Path newOnly = original.getInstanceRoot().resolve("new-only.txt");
        updateTask.addTaskListener(new TaskListener() {
            /// Simulates replacing the instance with the same ID and cancelling the outer update after inner success.
            @Override
            public void onTaskFinished(Task<?> task, TaskStage.@Nullable Scope scope, @Nullable Throwable failure) {
                if (task == inner && failure == null) {
                    try {
                        assertTrue(repository.removeInstanceFromDisk(instanceId));
                        repository.save(new GameInstanceManifest(instanceId));
                        Files.writeString(newOnly, "keep");
                    } catch (IOException e) {
                        throw new AssertionError(e);
                    }
                    updateTask.cancel();
                }
            }
        });

        assertFalse(updateTask.test());
        assertTrue(updateTask.isCancelled());
        assertEquals("keep", Files.readString(newOnly));
        assertFalse(Files.exists(marker));
    }

    /// A MultiMC task declared as a new installation rejects an existing id without deleting it.
    @Test
    public void testMultiMCInstallTaskDoesNotInferUpdateFromExistingInstance(
            @TempDir Path tempDirectory) throws IOException {
        TestRepository repository = new TestRepository(tempDirectory.resolve("game"));
        GameInstanceID instanceId = new GameInstanceID("instance");
        TestGameInstance instance = repository.publish(
                instanceId,
                new GameInstanceManifest(instanceId));
        Path marker = instance.getInstanceRoot().resolve("marker.txt");
        Files.createDirectories(marker.getParent());
        Files.writeString(marker, "existing");
        DefaultCacheRepository cacheRepository = new DefaultCacheRepository(tempDirectory.resolve("cache"));
        DefaultDependencyManager dependencyManager = new DefaultDependencyManager(
                repository,
                new TestDownloadProvider(cacheRepository),
                cacheRepository);
        MultiMCInstanceConfiguration manifest = createMultiMCConfiguration();
        Modpack modpack = createMultiMCModpack(manifest);
        MultiMCModpackInstallTask task = new MultiMCModpackInstallTask(
                dependencyManager,
                tempDirectory.resolve("modpack.zip"),
                modpack,
                manifest,
                instanceId);

        assertFalse(task.test());

        assertEquals(
                "Game instance already exists: instance",
                task.exceptionNow().getMessage());
        assertSame(instance, repository.getInstance(instanceId));
        assertEquals("existing", Files.readString(marker));
        try (DefaultGameRepositoryDraft draft = repository.openDraft()) {
            assertTrue(draft.isOpen());
        }
    }

    /// Non-conventional JSON/jar basenames are kept on disk and recorded on the instance.
    @Test
    public void testRefreshRecordsNonConventionalStoragePaths(@TempDir Path tempDirectory) throws IOException {
        TestRepository repository = new TestRepository(tempDirectory);
        GameInstanceID folderId = new GameInstanceID("MyInstance");
        Path instanceDir = repository.getLayout().getInstanceRoot(folderId);
        Files.createDirectories(instanceDir);

        Path json = instanceDir.resolve("1.20.1.json");
        Path jar = instanceDir.resolve("1.20.1.jar");
        Files.writeString(json, "{\"id\":\"1.20.1\",\"mainClass\":\"net.minecraft.client.main.Main\",\"libraries\":[]}");
        writeVersionJar(jar, "1.20.1");

        repository.refresh();

        DefaultGameInstance instance = repository.getInstance(folderId);
        assertEquals(json, instance.getManifestFile());
        assertEquals(jar, instance.getInstanceJarFile());
        assertEquals(GameVersionNumber.asGameVersion("1.20.1"), instance.getVersion());
        assertEquals(folderId, instance.getId());
        assertEquals(folderId, instance.getManifest().id());
    }

    /// Writes a minimal jar containing the version metadata consumed by [GameVersionNumber#detectFromJar(Path)].
    ///
    /// @param jar     the jar path
    /// @param version the Minecraft version stored in `version.json`
    private static void writeVersionJar(Path jar, String version) throws IOException {
        Files.createDirectories(jar.getParent());
        try (ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(jar))) {
            output.putNextEntry(new ZipEntry("version.json"));
            output.write(("{\"id\":\"" + version + "\"}").getBytes(StandardCharsets.UTF_8));
            output.closeEntry();
        }
    }

    /// Writes a jar containing the legacy signature entries removed before launching Forge.
    ///
    /// @param jar the jar path
    private static void writeSignedJar(Path jar) throws IOException {
        Files.createDirectories(jar.getParent());
        try (ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(jar))) {
            output.putNextEntry(new ZipEntry("META-INF/MOJANG_C.DSA"));
            output.write(1);
            output.closeEntry();
            output.putNextEntry(new ZipEntry("META-INF/MOJANG_C.SF"));
            output.write(1);
            output.closeEntry();
        }
    }

    /// Writes a Forge installer fixture with one processor output.
    ///
    /// @param installer        the installer JAR path
    /// @param minecraftVersion the value stored in the install profile's `minecraft` field
    /// @param outputKey        processor output path expression
    /// @param outputSha1       expected checksum for the processor output
    private static void writeForgeProcessorFixture(
            Path installer,
            String minecraftVersion,
            String outputKey,
            String outputSha1) throws IOException {
        Map<String, Object> profile = Map.of(
                "spec", 1,
                "minecraft", minecraftVersion,
                "json", "version.json",
                "version", "forge-test",
                "libraries", List.of(),
                "processors", List.of(Map.of(
                        "jar", "example:processor:1.0",
                        "outputs", Map.of(outputKey, outputSha1))));

        try (ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(installer))) {
            writeZipEntry(output, "install_profile.json", JsonUtils.GSON.toJson(profile));
            writeZipEntry(output, "version.json", "{\"id\":\"forge-test\",\"libraries\":[]}");
        }
    }

    /// Writes one UTF-8 text entry to a ZIP stream.
    ///
    /// @param output  the destination ZIP stream
    /// @param name    the entry name
    /// @param content the entry content
    private static void writeZipEntry(ZipOutputStream output, String name, String content)
            throws IOException {
        output.putNextEntry(new ZipEntry(name));
        output.write(content.getBytes(StandardCharsets.UTF_8));
        output.closeEntry();
    }

    /// Returns whether a zip contains an entry with the given name.
    ///
    /// @param zipFile   the zip path
    /// @param entryName the entry name
    /// @return `true` when the entry exists
    private static boolean hasZipEntry(Path zipFile, String entryName) throws IOException {
        try (ZipFile zip = new ZipFile(zipFile.toFile())) {
            return zip.getEntry(entryName) != null;
        }
    }

    /// Creates minimal MultiMC settings for testing mode validation before archive access.
    ///
    /// @return the test configuration
    private static MultiMCInstanceConfiguration createMultiMCConfiguration() {
        return new MultiMCInstanceConfiguration(
                "OneSix",
                "Test",
                "1.21.1",
                0,
                "",
                "",
                "",
                "",
                "",
                "",
                false,
                0,
                0,
                0,
                0,
                false,
                false,
                false,
                false,
                false,
                false,
                false,
                false,
                false,
                "");
    }

    /// Creates modpack metadata backed by the given MultiMC configuration.
    ///
    /// @param manifest the MultiMC configuration
    /// @return the test modpack metadata
    private static Modpack createMultiMCModpack(MultiMCInstanceConfiguration manifest) {
        return new Modpack("Test", "", "", manifest.getGameVersion(), "", manifest) {
            /// This test invokes the concrete installation task directly.
            @Override
            public Task<?> getInstallTask(
                    DefaultDependencyManager dependencyManager,
                    Path zipFile,
                    GameInstanceID instanceId,
                    String iconUrl,
                    @Nullable Set<String> excludedFiles) {
                throw new UnsupportedOperationException();
            }
        };
    }

    /// Minimal repository implementation for snapshot-bound instance tests.
    @NotNullByDefault
    private static class TestRepository extends DefaultGameRepository {

        /// Creates a test repository rooted at the given directory.
        ///
        /// @param baseDirectory the repository base directory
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

        /// Publishes a snapshot containing one test instance.
        ///
        /// @param id       the instance id
        /// @param manifest the stored manifest
        /// @return the published instance
        private TestGameInstance publish(GameInstanceID id, GameInstanceManifest manifest) {
            return publish(id, manifest, null);
        }

        /// Publishes a snapshot containing one test instance with an optional manifest path.
        ///
        /// @param id           the instance id
        /// @param manifest     the stored manifest
        /// @param manifestFile the non-conventional manifest path, or `null`
        /// @return the published instance
        private TestGameInstance publish(
                GameInstanceID id,
                GameInstanceManifest manifest,
                @Nullable Path manifestFile) {
            DefaultGameRepositorySnapshot snapshot = newSnapshot();
            TestGameInstance instance = createInstance(snapshot, id, manifest, manifestFile);
            snapshot.put(instance);
            publishSnapshot(snapshot);
            return instance;
        }

        /// Publishes an empty snapshot to simulate removal before builder construction.
        private void publishEmpty() {
            publishSnapshot(newSnapshot());
        }

        /// Creates an empty mutable snapshot using the current layout.
        ///
        /// @return the new snapshot
        private DefaultGameRepositorySnapshot newSnapshot() {
            return createSnapshot(getLayout());
        }
    }

    /// Dependency manager that records remote component repair requests.
    @NotNullByDefault
    private static final class CapturingDependencyManager extends DefaultDependencyManager {

        /// Minecraft version passed to the captured repair request.
        private @Nullable String requestedGameVersion;

        /// Component version passed to the captured repair request.
        private @Nullable String requestedComponentVersion;

        /// Creates a capturing manager for the test repository.
        ///
        /// @param repository      the target repository
        /// @param cacheRepository the test download cache
        private CapturingDependencyManager(
                DefaultGameRepository repository,
                DefaultCacheRepository cacheRepository) {
            super(repository, new TestDownloadProvider(cacheRepository), cacheRepository);
        }

        /// Records the requested remote version without performing a network lookup.
        ///
        /// @param instance         the registered instance being modified
        /// @param baseManifest     the working manifest for this step
        /// @param gameVersion      the Minecraft version used for the lookup
        /// @param componentType    the component list id
        /// @param componentVersion the component version id
        /// @return a completed task containing `baseManifest`
        @Override
        public Task<GameInstanceManifest> installComponentRemoteAsync(
                GameInstance instance,
                GameInstanceManifest baseManifest,
                String gameVersion,
                GameComponentType componentType,
                String componentVersion) {
            assertEquals(GameComponentType.OPTIFINE, componentType);
            requestedGameVersion = gameVersion;
            requestedComponentVersion = componentVersion;
            return Task.completed(baseManifest);
        }
    }

    /// Minimal concrete game instance that exposes cache state to tests.
    @NotNullByDefault
    private static final class TestGameInstance extends DefaultGameInstance {

        /// Creates a test instance without shared session state.
        ///
        /// @param snapshot     the owning snapshot
        /// @param id           the instance id
        /// @param manifest     the stored manifest
        /// @param manifestFile non-conventional manifest path, or `null`
        private TestGameInstance(
                DefaultGameRepositorySnapshot snapshot,
                GameInstanceID id,
                GameInstanceManifest manifest,
                @Nullable Path manifestFile) {
            super(snapshot, id, manifest, manifestFile);
        }

        /// Creates a test instance that may reuse compatible session state.
        ///
        /// @param snapshot     the owning snapshot
        /// @param id           the instance id
        /// @param manifest     the stored manifest
        /// @param shareSession the prior snapshot member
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

        /// Returns the cache without triggering version detection.
        ///
        /// @return the cached version, or `null` when detection has not run
        private @Nullable GameVersionNumber cachedVersion() {
            return version;
        }
    }
}
