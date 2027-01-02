// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.game;

import org.jackhuang.hmcl.addon.LocalAddonFile;
import org.jackhuang.hmcl.addon.mod.LocalModFile;
import org.jackhuang.hmcl.addon.mod.ModLoaderType;
import org.jackhuang.hmcl.addon.pack.resourcepack.ResourcePackFile;
import org.jackhuang.hmcl.addon.shader.ShaderLoaderType;
import org.jackhuang.hmcl.addon.shader.ShaderPackFile;
import org.jackhuang.hmcl.download.CacheRepository;
import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.DefaultGameBuilder;
import org.jackhuang.hmcl.download.forge.ForgeNewInstallTask;
import org.jackhuang.hmcl.download.game.GameDownloadTask;
import org.jackhuang.hmcl.download.game.GameVerificationFixTask;
import org.jackhuang.hmcl.download.game.LibraryDownloadTask;
import org.jackhuang.hmcl.image.ImageLoader;
import org.jackhuang.hmcl.modpack.Modpack;
import org.jackhuang.hmcl.modpack.ModpackArchive;
import org.jackhuang.hmcl.modpack.ModpackExportInfo;
import org.jackhuang.hmcl.modpack.curse.CurseCompletionTask;
import org.jackhuang.hmcl.modpack.mcbbs.McbbsModpackCompletionTask;
import org.jackhuang.hmcl.modpack.modrinth.ModrinthCompletionTask;
import org.jackhuang.hmcl.modpack.multimc.MultiMCInstanceConfiguration;
import org.jackhuang.hmcl.modpack.multimc.MultiMCModpackInstallTask;
import org.jackhuang.hmcl.modpack.server.ServerModpackCompletionTask;
import org.jackhuang.hmcl.modpack.server.ServerModpackExportTask;
import org.jackhuang.hmcl.task.Task;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
        CacheRepository cacheRepository = new CacheRepository(tempDirectory.resolve("cache"));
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
        var originalShaderPackManager = original.getShaderPackManager();

        TestGameInstance sameManifestCopy = original.withNewSnapshot(repository.newSnapshot());
        assertSame(original.cachedVersion(), sameManifestCopy.cachedVersion());
        assertNotSame(originalModManager, sameManifestCopy.getModManager());
        assertNotSame(originalResourcePackManager, sameManifestCopy.getResourcePackManager());
        assertNotSame(originalShaderPackManager, sameManifestCopy.getShaderPackManager());

        GameInstanceManifest newManifest = oldManifest.withJar(newJarId);
        TestGameInstance updated = original.withManifest(repository.newSnapshot(), newManifest);
        assertNull(updated.cachedVersion());
        assertNotSame(originalModManager, updated.getModManager());
        assertNotSame(originalResourcePackManager, updated.getResourcePackManager());
        assertNotSame(originalShaderPackManager, updated.getShaderPackManager());
        assertEquals(GameVersionNumber.asGameVersion("1.21.1"), updated.getVersion());
    }

    /// Mod icons use the declared entry name and forward all scaling options to the decoder.
    @Test
    public void testLocalModIconAndDeletion(@TempDir Path tempDirectory) throws IOException {
        var id = new GameInstanceID("instance");
        var instance = new TestRepository(tempDirectory).publish(id, new GameInstanceManifest(id));
        Path jar = Files.createDirectories(instance.getModsDirectory()).resolve("example.jar");
        try (var output = new ZipOutputStream(Files.newOutputStream(jar))) {
            writeZipEntry(output, "fabric.mod.json", """
                    {"id":"example","name":"Example Mod","version":"1.0","icon":"assets/example/logo.png"}
                    """);
            writeZipEntry(output, "assets/example/logo.png", "icon");
        }

        LocalAddonFile<?> mod = instance.getModManager().getLocalFiles().get(0);
        assertEquals("Example Mod", mod.getName());
        ImageLoader<String> loader = (input, fileName, width, height, preserveRatio, smooth) -> {
            assertEquals("logo.png", fileName);
            assertEquals(80, width);
            assertEquals(40, height);
            assertFalse(preserveRatio);
            assertTrue(smooth);
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        };
        assertEquals("icon", mod.loadIcon(loader, 80, 40, false, true));

        mod.delete();
        mod.delete();
        assertFalse(Files.exists(jar));
        Path unrelatedFile = Files.createFile(Files.createDirectory(jar).resolve("keep.txt"));
        assertThrows(IOException.class, mod::delete);
        assertTrue(Files.exists(unrelatedFile));
    }

    /// Fabric mods with size-map icons and Quilt mods omitting optional metadata fields still parse cleanly.
    @Test
    public void testFabricSizeMapIconAndQuiltOptionalMetadata(@TempDir Path tempDirectory) throws IOException {
        var id = new GameInstanceID("instance");
        var manifest = new GameInstanceManifest(id)
                .withLibraries(List.of(new Library("org.quiltmc", "quilt-loader", "0.28.1")));
        var instance = new TestRepository(tempDirectory).publish(id, manifest);
        Path modsDir = Files.createDirectories(instance.getModsDirectory());

        Path fabricJar = modsDir.resolve("fabric-map-icon.jar");
        try (var output = new ZipOutputStream(Files.newOutputStream(fabricJar))) {
            writeZipEntry(output, "fabric.mod.json", """
                    {
                      "schemaVersion": 1,
                      "id": "cera",
                      "name": "Cera",
                      "version": "1.2.0",
                      "icon": {
                        "64": "assets/cera/64.png",
                        "512": "assets/cera/512.png"
                      }
                    }
                    """);
            writeZipEntry(output, "assets/cera/512.png", "icon-512");
        }

        Path quiltJar = modsDir.resolve("quilt-minimal.jar");
        try (var output = new ZipOutputStream(Files.newOutputStream(quiltJar))) {
            writeZipEntry(output, "quilt.mod.json", """
                    {
                      "schema_version": 1,
                      "quilt_loader": {
                        "group": "org.example",
                        "id": "minimal_quilt",
                        "version": "0.5.0",
                        "metadata": {
                          "name": "Minimal Quilt",
                          "contributors": {
                            "Alice": ["Author", "Maintainer"]
                          },
                          "icon": {
                            "32": "assets/minimal/32.png"
                          }
                        }
                      }
                    }
                    """);
            writeZipEntry(output, "assets/minimal/32.png", "icon-32");
        }

        Path quiltNoMetaJar = modsDir.resolve("quilt-no-meta.jar");
        try (var output = new ZipOutputStream(Files.newOutputStream(quiltNoMetaJar))) {
            writeZipEntry(output, "quilt.mod.json", """
                    {
                      "schema_version": 1,
                      "quilt_loader": {
                        "group": "org.example",
                        "id": "bare_quilt",
                        "version": "1.0.0"
                      }
                    }
                    """);
        }

        var files = instance.getModManager().getLocalFiles();
        assertEquals(3, files.size());

        LocalModFile fabricMod = files.stream().filter(m -> "cera".equals(m.getId())).findFirst().orElseThrow();
        assertEquals(ModLoaderType.FABRIC, fabricMod.getModLoaderType());
        assertEquals("Cera", fabricMod.getName());
        assertEquals("1.2.0", fabricMod.getVersion());
        assertEquals("icon-512", fabricMod.loadIcon((in, name, w, h, ratio, smooth) -> {
            assertEquals("512.png", name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }));

        LocalModFile quiltMod = files.stream().filter(m -> "minimal_quilt".equals(m.getId())).findFirst().orElseThrow();
        assertEquals(ModLoaderType.QUILT, quiltMod.getModLoaderType());
        assertEquals("Minimal Quilt", quiltMod.getName());
        assertEquals("Alice (Author, Maintainer)", quiltMod.getAuthors());
        assertEquals("0.5.0", quiltMod.getVersion());
        assertEquals("icon-32", quiltMod.loadIcon((in, name, w, h, ratio, smooth) -> {
            assertEquals("32.png", name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }));

        LocalModFile bareQuilt = files.stream().filter(m -> "bare_quilt".equals(m.getId())).findFirst().orElseThrow();
        assertEquals(ModLoaderType.QUILT, bareQuilt.getModLoaderType());
        assertEquals("bare_quilt", bareQuilt.getName());
        assertEquals("1.0.0", bareQuilt.getVersion());
    }

    /// Directory and ZIP imports both accept lenient metadata and leave the source intact on deletion.
    @Test
    public void testLocalResourcePackImportAndDeletion(@TempDir Path tempDirectory) throws IOException {
        var id = new GameInstanceID("instance");
        var instance = new TestRepository(tempDirectory.resolve("game")).publish(id, new GameInstanceManifest(id));
        var manager = instance.getResourcePackManager();
        String metadata = """
                {"pack":{pack_format:15,description:'Example'}}
                """;
        Path folder = Files.createDirectory(tempDirectory.resolve("folder"));
        Files.writeString(folder.resolve("pack.mcmeta"), metadata);
        Files.writeString(folder.resolve("pack.png"), "icon");
        Path archive = tempDirectory.resolve("archive.zip");
        try (var output = new ZipOutputStream(Files.newOutputStream(archive))) {
            writeZipEntry(output, "pack.mcmeta", metadata);
            writeZipEntry(output, "pack.png", "icon");
        }

        manager.importResourcePack(folder);
        manager.importResourcePack(archive);
        ImageLoader<String> loader = (input, fileName, width, height, preserveRatio, smooth) -> {
            assertEquals("pack.png", fileName);
            assertEquals(64, width);
            assertEquals(64, height);
            assertTrue(preserveRatio);
            assertTrue(smooth);
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        };
        assertEquals(2, manager.getLocalFiles().size());
        for (ResourcePackFile pack : manager.getLocalFiles()) {
            assertEquals("Example", String.valueOf(pack.getDescription()));
            assertEquals(instance.getResourcePackDirectory(), pack.getFile().getParent());
            assertEquals(pack.getFileName(), pack.getName());
            assertEquals("icon", pack.loadIcon(loader));
            if (Files.isDirectory(pack.getFile())) {
                Files.delete(pack.getFile().resolve("pack.png"));
                assertNull(pack.loadIcon(loader));
            }
            pack.delete();
            pack.delete();
            assertFalse(Files.exists(pack.getFile()));
        }
        assertTrue(Files.exists(folder.resolve("pack.png")));
        assertTrue(Files.exists(archive));
    }

    /// Archives without a root metadata file must be rejected before copying and skipped on refresh.
    @ParameterizedTest
    @ValueSource(strings = {"shaders/example.fsh", "nested/pack.mcmeta", "pack.mcmeta/"})
    void rejectsArchivesWithoutRootPackMetadata(String entry, @TempDir Path directory) throws IOException {
        var id = new GameInstanceID("instance");
        var instance = new TestRepository(directory.resolve("game")).publish(id, new GameInstanceManifest(id));
        var manager = instance.getResourcePackManager();
        Path archive = directory.resolve("other.zip");
        try (var output = new ZipOutputStream(Files.newOutputStream(archive))) {
            writeZipEntry(output, entry, "");
        }

        assertFalse(ResourcePackFile.isFileResourcePack(archive));
        assertThrows(IllegalArgumentException.class, () -> manager.importResourcePack(archive));
        Path destination = manager.getDirectory().resolve("other.zip");
        assertFalse(Files.exists(destination));

        Files.createDirectories(manager.getDirectory());
        Files.copy(archive, destination);
        manager.refresh();
        assertTrue(manager.getLocalFiles().isEmpty());
    }

    /// A ZIP suffix alone must not allow a damaged archive to be copied into the instance.
    @Test
    void rejectsUnreadableResourcePackArchive(@TempDir Path directory) throws IOException {
        var id = new GameInstanceID("instance");
        var instance = new TestRepository(directory.resolve("game")).publish(id, new GameInstanceManifest(id));
        var manager = instance.getResourcePackManager();
        Path archive = Files.writeString(directory.resolve("broken.zip"), "not a ZIP");

        assertThrows(IllegalArgumentException.class, () -> manager.importResourcePack(archive));
        assertFalse(Files.exists(manager.getDirectory().resolve("broken.zip")));
    }

    /// Unparseable metadata leaves both kinds of pack visible with a compatibility warning.
    @Test
    void retainsResourcePacksWithInvalidMetadata(@TempDir Path directory) throws IOException {
        var id = new GameInstanceID("instance");
        var instance = new TestRepository(directory.resolve("game")).publish(id, new GameInstanceManifest(id));
        var manager = instance.getResourcePackManager();
        Path folder = Files.createDirectory(directory.resolve("folder"));
        Files.writeString(folder.resolve("pack.mcmeta"), "{");
        Path archive = directory.resolve("archive.ZIP");
        try (var output = new ZipOutputStream(Files.newOutputStream(archive))) {
            writeZipEntry(output, "pack.mcmeta", "{");
        }

        manager.importResourcePack(folder);
        manager.importResourcePack(archive);
        manager.refresh();
        @Unmodifiable List<ResourcePackFile> packs = manager.getLocalFiles();
        assertEquals(2, packs.size());
        for (var pack : packs) {
            assertNull(pack.getPackInfo());
            assertNull(pack.getDescription());
            assertEquals(ResourcePackFile.Compatibility.MISSING_PACK_META, pack.getCompatibility());
        }
    }

    /// Removing an imported shader directory deletes the entire copy and leaves the source intact.
    @Test
    public void testShaderPackFolderRemoval(@TempDir Path tempDirectory) throws IOException {
        var id = new GameInstanceID("instance");
        var instance = new TestRepository(tempDirectory.resolve("game")).publish(id, new GameInstanceManifest(id));
        var manager = instance.getShaderPackManager();
        Path source = tempDirectory.resolve("example");
        Path shaders = Files.createDirectories(source.resolve("shaders"));
        Files.writeString(shaders.resolve("pack.json"), "{}");

        manager.importShaderPack(source);
        var pack = manager.getLocalFiles().get(0);
        assertEquals(instance.getShadersDirectory().resolve("example"), pack.getFile());
        manager.removeShaderPacks(List.of(pack));

        assertTrue(manager.getLocalFiles().isEmpty());
        assertFalse(Files.exists(pack.getFile()));
        assertTrue(Files.exists(shaders.resolve("pack.json")));
    }

    /// An Aperture archive is identified by its root metadata and source directory.
    @Test
    void importsApertureShaderArchive(@TempDir Path directory) throws IOException {
        var id = new GameInstanceID("instance");
        var instance = new TestRepository(directory.resolve("game")).publish(id, new GameInstanceManifest(id));
        var manager = instance.getShaderPackManager();
        Path archive = directory.resolve("example.zip");
        try (var output = new ZipOutputStream(Files.newOutputStream(archive))) {
            writeZipEntry(output, "pack.json", """
                    {"name":"Example Pack","api":"1.0"}
                    """);
            writeZipEntry(output, "src/example.glsl", "");
        }

        assertTrue(ShaderPackFile.isFileShaderPack(archive));
        manager.importShaderPack(archive);
        var pack = manager.getLocalFiles().get(0);
        assertEquals(Set.of(ShaderLoaderType.APERTURE), pack.getPossibleLoaders());
        assertEquals("Example Pack", pack.getName());
        assertEquals("1.0", pack.getMeta().apertureApiVersion());
    }

    /// A nested shader directory leaves both loaders possible when metadata is missing or invalid.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void loadsNestedShadersWithoutValidMetadata(boolean malformed, @TempDir Path directory) throws IOException {
        var id = new GameInstanceID("instance");
        var instance = new TestRepository(directory.resolve("game")).publish(id, new GameInstanceManifest(id));
        var manager = instance.getShaderPackManager();
        Path archive = directory.resolve("example.zip");
        try (var output = new ZipOutputStream(Files.newOutputStream(archive))) {
            writeZipEntry(output, "nested/shaders/example.fsh", "");
            writeZipEntry(output, "nested/shaders/pack.png", "icon");
            if (malformed)
                writeZipEntry(output, "nested/shaders/pack.json", "{");
        }

        manager.importShaderPack(archive);
        var pack = manager.getLocalFiles().get(0);
        assertEquals(Set.of(ShaderLoaderType.OPTIFINE, ShaderLoaderType.IRIS), pack.getPossibleLoaders());
        assertEquals("example", pack.getName());
        ImageLoader<String> loader = (input, fileName, width, height, preserveRatio, smooth) ->
                new String(input.readAllBytes(), StandardCharsets.UTF_8);
        assertEquals("icon", pack.loadIcon(loader));
    }

    /// Installing a legacy Forge JAR restores its missing cached copy.
    @Test
    void restoresLegacyLibrary(@TempDir Path directory) throws Exception {
        var cache = new CacheRepository(directory);
        var manager = new DefaultDependencyManager(new TestRepository(directory.resolve("game")), new TestDownloadProvider(cache), cache);
        var artifact = new Artifact("example", "library", "1");
        Path source = directory.resolve("libraries").resolve(artifact.getPath());
        Files.createDirectories(source.getParent());
        String sha1 = DigestUtils.digestToString(CacheRepository.SHA1, "data".getBytes(StandardCharsets.UTF_8));
        String checksums = sha1.toUpperCase(Locale.ROOT) + " file.txt\r\n";
        try (var out = new ZipOutputStream(Files.newOutputStream(source))) {
            writeZipEntry(out, "file.txt", "data");
            writeZipEntry(out, "checksums.sha1", checksums);
        }
        String hash = DigestUtils.digestToString(CacheRepository.SHA1, checksums.getBytes(StandardCharsets.UTF_8));
        var library = new Library(artifact, directory.toUri().toString(), null, List.of(hash.toUpperCase(Locale.ROOT)),
                null, null, null, null, null);
        Path cached = cache.cacheLibrary(library, source, true);
        Files.delete(cached);

        Path installed = directory.resolve("game/library.jar");
        new LibraryDownloadTask(manager, installed, library).run();
        assertEquals(-1L, Files.mismatch(source, installed));
        Files.delete(source);
        assertEquals(cached, new CacheRepository(directory).getLibrary(library).orElseThrow());
    }

    /// A cached game download can be materialized at an explicit destination.
    @Test
    public void testGameDownloadMaterializesExplicitDestination(@TempDir Path tempDirectory)
            throws Exception {
        TestRepository repository = new TestRepository(tempDirectory.resolve("game"));
        CacheRepository cacheRepository =
                new CacheRepository(tempDirectory.resolve("cache"));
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
        CacheRepository cacheRepository = new CacheRepository(cacheDirectory);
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
        CacheRepository cacheRepository = new CacheRepository(tempDirectory.resolve("download-cache"));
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
        CacheRepository cacheRepository = new CacheRepository(tempDirectory.resolve("download-cache"));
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
        CacheRepository cacheRepository = new CacheRepository(tempDirectory.resolve("cache"));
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
        CacheRepository cacheRepository = new CacheRepository(tempDirectory.resolve("cache"));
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
        CacheRepository cacheRepository = new CacheRepository(tempDirectory.resolve("cache"));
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
        CacheRepository cacheRepository = new CacheRepository(tempDirectory.resolve("cache"));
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
        CacheRepository cacheRepository = new CacheRepository(tempDirectory.resolve("cache"));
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
        CacheRepository cacheRepository = new CacheRepository(tempDirectory.resolve("cache"));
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

    /// Cancellation as the export starts leaves a previously exported archive untouched.
    @Test
    public void testCancelledExportPreservesDestination(@TempDir Path tempDirectory) throws IOException {
        TestRepository repository = new TestRepository(tempDirectory.resolve("game"));
        GameInstanceID id = new GameInstanceID("instance");
        TestGameInstance instance = repository.publish(id, new GameInstanceManifest(id));
        Path archive = Files.writeString(tempDirectory.resolve("archive.zip"), "previous");
        Files.createDirectories(instance.getRunDirectory());
        Task<?> export = new ServerModpackExportTask(instance, new ModpackExportInfo(), archive);
        export.addTaskListener(new TaskListener() {
            /// Cancels after the executor has admitted the task.
            @Override
            public void onTaskStarted(Task<?> task, TaskStage.@Nullable Scope scope) {
                export.cancel();
            }
        });

        assertFalse(export.test());
        assertInstanceOf(CancellationException.class, export.exceptionNow());
        assertEquals("previous", Files.readString(archive));
    }

    /// Cancelling after writing entries discards only the temporary ZIP.
    @Test
    public void testCancelledArchiveWriteDiscardsTemporaryFile(@TempDir Path tempDirectory) throws IOException {
        Path archive = Files.writeString(tempDirectory.resolve("archive.zip"), "previous");
        AtomicBoolean cancelled = new AtomicBoolean();
        assertThrows(CancellationException.class, () -> ModpackArchive.write(cancelled::get, archive, (zip, isOutput) -> {
            zip.putTextFile("partial", "file.txt");
            assertEquals("previous", Files.readString(archive));
            cancelled.set(true);
        }));

        assertEquals("previous", Files.readString(archive));
        try (var files = Files.list(tempDirectory)) {
            assertEquals(List.of(archive), files.toList());
        }
    }

    /// Exporting into the input tree excludes both the old destination and the temporary archive.
    @Test
    public void testServerExportReplacesDestinationAfterClose(@TempDir Path tempDirectory) throws Exception {
        TestRepository repository = new TestRepository(tempDirectory.resolve("game"));
        GameInstanceID id = new GameInstanceID("instance");
        writeVersionJar(repository.getLayout().getInstanceJarFile(id), "1.20.1");
        TestGameInstance instance = repository.publish(id, new GameInstanceManifest(id));
        Path run = Files.createDirectories(instance.getRunDirectory());
        Files.writeString(run.resolve("included.txt"), "included");
        Path archive = Files.writeString(run.resolve("archive.zip"), "previous");
        ModpackExportInfo info = new ModpackExportInfo().setName("example").setVersion("1")
                .setAuthor("author").setDescription("").setFileApi("");

        new ServerModpackExportTask(instance, info, archive).run();

        try (ZipFile zip = new ZipFile(archive.toFile())) {
            assertNotNull(zip.getEntry("server-manifest.json"));
            assertNotNull(zip.getEntry("overrides/included.txt"));
            assertNull(zip.getEntry("overrides/archive.zip"));
            assertFalse(zip.stream().anyMatch(entry -> entry.getName().contains(".hmcl-export-")));
        }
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
        CacheRepository cacheRepository = new CacheRepository(tempDirectory.resolve("cache"));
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
    private static final class TestRepository extends DefaultGameRepository {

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
                CacheRepository cacheRepository) {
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
