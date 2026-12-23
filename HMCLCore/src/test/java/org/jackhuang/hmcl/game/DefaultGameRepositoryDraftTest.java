// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.game;

import javafx.application.Platform;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.download.ComponentRemoteVersion;
import org.jackhuang.hmcl.download.ComponentRemoteVersionList;
import org.jackhuang.hmcl.download.DefaultCacheRepository;
import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.download.game.GameDownloadTask;
import org.jackhuang.hmcl.modpack.ModpackConfiguration;
import org.jackhuang.hmcl.modpack.ModpackUpdateTask;
import org.jackhuang.hmcl.modpack.modrinth.ModrinthCompletionTask;
import org.jackhuang.hmcl.modpack.modrinth.ModrinthManifest;
import org.jackhuang.hmcl.modpack.modrinth.ModrinthModpackProvider;
import org.jackhuang.hmcl.modpack.server.ServerModpackManifest;
import org.jackhuang.hmcl.modpack.server.ServerModpackRemoteInstallTask;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskListener;
import org.jackhuang.hmcl.task.TaskStage;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.io.CompressingUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.UrlResponseInfo;
import org.jackhuang.hmcl.util.versioning.GameVersionNumber;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.concurrent.CancellationException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests exclusive repository drafts and their filesystem visibility boundary.
@NotNullByDefault
public final class DefaultGameRepositoryDraftTest {

    /// A synchronous JavaFX caller observes each snapshot publication before the task returns.
    @Test
    @EnabledIf("org.jackhuang.hmcl.JavaFXLauncher#isStarted")
    void publishesSnapshotsWhileJavaFxWaitsForTasks(@TempDir Path tempDirectory) throws Exception {
        TestRepository repository = new TestRepository(tempDirectory);
        FutureTask<@Nullable Void> check = new FutureTask<>(() -> {
            AtomicInteger publications = new AtomicInteger();
            repository.snapshotProperty().addListener((observable, previous, current) -> {
                if (Platform.isFxApplicationThread())
                    publications.incrementAndGet();
            });
            repository.refreshAsync().run();
            assertEquals(1, publications.get());
            GameInstanceID id = new GameInstanceID("instance");
            assertTrue(repository.saveAsync(new GameInstanceManifest(id)).test());
            assertEquals(2, publications.get());
            assertTrue(repository.hasInstance(id));
            return null;
        });
        Platform.runLater(check);
        check.get(10, TimeUnit.SECONDS);
    }

    /// Finds a manifest among unrelated and malformed JSON files and preserves its storage path.
    @Test
    public void testRefreshSelectsManifestAmongMultipleJsonFiles(@TempDir Path tempDirectory) throws IOException {
        TestRepository repository = new TestRepository(tempDirectory);
        GameInstanceID id = new GameInstanceID("instance");
        Path root = Files.createDirectories(repository.getLayout().getInstanceRoot(id));
        Files.writeString(root.resolve("a-broken.json"), "{");
        Files.writeString(root.resolve("b-settings.json"), "{\"id\":\"settings\",\"mainClass\":42}");
        Path selected = root.resolve("c-game.json");
        Files.writeString(selected, "{\"id\":\"original\",\"mainClass\":\"example.Main\"}");
        Files.writeString(root.resolve("d-game.json"), "{\"id\":\"other\",\"mainClass\":\"other.Main\"}");

        repository.refresh();

        assertEquals(selected, repository.getInstance(id).getManifestFile());
        assertEquals(id, repository.getInstance(id).getManifest().id());
        assertEquals("example.Main", repository.getInstance(id).getManifest().mainClass());
        assertFalse(Files.exists(repository.getLayout().getInstanceJson(id)));
    }

    /// Supplies missing IDs for conventional, single-candidate, and multiple-candidate manifests without rewriting files.
    @ParameterizedTest
    @ValueSource(strings = {"conventional", "single", "multiple"})
    public void testRefreshSuppliesMissingManifestId(String layout, @TempDir Path tempDirectory) throws IOException {
        TestRepository repository = new TestRepository(tempDirectory);
        GameInstanceID id = new GameInstanceID("instance");
        Path root = Files.createDirectories(repository.getLayout().getInstanceRoot(id));
        Path manifestFile = root.resolve(layout.equals("conventional") ? "instance.json" : "game.json");
        String originalJson = "{\"mainClass\":\"example.Main\"}";
        Files.writeString(manifestFile, originalJson);
        if (layout.equals("multiple")) {
            Files.writeString(root.resolve("a-settings.json"), "{}");
            Files.writeString(root.resolve("b-broken.json"), "{");
        }

        repository.refresh();

        DefaultGameInstance instance = repository.getInstance(id);
        assertEquals(id, instance.getManifest().id());
        assertEquals("example.Main", instance.getManifest().mainClass());
        assertEquals(manifestFile, instance.getManifestFile());
        assertEquals(originalJson, Files.readString(manifestFile));
    }

    /// Uses the directory identity even when the JSON ID is null, invalid, or different.
    @ParameterizedTest
    @ValueSource(strings = {"null", "42", "{}", "\"..\"", "\"original\""})
    public void testRefreshOverridesManifestId(String jsonId, @TempDir Path tempDirectory) throws IOException {
        TestRepository repository = new TestRepository(tempDirectory);
        GameInstanceID id = new GameInstanceID("instance");
        Files.createDirectories(repository.getLayout().getInstanceRoot(id));
        Path manifestFile = repository.getLayout().getInstanceJson(id);
        String originalJson = "{\"id\":" + jsonId + ",\"mainClass\":\"example.Main\"}";
        Files.writeString(manifestFile, originalJson);

        repository.refresh();

        assertEquals(id, repository.getInstance(id).getManifest().id());
        assertEquals(originalJson, Files.readString(manifestFile));
    }

    /// Ignores directories whose multiple JSON files do not contain an instance manifest.
    @Test
    public void testRefreshIgnoresUnrelatedJsonFiles(@TempDir Path tempDirectory) throws IOException {
        TestRepository repository = new TestRepository(tempDirectory);
        GameInstanceID id = new GameInstanceID("instance");
        Path root = Files.createDirectories(repository.getLayout().getInstanceRoot(id));
        Files.writeString(root.resolve("settings.json"), "{\"id\":\"settings\"}");
        Files.writeString(root.resolve("empty.json"), "null");

        repository.refresh();

        assertFalse(repository.hasInstance(id));
    }

    /// Rejects path-segment instance ids before they can reach repository deletion code.
    @Test
    public void testRejectsSpecialPathSegmentIds() {
        assertThrows(IllegalArgumentException.class, () -> new GameInstanceID("."));
        assertThrows(IllegalArgumentException.class, () -> new GameInstanceID(".."));
    }

    /// Keeps a new manifest in memory until commit and publishes the resulting instance once committed.
    @Test
    public void testCommitPublishesModifiedManifest(@TempDir Path tempDirectory) throws IOException {
        TestRepository repository = new TestRepository(tempDirectory);
        GameInstanceID id = new GameInstanceID("instance");
        GameInstanceManifest manifest = new GameInstanceManifest(id).withMainClass("example.Main");
        Path manifestFile = repository.getLayout().getInstanceJson(id);
        Path instanceRoot = repository.getLayout().getInstanceRoot(id);
        Path draftStorage = tempDirectory.resolve(".hmcl").resolve("repository-drafts");

        try (DefaultGameRepositoryDraft draft = repository.openDraft()) {
            draft.put(manifest);

            assertFalse(repository.hasInstance(id));
            assertFalse(Files.exists(instanceRoot));
            assertFalse(Files.exists(manifestFile));
            assertFalse(Files.exists(draftStorage));

            GameRepositorySnapshot committed = draft.commit();
            assertEquals(GameRepositoryDraft.State.COMMITTED, draft.getState());
            assertEquals(manifest, committed.getInstance(id).getManifest());
        }

        assertTrue(repository.hasInstance(id));
        GameInstanceManifest stored = JsonUtils.fromNonNullJson(
                Files.readString(manifestFile),
                GameInstanceManifest.class);
        assertEquals(id, stored.id());
        assertEquals("example.Main", stored.mainClass());
    }

    /// Materializes a completed client JAR only while committing the new instance.
    @Test
    public void testCommitMaterializesPrimaryJar(@TempDir Path tempDirectory) throws IOException {
        TestRepository repository = new TestRepository(tempDirectory.resolve("game"));
        GameInstanceID id = new GameInstanceID("instance");
        GameInstanceManifest manifest = new GameInstanceManifest(id);
        Path source = tempDirectory.resolve("cache/client.jar");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "client");
        Path target = repository.getLayout().getInstanceJarFile(id);

        try (DefaultGameRepositoryDraft draft = repository.openDraft()) {
            draft.put(manifest);
            draft.putPrimaryJar(id, source);

            assertFalse(Files.exists(repository.getLayout().getInstanceRoot(id)));
            assertFalse(Files.exists(target));

            draft.commit();
        }

        assertEquals("client", Files.readString(target));
        assertEquals("client", Files.readString(source));
    }

    /// Aborting removes files below a root that was first created by the draft.
    @Test
    public void testAbortRemovesDraftCreatedInstanceRoot(@TempDir Path tempDirectory) throws IOException {
        TestRepository repository = new TestRepository(tempDirectory);
        GameInstanceID id = new GameInstanceID("instance");
        Path root = repository.getLayout().getInstanceRoot(id);

        try (DefaultGameRepositoryDraft draft = repository.openDraft()) {
            draft.put(new GameInstanceManifest(id));
            Files.createDirectories(root);
            Files.writeString(root.resolve("downloaded.jar"), "content");
        }

        assertFalse(Files.exists(root));
        assertFalse(repository.hasInstance(id));

        try (DefaultGameRepositoryDraft ignored = repository.openDraft()) {
            assertTrue(ignored.isOpen());
        }
    }

    /// Leaves the published manifest and its JSON unchanged when an update is aborted.
    @Test
    public void testAbortDoesNotOverwriteExistingManifest(@TempDir Path tempDirectory) throws IOException {
        TestRepository repository = new TestRepository(tempDirectory);
        GameInstanceID id = new GameInstanceID("instance");
        GameInstanceManifest original = new GameInstanceManifest(id).withMainClass("original.Main");
        GameInstanceManifest updated = original.withMainClass("updated.Main");
        repository.save(original);

        try (DefaultGameRepositoryDraft draft = repository.openDraft()) {
            draft.put(updated);
            assertEquals(original, repository.getInstance(id).getManifest());
        }

        Path manifestFile = repository.getLayout().getInstanceJson(id);
        assertEquals(original, repository.getInstance(id).getManifest());
        GameInstanceManifest stored = JsonUtils.fromNonNullJson(
                Files.readString(manifestFile),
                GameInstanceManifest.class);
        assertEquals(id, stored.id());
        assertEquals("original.Main", stored.mainClass());
    }

    /// Rejects overlapping drafts and direct snapshot writes while a draft owns the repository.
    @Test
    public void testDraftExcludesOtherRepositoryWrites(@TempDir Path tempDirectory) throws IOException {
        TestRepository repository = new TestRepository(tempDirectory);
        try (DefaultGameRepositoryDraft draft = repository.openDraft()) {
            assertThrows(IllegalStateException.class, repository::openDraft);
            assertThrows(IllegalStateException.class, repository::refresh);
            assertThrows(
                    IllegalStateException.class,
                    () -> repository.setBaseDirectory(tempDirectory.resolve("other")));
            assertTrue(draft.isOpen());
        }

        repository.refresh();
    }

    /// Refuses to claim and later delete an unregistered directory that predates the draft.
    @Test
    public void testPutRejectsPreexistingUnregisteredDirectory(@TempDir Path tempDirectory) throws IOException {
        TestRepository repository = new TestRepository(tempDirectory);
        GameInstanceID id = new GameInstanceID("instance");
        Path root = repository.getLayout().getInstanceRoot(id);
        Files.createDirectories(root);
        Path retained = root.resolve("retained.txt");
        Files.writeString(retained, "content");

        try (DefaultGameRepositoryDraft draft = repository.openDraft()) {
            assertThrows(FileAlreadyExistsException.class, () -> draft.put(new GameInstanceManifest(id)));
        }

        assertTrue(Files.exists(retained));
    }

    /// Keeps a pending removal private and preserves the published files when the draft aborts.
    @Test
    public void testAbortPreservesRemovedInstance(@TempDir Path tempDirectory) throws IOException {
        TestRepository repository = new TestRepository(tempDirectory);
        GameInstanceID id = new GameInstanceID("instance");
        repository.save(new GameInstanceManifest(id));
        Path root = repository.getLayout().getInstanceRoot(id);

        try (DefaultGameRepositoryDraft draft = repository.openDraft()) {
            draft.remove(id);
            assertTrue(repository.hasInstance(id));
            assertTrue(Files.isDirectory(root));
        }

        assertTrue(repository.hasInstance(id));
        assertTrue(Files.isDirectory(root));
    }

    /// Renames an instance and its direct inheritance references in one draft commit.
    @Test
    public void testRenameCommitsFilesAndReferences(@TempDir Path tempDirectory) throws IOException {
        TestRepository repository = new TestRepository(tempDirectory);
        GameInstanceID parentId = new GameInstanceID("parent");
        GameInstanceID renamedId = new GameInstanceID("renamed");
        GameInstanceID childId = new GameInstanceID("child");
        repository.save(new GameInstanceManifest(parentId));
        repository.save(new GameInstanceManifest(childId).withInheritsFrom(parentId));

        assertTrue(repository.renameInstance(parentId, renamedId));

        assertFalse(repository.hasInstance(parentId));
        assertTrue(repository.hasInstance(renamedId));
        assertEquals(renamedId, repository.getInstance(childId).getManifest().inheritsFrom());
        assertFalse(Files.exists(repository.getLayout().getInstanceRoot(parentId)));
        assertTrue(Files.isRegularFile(repository.getLayout().getInstanceJson(renamedId)));
    }

    /// Removes a registered instance through a one-shot draft.
    @Test
    public void testRemoveInstanceUsesDraftCommit(@TempDir Path tempDirectory) throws IOException {
        TestRepository repository = new TestRepository(tempDirectory);
        GameInstanceID id = new GameInstanceID("instance");
        repository.save(new GameInstanceManifest(id));
        Path root = repository.getLayout().getInstanceRoot(id);

        assertTrue(repository.removeInstanceFromDisk(id));

        assertFalse(repository.hasInstance(id));
        assertFalse(Files.exists(root));
        assertEquals(List.of("instance_removed"), repository.trashedNames);
    }

    /// Restores the backup and rethrows the original failure when a modpack update fails.
    @Test
    void modpackUpdateRestoresBackupOnFailure(@TempDir Path tempDirectory) throws IOException {
        TestRepository repository = new TestRepository(tempDirectory);
        GameInstanceID id = new GameInstanceID("instance");
        repository.save(new GameInstanceManifest(id).withMainClass(GameComponentAnalyzer.VANILLA_MAIN));
        DefaultGameInstance instance = repository.getInstance(id);
        Path marker = Files.writeString(instance.getInstanceRoot().resolve("marker"), "original");
        IOException failure = new IOException("Simulated update failure");
        var update = new ModpackUpdateTask(instance, Task.runAsync(() -> {
            Files.writeString(marker, "updated");
            throw failure;
        }));

        assertSame(failure, assertThrows(IOException.class, update::run));
        assertEquals("original", Files.readString(marker));
        assertTrue(repository.hasInstance(id));
    }

    /// Restoring a failed update preserves relative directory links and dangling links.
    @Test
    @DisabledOnOs(OS.WINDOWS)
    void modpackRollbackPreservesLinks(@TempDir Path directory) throws Exception {
        TestRepository repository = new TestRepository(directory.resolve("game"));
        GameInstanceID id = new GameInstanceID("pack");
        repository.save(new GameInstanceManifest(id).withMainClass("original"));
        DefaultGameInstance instance = repository.getInstance(id);
        Path root = instance.getInstanceRoot();
        Path worlds = Files.createDirectory(directory.resolve("worlds"));
        Files.writeString(worlds.resolve("world.dat"), "world");
        Path saves = Files.createSymbolicLink(root.resolve("saves"), root.relativize(worlds));
        Path missing = Files.createSymbolicLink(root.resolve("missing"), Path.of("absent"));
        Files.createDirectory(root.resolve("modrinth.index.json"));
        Task<?> update = modrinthUpdate(offlineGameManager(repository, directory), instance, directory,
                Map.of("minecraft", "1.20.1"));

        assertThrows(IOException.class, update::run);
        assertEquals(1, repository.trashedNames.size());
        assertEquals(root.relativize(worlds), Files.readSymbolicLink(saves));
        assertEquals("world", Files.readString(saves.resolve("world.dat")));
        assertEquals(Path.of("absent"), Files.readSymbolicLink(missing));
    }

    /// Rollback failure must be attached as suppressed without masking the original update failure.
    @Test
    void modpackUpdatePreservesOriginalFailureWhenRollbackFails(@TempDir Path tempDirectory) throws IOException {
        TestRepository repository = new TestRepository(tempDirectory);
        GameInstanceID id = new GameInstanceID("instance");
        repository.save(new GameInstanceManifest(id).withMainClass(GameComponentAnalyzer.VANILLA_MAIN));
        DefaultGameInstance instance = repository.getInstance(id);
        Path marker = Files.writeString(instance.getInstanceRoot().resolve("marker"), "original");
        IOException failure = new IOException("Simulated update failure");
        AtomicReference<@Nullable DefaultGameRepositoryDraft> blocker = new AtomicReference<>();
        var update = new ModpackUpdateTask(instance, Task.runAsync(() -> {
            Files.writeString(marker, "updated");
            blocker.set(repository.openDraft());
            throw failure;
        }));

        try {
            IOException thrown = assertThrows(IOException.class, update::run);
            assertSame(failure, thrown);
            assertEquals(1, thrown.getSuppressed().length);
            assertInstanceOf(IllegalStateException.class, thrown.getSuppressed()[0]);
        } finally {
            @Nullable DefaultGameRepositoryDraft draft = blocker.getAndSet(null);
            if (draft != null) {
                draft.abort();
            }
        }
    }

    /// Adds a suffix when `<name>_removed` already exists, instead of skipping the trash.
    @Test
    public void testRemoveInstanceAvoidsExistingRemovedDirectory(@TempDir Path tempDirectory) throws IOException {
        TestRepository repository = new TestRepository(tempDirectory);
        GameInstanceID id = new GameInstanceID("instance");
        repository.save(new GameInstanceManifest(id));
        Path existing = Files.createDirectories(repository.getLayout().getInstanceRoot(id).resolveSibling("instance_removed"));

        assertTrue(repository.removeInstanceFromDisk(id));

        assertEquals(List.of("instance_removed_1"), repository.trashedNames);
        assertTrue(Files.isDirectory(existing));
    }

    /// Deletes the removed root outside the instance directory when it cannot be trashed.
    @Test
    public void testRemoveInstanceDeletesRootWhenTrashFails(@TempDir Path tempDirectory) throws IOException {
        TestRepository repository = new TestRepository(tempDirectory);
        repository.trashSucceeds = false;
        GameInstanceID id = new GameInstanceID("instance");
        repository.save(new GameInstanceManifest(id));
        Path root = repository.getLayout().getInstanceRoot(id);

        assertTrue(repository.removeInstanceFromDisk(id));

        assertEquals(List.of("instance_removed"), repository.trashedNames);
        assertFalse(Files.exists(root));
        assertFalse(Files.exists(root.resolveSibling("instance_removed")));
        repository.refresh();
        assertFalse(repository.hasInstance(id));
    }

    /// Restores modified manifests and releases exclusivity when publication fails after replacement.
    @Test
    public void testCommitFailureRollsBackAndReleasesDraft(@TempDir Path tempDirectory) throws IOException {
        FailingRepository repository = new FailingRepository(tempDirectory);
        GameInstanceID id = new GameInstanceID("instance");
        GameInstanceManifest original = new GameInstanceManifest(id).withMainClass("original.Main");
        repository.save(original);
        repository.failDraftPublish = true;

        DefaultGameRepositoryDraft draft = repository.openDraft();
        draft.put(original.withMainClass("updated.Main"));
        assertThrows(IllegalStateException.class, draft::commit);

        assertEquals(GameRepositoryDraft.State.FAILED, draft.getState());
        assertEquals(original, repository.getInstance(id).getManifest());
        GameInstanceManifest stored = JsonUtils.fromNonNullJson(
                Files.readString(repository.getLayout().getInstanceJson(id)),
                GameInstanceManifest.class);
        assertEquals("original.Main", stored.mainClass());
        try (DefaultGameRepositoryDraft ignored = repository.openDraft()) {
            assertTrue(ignored.isOpen());
        }
    }

    /// Restores an existing primary JAR when snapshot publication fails after replacement.
    @Test
    public void testCommitFailureRollsBackPrimaryJar(@TempDir Path tempDirectory) throws IOException {
        FailingRepository repository = new FailingRepository(tempDirectory.resolve("game"));
        GameInstanceID id = new GameInstanceID("instance");
        GameInstanceManifest original = new GameInstanceManifest(id).withMainClass("original.Main");
        repository.save(original);
        Path target = repository.getLayout().getInstanceJarFile(id);
        Files.writeString(target, "original");
        Path source = tempDirectory.resolve("cache/replacement.jar");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "replacement");
        repository.failDraftPublish = true;

        DefaultGameRepositoryDraft draft = repository.openDraft();
        draft.put(original.withMainClass("updated.Main"));
        draft.putPrimaryJar(id, source);
        assertThrows(IllegalStateException.class, draft::commit);

        assertEquals("original", Files.readString(target));
        assertEquals("replacement", Files.readString(source));
        assertEquals(GameRepositoryDraft.State.FAILED, draft.getState());
    }

    /// A manifest-only update preserves an existing client JAR.
    @Test
    public void testUpdateInstanceAsyncCommitsWorkingManifest(@TempDir Path tempDirectory) throws Exception {
        TestRepository repository = new TestRepository(tempDirectory);
        GameInstanceID id = new GameInstanceID("instance");
        repository.save(new GameInstanceManifest(id).withMainClass("original.Main"));
        Path target = repository.getLayout().getInstanceJarFile(id);
        Files.writeString(target, "custom client");

        Task<?> update = createDependencyManager(repository).updateInstanceAsync(id, workingInstance -> Task.supplyAsync(() ->
                workingInstance.getManifest().withMainClass("updated.Main")));
        assertTrue(update.test());

        assertEquals("updated.Main", repository.getInstance(id).getManifest().mainClass());
        assertEquals("custom client", Files.readString(target));
    }

    /// A version change replaces an existing client JAR with the file selected by the new manifest.
    @Test
    public void testUpdateInstanceAsyncReplacesClientJar(@TempDir Path tempDirectory) throws Exception {
        TestRepository repository = new TestRepository(tempDirectory.resolve("game"));
        GameInstanceID id = new GameInstanceID("instance");
        GameInstanceManifest original = new GameInstanceManifest(id).withMainClass("original.Main");
        repository.save(original);
        Path target = repository.getLayout().getInstanceJarFile(id);
        Files.writeString(target, "old client");
        Path source = tempDirectory.resolve("new-client.jar");
        Files.writeString(source, "new client");
        String sha1 = DigestUtils.digestToString("SHA-1", source);
        DefaultCacheRepository cache = new DefaultCacheRepository(tempDirectory.resolve("cache"));
        Path cached = cache.cacheFile(source, "SHA-1", sha1);
        DefaultDependencyManager manager = new DefaultDependencyManager(
                repository, new TestDownloadProvider(cache), cache);
        GameInstanceManifest replacement = original.withDownloads(Map.of(DownloadType.CLIENT,
                new DownloadInfo("https://example.invalid/client.jar", sha1)));

        Task<?> update = manager.updateInstanceAsync(id, instance ->
                new GameDownloadTask(manager, replacement).thenApplyAsync(jar -> {
                    assertEquals("old client", Files.readString(target));
                    assertEquals(original, repository.getInstance(id).getManifest());
                    return replacement;
                }));
        assertTrue(update.test());

        assertEquals(replacement, repository.getInstance(id).getManifest());
        assertTrue(replacement.getDownloadInfo().validateChecksum(target, false));
        assertEquals("new client", Files.readString(cached));
    }

    /// Game installation takes ownership of the new client; loader installation retains the shared client.
    @ParameterizedTest
    @CsvSource({"GAME,false", "GAME,true", "FABRIC,false", "FABRIC,true"})
    public void testComponentInstallationUpdatesJarOwnership(
            GameComponentType componentType, boolean hasGamePatch, @TempDir Path tempDirectory) throws Exception {
        TestRepository repository = new TestRepository(tempDirectory.resolve("game"));
        GameInstanceID id = new GameInstanceID("instance");
        GameInstanceID sharedId = new GameInstanceID("1.21.1");
        repository.save(new GameInstanceManifest(sharedId));
        Path sharedJar = repository.getLayout().getInstanceJarFile(sharedId);
        writeVersionJar(sharedJar, "1.21.1");
        String oldSha1 = DigestUtils.digestToString("SHA-1", sharedJar);
        GameInstanceManifest original = new GameInstanceManifest(id)
                .withRoot(null)
                .withMainClass(GameComponentAnalyzer.VANILLA_MAIN)
                .withJar(sharedId)
                .withDownloads(Map.of(DownloadType.CLIENT,
                        new DownloadInfo("https://example.invalid/old.jar", oldSha1)));
        repository.save(hasGamePatch ? original.withBaseGamePatch("1.21.1") : original);
        Path target = repository.getLayout().getInstanceJarFile(id);
        DefaultDependencyManager manager = createDependencyManager(repository);
        Path source = tempDirectory.resolve("new-client.jar");
        writeVersionJar(source, "1.21.2");
        String newSha1 = DigestUtils.digestToString("SHA-1", source);
        manager.getCacheRepository().cacheFile(source, "SHA-1", newSha1);

        boolean installGame = componentType == GameComponentType.GAME;
        GameInstancePatch patch = installGame
                ? GameInstancePatch.fromManifest(new GameInstanceManifest(id)
                        .withMainClass(GameComponentAnalyzer.VANILLA_MAIN)
                        .withDownloads(Map.of(DownloadType.CLIENT,
                                new DownloadInfo("https://example.invalid/new.jar", newSha1))),
                        componentType.getPatchId(), "1.21.2", GameInstancePatch.PRIORITY_MC)
                : new GameInstancePatch(componentType.getPatchId(), "0.16.0", GameInstancePatch.PRIORITY_LOADER,
                        null, "net.fabricmc.loader.impl.launch.knot.KnotClient", List.of());
        ComponentRemoteVersion remote = new ComponentRemoteVersion(componentType,
                GameVersionNumber.asGameVersion(installGame ? "1.21.2" : "1.21.1"),
                Objects.requireNonNull(patch.version()), null, ComponentRemoteVersion.Type.RELEASE, List.of()) {
            /// Supplies a fixed installer result while exercising the actual installation and commit pipeline.
            @Override
            public Task<GameInstancePatch> getInstallTask(
                    DefaultDependencyManager dependencyManager, GameInstanceManifest baseManifest, Path modsDirectory) {
                return Task.completed(patch);
            }
        };

        assertTrue(manager.updateInstanceAsync(id, instance -> manager
                .installComponentRemoteAsync(instance, instance.getManifest(), remote)
                .thenApplyAsync(manifest -> {
                    assertEquals(sharedJar, repository.getInstance(id).getInstanceJarFile());
                    assertFalse(Files.exists(target));
                    return manifest;
                })).test());

        repository.refresh();
        DefaultGameInstance updated = repository.getInstance(id);
        assertEquals(installGame ? id : sharedId, updated.getManifest().jar());
        assertEquals(installGame ? target : sharedJar, updated.getInstanceJarFile());
        assertEquals(GameVersionNumber.asGameVersion(installGame ? "1.21.2" : "1.21.1"), updated.getVersion());
        assertEquals(installGame ? newSha1 : oldSha1,
                DigestUtils.digestToString("SHA-1", updated.getInstanceJarFile()));
        assertEquals(installGame ? "1.21.2" : "1.21.1", updated.getComponentVersion(GameComponentType.GAME));
        assertEquals(oldSha1, DigestUtils.digestToString("SHA-1", sharedJar));
        assertEquals(installGame, Files.exists(target));
    }

    /// Equivalent checksums preserve a customized client even when the download URL changes.
    @Test
    public void testUpdateInstanceAsyncPreservesClientWithSameChecksum(@TempDir Path tempDirectory) throws Exception {
        TestRepository repository = new TestRepository(tempDirectory);
        GameInstanceID id = new GameInstanceID("instance");
        GameInstanceManifest original = new GameInstanceManifest(id).withDownloads(Map.of(DownloadType.CLIENT,
                new DownloadInfo("https://example.invalid/old.jar", "a".repeat(40))));
        repository.save(original);
        Path target = repository.getLayout().getInstanceJarFile(id);
        Files.writeString(target, "custom client");
        GameInstanceManifest replacement = original.withDownloads(Map.of(DownloadType.CLIENT,
                new DownloadInfo("https://example.invalid/new.jar", "A".repeat(40))));

        assertTrue(createDependencyManager(repository).updateInstanceAsync(id,
                instance -> Task.completed(replacement)).test());

        assertEquals(replacement, repository.getInstance(id).getManifest());
        assertEquals("custom client", Files.readString(target));
    }

    /// A changed URL selects a replacement when neither client download declares a checksum.
    @Test
    public void testUpdateInstanceAsyncReplacesClientWithoutChecksum(@TempDir Path tempDirectory) throws Exception {
        TestRepository repository = new TestRepository(tempDirectory);
        GameInstanceID id = new GameInstanceID("instance");
        GameInstanceManifest original = new GameInstanceManifest(id).withDownloads(Map.of(DownloadType.CLIENT,
                new DownloadInfo("https://example.invalid/old.jar")));
        repository.save(original);
        Path target = repository.getLayout().getInstanceJarFile(id);
        Files.writeString(target, "old client");
        String newUrl = "https://example.invalid/new.jar";
        DefaultDependencyManager manager = createDependencyManager(repository);
        manager.getCacheRepository().cacheText(new UrlResponseInfo(200, WebURL.parse(newUrl),
                HttpHeaders.of(Map.of("etag", List.of("new-client"),
                        "cache-control", List.of("max-age=3600")), (name, value) -> true)), "new client");
        GameInstanceManifest replacement = original.withDownloads(Map.of(DownloadType.CLIENT, new DownloadInfo(newUrl)));

        assertTrue(manager.updateInstanceAsync(id, instance -> Task.completed(replacement)).test());

        assertEquals(replacement, repository.getInstance(id).getManifest());
        assertEquals("new client", Files.readString(target));
    }

    /// Client changes supplied only by patches are resolved before choosing the replacement JAR.
    @Test
    public void testUpdateInstanceAsyncResolvesClientPatch(@TempDir Path tempDirectory) throws Exception {
        TestRepository repository = new TestRepository(tempDirectory);
        GameInstanceID id = new GameInstanceID("instance");
        GameInstanceManifest original = new GameInstanceManifest(id);
        repository.save(original);
        Path target = repository.getLayout().getInstanceJarFile(id);
        Files.writeString(target, "old client");
        Path source = tempDirectory.resolve("new-client.jar");
        Files.writeString(source, "new client");
        String sha1 = DigestUtils.digestToString("SHA-1", source);
        DefaultDependencyManager manager = createDependencyManager(repository);
        manager.getCacheRepository().cacheFile(source, "SHA-1", sha1);
        GameInstanceManifest replacement = original.withPatches(List.of(GameInstancePatch.fromManifest(
                original.withDownloads(Map.of(DownloadType.CLIENT,
                        new DownloadInfo("https://example.invalid/client.jar", sha1))),
                GameComponentType.GAME.getPatchId(), "new-version", GameInstancePatch.PRIORITY_MC)));

        assertTrue(manager.updateInstanceAsync(id, instance -> Task.completed(replacement)).test());

        assertEquals(replacement, repository.getInstance(id).getManifest());
        assertEquals("new client", Files.readString(target));
    }

    /// Switching JAR ownership materializes an owned client but never replaces a referenced client.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void testUpdateInstanceAsyncSwitchesJarOwnership(boolean useOwnJar, @TempDir Path tempDirectory) throws Exception {
        TestRepository repository = new TestRepository(tempDirectory);
        GameInstanceID id = new GameInstanceID("instance");
        GameInstanceID sharedId = new GameInstanceID("shared");
        repository.save(new GameInstanceManifest(sharedId));
        Path sharedJar = repository.getLayout().getInstanceJarFile(sharedId);
        Files.writeString(sharedJar, "shared client");
        String sha1 = DigestUtils.digestToString("SHA-1", sharedJar);
        DownloadInfo download = new DownloadInfo("https://example.invalid/client.jar", sha1);
        GameInstanceManifest original = new GameInstanceManifest(id)
                .withJar(useOwnJar ? sharedId : id)
                .withDownloads(useOwnJar ? Map.of(DownloadType.CLIENT, download) : null);
        repository.save(original);
        Path target = repository.getLayout().getInstanceJarFile(id);
        Files.writeString(target, "custom client");
        DefaultDependencyManager manager = createDependencyManager(repository);
        manager.getCacheRepository().cacheFile(sharedJar, "SHA-1", sha1);
        GameInstanceManifest replacement = original.withJar(useOwnJar ? id : sharedId)
                .withDownloads(Map.of(DownloadType.CLIENT, download));

        assertTrue(manager.updateInstanceAsync(id, instance -> Task.completed(replacement)).test());

        assertEquals(useOwnJar ? "shared client" : "custom client", Files.readString(target));
        assertEquals("shared client", Files.readString(sharedJar));
        assertEquals(useOwnJar ? target : sharedJar, repository.getInstance(id).getInstanceJarFile());
    }

    /// A failed JAR lookup leaves both the old manifest and its client JAR intact.
    @Test
    public void testUpdateInstanceAsyncPreservesFilesWhenJarTaskFails(@TempDir Path tempDirectory) throws Exception {
        TestRepository repository = new TestRepository(tempDirectory);
        GameInstanceID id = new GameInstanceID("instance");
        GameInstanceManifest original = new GameInstanceManifest(id).withMainClass("original.Main");
        repository.save(original);
        Path manifestFile = repository.getLayout().getInstanceJson(id);
        String originalJson = Files.readString(manifestFile);
        Path target = repository.getLayout().getInstanceJarFile(id);
        Files.writeString(target, "original");

        GameInstanceManifest replacement = original.withDownloads(Map.of(DownloadType.CLIENT,
                new DownloadInfo("file:///missing-client.jar", "0".repeat(40))));
        Task<?> update = createDependencyManager(repository).updateInstanceAsync(id,
                instance -> Task.completed(replacement));
        assertFalse(update.test());

        assertEquals(original, repository.getInstance(id).getManifest());
        assertEquals(originalJson, Files.readString(manifestFile));
        assertEquals("original", Files.readString(target));
        try (DefaultGameRepositoryDraft draft = repository.openDraft()) {
            assertTrue(draft.isOpen());
        }
    }

    /// Publication failure rolls back both files after an asynchronous update stages a new JAR.
    @Test
    public void testUpdateInstanceAsyncRollsBackManifestAndJar(@TempDir Path tempDirectory) throws Exception {
        FailingRepository repository = new FailingRepository(tempDirectory.resolve("game"));
        GameInstanceID id = new GameInstanceID("instance");
        GameInstanceManifest original = new GameInstanceManifest(id).withMainClass("original.Main");
        repository.save(original);
        Path manifestFile = repository.getLayout().getInstanceJson(id);
        String originalJson = Files.readString(manifestFile);
        Path target = repository.getLayout().getInstanceJarFile(id);
        Files.writeString(target, "original");
        Path source = tempDirectory.resolve("replacement.jar");
        Files.writeString(source, "replacement");
        repository.failDraftPublish = true;

        DefaultDependencyManager manager = createDependencyManager(repository);
        String sha1 = DigestUtils.digestToString("SHA-1", source);
        Path cached = manager.getCacheRepository().cacheFile(source, "SHA-1", sha1);
        GameInstanceManifest replacement = original.withMainClass("updated.Main")
                .withDownloads(Map.of(DownloadType.CLIENT,
                        new DownloadInfo("https://example.invalid/client.jar", sha1)));
        Task<?> update = manager.updateInstanceAsync(id, instance -> Task.completed(replacement));
        assertFalse(update.test());

        assertEquals(original, repository.getInstance(id).getManifest());
        assertEquals(originalJson, Files.readString(manifestFile));
        assertEquals("original", Files.readString(target));
        assertEquals("replacement", Files.readString(source));
        assertEquals("replacement", Files.readString(cached));
        try (DefaultGameRepositoryDraft draft = repository.openDraft()) {
            assertTrue(draft.isOpen());
        }
    }

    /// Rejects an asynchronous update that attempts to create a different instance id.
    @Test
    public void testUpdateInstanceAsyncRejectsChangedId(@TempDir Path tempDirectory) throws Exception {
        TestRepository repository = new TestRepository(tempDirectory);
        GameInstanceID id = new GameInstanceID("instance");
        GameInstanceID otherId = new GameInstanceID("other");
        repository.save(new GameInstanceManifest(id).withMainClass("original.Main"));

        Task<?> update = createDependencyManager(repository).updateInstanceAsync(id, workingInstance ->
                Task.supplyAsync(() -> workingInstance.getManifest().withId(otherId)));
        assertFalse(update.test());

        assertEquals("original.Main", repository.getInstance(id).getManifest().mainClass());
        assertFalse(repository.hasInstance(otherId));
        try (DefaultGameRepositoryDraft ignored = repository.openDraft()) {
            assertTrue(ignored.isOpen());
        }
    }

    /// Releases the draft when the target disappears before the updater is invoked.
    @Test
    public void testUpdateInstanceAsyncAbortsDraftWhenTargetIsMissing(@TempDir Path tempDirectory) throws Exception {
        TestRepository repository = new TestRepository(tempDirectory);
        GameInstanceID id = new GameInstanceID("missing");

        Task<?> update = createDependencyManager(repository).updateInstanceAsync(id, workingInstance ->
                Task.completed(workingInstance.getManifest()));
        assertFalse(update.test());

        try (DefaultGameRepositoryDraft ignored = repository.openDraft()) {
            assertTrue(ignored.isOpen());
        }
    }

    /// Releases the draft when the updater throws before returning its task.
    @Test
    public void testUpdateInstanceAsyncAbortsDraftWhenUpdaterThrows(@TempDir Path tempDirectory) throws Exception {
        TestRepository repository = new TestRepository(tempDirectory);
        GameInstanceID id = new GameInstanceID("instance");
        repository.save(new GameInstanceManifest(id));

        Task<?> update = createDependencyManager(repository).updateInstanceAsync(id, workingInstance -> {
            throw new IOException("Simulated updater failure");
        });
        assertFalse(update.test());

        try (DefaultGameRepositoryDraft ignored = repository.openDraft()) {
            assertTrue(ignored.isOpen());
        }
    }

    /// Releases the draft if cancellation arrives before the updater's child task starts.
    @Test
    public void testUpdateInstanceAsyncAbortsDraftWhenCancelledBeforeUpdaterTaskRuns(@TempDir Path tempDirectory) throws Exception {
        TestRepository repository = new TestRepository(tempDirectory);
        GameInstanceID id = new GameInstanceID("instance");
        repository.save(new GameInstanceManifest(id));

        Task<?>[] ref = new Task<?>[1];
        Task<?> update = createDependencyManager(repository).updateInstanceAsync(id, workingInstance -> {
            Objects.requireNonNull(ref[0]).cancel();
            return Task.completed(workingInstance.getManifest());
        });
        ref[0] = update;
        assertFalse(update.test());
        assertTrue(update.isCancelled());

        try (DefaultGameRepositoryDraft ignored = repository.openDraft()) {
            assertTrue(ignored.isOpen());
        }
    }

    /// Creates a minimal server modpack manifest targeting Minecraft 1.20.1.
    private static ServerModpackManifest serverPackManifest(Path server) {
        return new ServerModpackManifest("pack", "author", "A", "", server.toUri().toString(),
                List.of(), List.of(new ServerModpackManifest.Addon(GameComponentType.GAME.getPatchId(), "1.20.1")));
    }

    /// Neither pre-submission cancellation nor a skipped build body may keep the repository reserved.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void testCancelledServerPackReleasesDraft(boolean beforeSubmission, @TempDir Path directory) throws Exception {
        TestRepository repository = new TestRepository(directory.resolve("game"));
        GameInstanceID id = new GameInstanceID("pack");
        Task<?> install = new ServerModpackRemoteInstallTask(createDependencyManager(repository),
                serverPackManifest(directory.resolve("server")), id);
        if (beforeSubmission) {
            install.cancel();
        } else {
            cancelAtFirstChild(install);
        }
        assertThrows(CancellationException.class, install::run);
        assertTrue(install.isCancelled());
        assertTrue(Files.notExists(repository.getLayout().getInstanceRoot(id)));
        try (DefaultGameRepositoryDraft draft = repository.openDraft()) {
            assertTrue(draft.isOpen());
        }
    }

    /// A cleanup error is reported alongside cancellation after the draft has been released.
    @Test
    public void testServerPackCleanupFailurePreservesCancellation(@TempDir Path directory) throws Exception {
        IllegalStateException cleanupFailure = new IllegalStateException("Simulated removal failure");
        TestRepository repository = new TestRepository(directory.resolve("game")) {
            /// Counts the reservation, cleanup, and subsequent verification attempts.
            private int draftAttempts;

            /// Simulates another writer preventing cleanup after the build stops.
            @Override
            public DefaultGameRepositoryDraft openDraft() {
                if (++draftAttempts == 2)
                    throw cleanupFailure;
                return super.openDraft();
            }
        };
        Task<?> install = new ServerModpackRemoteInstallTask(createDependencyManager(repository),
                serverPackManifest(directory.resolve("server")), new GameInstanceID("pack"));
        cancelAtFirstChild(install);
        CancellationException failure = assertThrows(CancellationException.class, install::run);
        assertTrue(install.isCancelled());
        assertTrue(List.of(failure.getSuppressed()).contains(cleanupFailure));
        try (DefaultGameRepositoryDraft draft = repository.openDraft()) {
            assertTrue(draft.isOpen());
        }
    }

    /// Cancels the installation before the first child enters its body.
    private static void cancelAtFirstChild(Task<?> install) {
        install.addTaskListener(new TaskListener() {
            /// Lets the installer acquire its draft before requesting cancellation.
            @Override
            public void onTaskStarted(Task<?> task, TaskStage.@Nullable Scope scope) {
                if (task != install)
                    install.cancel();
            }
        });
    }

    /// A queued update must not restore its backup over a replacement instance.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void testQueuedServerPackUpdateRejectsReplacedInstance(boolean beforeSubmission, @TempDir Path directory) throws Exception {
        TestRepository repository = new TestRepository(directory.resolve("game"));
        GameInstanceID id = new GameInstanceID("pack");
        repository.save(new GameInstanceManifest(id));
        DefaultGameInstance original = repository.getInstance(id);
        ServerModpackManifest manifest = serverPackManifest(directory.resolve("server"));
        JsonUtils.writeToJsonFile(repository.getLayout().getModpackConfigurationFile(id),
                new ModpackConfiguration<>(manifest, "Server", "pack", "A", manifest.getFiles()));
        Task<?> update = new ModpackUpdateTask(original,
                new ServerModpackRemoteInstallTask(createDependencyManager(repository), manifest, original));
        GameInstanceManifest replacement = new GameInstanceManifest(id).withMainClass("replacement");
        if (beforeSubmission) {
            repository.save(replacement);
        } else {
            update.addTaskListener(new TaskListener() {
                /// Replace the target after the wrapper's identity check but before reservation.
                @Override
                public void onTaskStarted(Task<?> task, TaskStage.@Nullable Scope scope) {
                    if (task instanceof ServerModpackRemoteInstallTask) {
                        try {
                            repository.save(replacement);
                        } catch (IOException failure) {
                            throw new UncheckedIOException(failure);
                        }
                    }
                }
            });
        }
        assertThrows(IllegalStateException.class, update::run);
        assertSame(replacement, repository.getInstanceManifest(id));
        assertTrue(repository.trashedNames.isEmpty());
        assertTrue(Files.notExists(repository.getBaseDirectory().resolve("backup")));
    }

    /// Rejecting a loader before any writes must leave the original instance and directory intact.
    @Test
    void invalidModrinthLoaderSkipsBackupAndRollback(@TempDir Path directory) throws Exception {
        TestRepository repository = new TestRepository(directory.resolve("game"));
        GameInstanceID id = new GameInstanceID("pack");
        repository.save(new GameInstanceManifest(id));
        DefaultGameInstance original = repository.getInstance(id);
        Task<?> update = modrinthUpdate(createDependencyManager(repository), original, directory,
                Map.of("minecraft", "1.20.1", "unknown-loader", "1"));

        IllegalStateException failure = assertThrows(IllegalStateException.class, update::run);
        assertEquals("Unsupported mod loader unknown-loader", failure.getMessage());
        assertSame(original, repository.getInstance(id));
        assertTrue(repository.trashedNames.isEmpty());
        assertTrue(Files.notExists(repository.getBaseDirectory().resolve("backup")));
        try (DefaultGameRepositoryDraft draft = repository.openDraft()) {
            assertTrue(draft.isOpen());
        }
    }

    /// Late cancellation cleans up the installer's own commit, leaving replacements untouched.
    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void cancelModrinthAtCompletion(boolean update, boolean replace, @TempDir Path directory) throws Exception {
        TestRepository repository = new TestRepository(directory.resolve("game"));
        GameInstanceID id = new GameInstanceID("pack");
        var manager = offlineGameManager(repository, directory);
        Task<?> install;
        if (update) {
            repository.save(new GameInstanceManifest(id).withMainClass("original"));
            install = modrinthUpdate(manager, repository.getInstance(id), directory, Map.of("minecraft", "1.20.1"));
        } else {
            var manifest = new ModrinthManifest("minecraft", 1, "1", "pack", null, List.of(), Map.of("minecraft", "1.20.1"));
            Path archive = writeModrinthArchive(directory, manifest);
            try (var zip = CompressingUtils.openZipFile(archive)) {
                install = ModrinthModpackProvider.INSTANCE.readManifest(zip, archive).getInstallTask(manager, archive, id, null, null);
            }
        }
        install.addTaskListener(new TaskListener() {
            /// Cancel between the last child publishing its result and the installer returning.
            @Override
            public void onTaskFinished(Task<?> task, TaskStage.@Nullable Scope scope, @Nullable Throwable failure) {
                if (task instanceof ModrinthCompletionTask && failure == null) {
                    if (replace) {
                        try {
                            repository.save(new GameInstanceManifest(id).withMainClass("replacement"));
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    }
                    install.cancel();
                }
            }
        });

        assertThrows(CancellationException.class, install::run);
        assertTrue(install.isCancelled());
        Path root = repository.getLayout().getInstanceRoot(id);
        assertEquals(update || replace, repository.hasInstance(id));
        assertEquals(update || replace, Files.exists(root));
        if (replace) {
            assertEquals("replacement", repository.getInstanceManifest(id).mainClass());
            assertTrue(repository.trashedNames.isEmpty());
        } else if (update) {
            assertEquals("original", repository.getInstanceManifest(id).mainClass());
            assertTrue(Files.notExists(root.resolve("override.txt")));
        }
    }

    /// Only a failure writing the index after commit should restore the original instance.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void testModpackCompletionAfterBuild(boolean failIndexWrite, @TempDir Path directory) throws Exception {
        TestRepository repository = new TestRepository(directory.resolve("game"));
        GameInstanceID id = new GameInstanceID("pack");
        repository.save(new GameInstanceManifest(id).withMainClass("original"));
        DefaultGameInstance original = repository.getInstance(id);
        Path index = original.getInstanceRoot().resolve("modrinth.index.json");
        if (failIndexWrite)
            Files.createDirectory(index);
        Task<?> update = modrinthUpdate(offlineGameManager(repository, directory), original, directory,
                Map.of("minecraft", "1.20.1"));

        if (failIndexWrite) {
            assertThrows(IOException.class, update::run);
            assertEquals("original", repository.getInstanceManifest(id).mainClass());
            assertTrue(Files.notExists(original.getInstanceRoot().resolve("override.txt")));
            assertEquals(1, repository.trashedNames.size());
        } else {
            update.run();
            assertTrue(Files.isRegularFile(index));
            assertTrue(Files.isRegularFile(original.getInstanceRoot().resolve("override.txt")));
            assertTrue(repository.trashedNames.isEmpty());
        }
    }

    /// Creates a local Modrinth archive and an update against the supplied instance.
    private static Task<?> modrinthUpdate(DefaultDependencyManager manager, DefaultGameInstance instance,
                                          Path directory, Map<String, String> dependencies) throws Exception {
        var provider = ModrinthModpackProvider.INSTANCE;
        var manifest = new ModrinthManifest("minecraft", 1, "1", "pack", null, List.of(), dependencies);
        JsonUtils.writeToJsonFile(instance.getLayout().getModpackConfigurationFile(instance.getId()),
                new ModpackConfiguration<>(manifest, provider.getName(), "pack", "1", List.of()));
        Path archive = writeModrinthArchive(directory, manifest);
        try (var zip = CompressingUtils.openZipFile(archive)) {
            return provider.createUpdateTask(manager, instance, archive, provider.readManifest(zip, archive), null);
        }
    }

    /// Writes a local Modrinth archive with a single override.
    private static Path writeModrinthArchive(Path directory, ModrinthManifest manifest) throws IOException {
        Path archive = directory.resolve("pack.mrpack");
        try (var zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            zip.putNextEntry(new ZipEntry("modrinth.index.json"));
            zip.write(JsonUtils.GSON.toJson(manifest).getBytes(StandardCharsets.UTF_8));
            zip.putNextEntry(new ZipEntry("overrides/override.txt"));
        }
        return archive;
    }

    /// Supplies a local game patch and cached client for an offline modpack build.
    private static DefaultDependencyManager offlineGameManager(TestRepository repository, Path directory) throws IOException {
        DefaultCacheRepository cache = new DefaultCacheRepository(directory.resolve("cache"));
        Path jar = directory.resolve("client.jar");
        writeVersionJar(jar, "1.20.1");
        String sha1 = DigestUtils.digestToString("SHA-1", jar);
        cache.cacheFile(jar, "SHA-1", sha1);
        var remote = new ComponentRemoteVersion(GameComponentType.GAME, GameVersionNumber.asGameVersion("1.20.1"),
                "1.20.1", null, ComponentRemoteVersion.Type.RELEASE, List.of()) {
            /// Supplies a patch that uses the cached client.
            @Override
            public Task<GameInstancePatch> getInstallTask(DefaultDependencyManager manager,
                                                          GameInstanceManifest manifest, Path modsDirectory) {
                return Task.completed(GameInstancePatch.fromManifest(manifest.withMainClass(GameComponentAnalyzer.VANILLA_MAIN)
                                .withDownloads(Map.of(DownloadType.CLIENT, new DownloadInfo("https://example.invalid/client.jar", sha1))),
                        GameComponentType.GAME.getPatchId(), getSelfVersion(), GameInstancePatch.PRIORITY_MC));
            }
        };
        return new DefaultDependencyManager(repository, new DownloadProvider() {
            /// Returns the local game version without consulting a remote catalog.
            @Override
            public Task<ComponentRemoteVersionList<?>> getVersionsAsync(GameComponentType type,
                                                                        @Nullable GameVersionNumber gameVersion, boolean refresh) {
                return Task.completed(ComponentRemoteVersionList.of(type, new TreeSet<>(List.of(remote))));
            }
        }, cache);
    }

    /// Writes a minimal client JAR whose version can be detected after committing and refreshing.
    private static void writeVersionJar(Path jar, String version) throws IOException {
        try (ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(jar))) {
            output.putNextEntry(new ZipEntry("version.json"));
            output.write(("{\"id\":\"" + version + "\"}").getBytes(StandardCharsets.UTF_8));
            output.closeEntry();
        }
    }

    /// Creates a dependency manager with a cache isolated inside the test repository.
    private static DefaultDependencyManager createDependencyManager(TestRepository repository) {
        DefaultCacheRepository cacheRepository =
                new DefaultCacheRepository(repository.getBaseDirectory().resolve("cache"));
        return new DefaultDependencyManager(repository, new TestDownloadProvider(cacheRepository), cacheRepository);
    }

    /// Minimal repository implementation for draft tests.
    @NotNullByDefault
    private static class TestRepository extends DefaultGameRepository {

        /// Names of the directories passed to [#moveToTrash(Path)].
        private final List<String> trashedNames = new ArrayList<>();

        /// Whether [#moveToTrash(Path)] succeeds.
        private boolean trashSucceeds = true;

        /// Creates a test repository rooted at `baseDirectory`.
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

        /// Records the directory and deletes it instead of using the system trash.
        @Override
        protected boolean moveToTrash(Path directory) {
            trashedNames.add(directory.getFileName().toString());
            if (!trashSucceeds) {
                return false;
            }
            try {
                FileUtils.deleteDirectory(directory);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return true;
        }
    }

    /// Repository that can fail draft publication before changing the published snapshot.
    @NotNullByDefault
    private static final class FailingRepository extends TestRepository {

        /// Whether the next draft publication should fail.
        private boolean failDraftPublish;

        /// Creates a failing test repository rooted at `baseDirectory`.
        ///
        /// @param baseDirectory the repository base directory
        private FailingRepository(Path baseDirectory) {
            super(baseDirectory);
        }

        /// {@inheritDoc}
        @Override
        void publishDraftSnapshot(
                DefaultGameRepositoryDraft draft,
                DefaultGameRepositorySnapshot newSnapshot) {
            if (failDraftPublish) {
                failDraftPublish = false;
                throw new IllegalStateException("Simulated publication failure");
            }
            super.publishDraftSnapshot(draft, newSnapshot);
        }
    }

    /// Minimal snapshot-bound instance implementation for draft tests.
    @NotNullByDefault
    private static final class TestGameInstance extends DefaultGameInstance {

        /// Creates a test instance.
        ///
        /// @param snapshot     the owning snapshot
        /// @param id           the instance id
        /// @param manifest     the stored manifest
        /// @param manifestFile the non-conventional manifest path, or `null`
        private TestGameInstance(
                DefaultGameRepositorySnapshot snapshot,
                GameInstanceID id,
                GameInstanceManifest manifest,
                @Nullable Path manifestFile) {
            super(snapshot, id, manifest, manifestFile);
        }

        /// Creates a test instance that may reuse compatible state.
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
    }
}
