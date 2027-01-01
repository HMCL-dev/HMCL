// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.parse;

import org.jackhuang.hmcl.addon.mod.ModLoaderType;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/// Verifies reading mod files and the jars embedded in them.
@NotNullByDefault
final class JarParserTest {

    /// Where the test writes the jars it parses.
    @TempDir
    Path tempDir;

    /// A Fabric mod and the jar it embeds are both read.
    @Test
    void readsFabricModAndEmbeddedJar() throws IOException {
        byte[] api = zip(Map.of("fabric.mod.json", text("""
                {"schemaVersion":1,"id":"fabric-api","version":"1.0.0","name":"Fabric API"}
                """)));
        Path file = write("testmod.jar", zip(Map.of(
                "fabric.mod.json", text("""
                        {"schemaVersion":1,"id":"testmod","version":"2.0","name":"Test Mod",
                         "jars":[{"file":"META-INF/jars/api.jar"}],
                         "depends":{"minecraft":"1.21","fabric-api":"*"}}
                        """),
                "META-INF/jars/api.jar", api)));

        JarNode root = JarParser.DEFAULT.parse(file);

        assertEquals(1, root.getMods().size());
        assertEquals("testmod", root.getMods().get(0).getId());
        assertTrue(root.getProblems().isEmpty());

        assertEquals(1, root.getChildren().size());
        JarNode nested = root.getChildren().get(0);
        assertEquals(1, nested.getDepth());
        assertEquals("fabric-api", nested.getMods().get(0).getId());
        assertEquals(Set.of(JiJSource.FABRIC), nested.getSources());
        assertTrue(nested.getFullPath().endsWith("testmod.jar!/META-INF/jars/api.jar"));
    }

    /// Jars below the configured depth are listed without being opened.
    @Test
    void listsButDoesNotOpenBeyondMaxDepth() throws IOException {
        byte[] deepest = zip(Map.of("fabric.mod.json", text("""
                {"schemaVersion":1,"id":"deepest","version":"1.0"}
                """)));
        byte[] middle = zip(Map.of(
                "fabric.mod.json", text("""
                        {"schemaVersion":1,"id":"middle","version":"1.0","jars":[{"file":"deepest.jar"}]}
                        """),
                "deepest.jar", deepest));
        Path file = write("shallow.jar", zip(Map.of(
                "fabric.mod.json", text("""
                        {"schemaVersion":1,"id":"root","version":"1.0","jars":[{"file":"middle.jar"}]}
                        """),
                "middle.jar", middle)));

        JarNode root = new JarParser(JarParserOptions.builder().maxDepth(1).build()).parse(file);

        assertEquals(1, root.getChildren().size());
        assertEquals("middle", root.getChildren().get(0).getMods().get(0).getId());
        JarNode listed = root.getChildren().get(0).getChildren().get(0);
        assertEquals("deepest.jar", listed.getPath());
        assertEquals(2, listed.getDepth());
        assertTrue(listed.getMods().isEmpty());
        assertTrue(listed.getChildren().isEmpty());
    }

    /// A broken embedded jar is reported without hiding the mod that declares it.
    @Test
    void recordsCorruptEmbeddedJar() throws IOException {
        Path file = write("broken.jar", zip(Map.of(
                "fabric.mod.json", text("""
                        {"schemaVersion":1,"id":"broken","version":"1.0","jars":[{"file":"bad.jar"}]}
                        """),
                "bad.jar", text("this is not an archive"))));

        JarNode root = JarParser.DEFAULT.parse(file);

        assertEquals("broken", root.getMods().get(0).getId());
        assertTrue(root.getProblems().stream().anyMatch(problem -> problem.kind() == JarProblemKind.CORRUPT),
                () -> "Expected a corrupt problem, got " + root.getProblems());
        assertEquals(1, root.getChildren().size());
        assertTrue(root.getChildren().get(0).getMods().isEmpty());
    }

    /// A missing declared jar is reported and listed.
    @Test
    void recordsMissingEmbeddedJar() throws IOException {
        Path file = write("missing.jar", zip(Map.of("fabric.mod.json", text("""
                {"schemaVersion":1,"id":"missing","version":"1.0","jars":[{"file":"META-INF/jars/absent.jar"}]}
                """))));

        JarNode root = JarParser.DEFAULT.parse(file);

        assertTrue(root.getProblems().stream().anyMatch(problem -> problem.kind() == JarProblemKind.MISSING_ENTRY));
        assertEquals("META-INF/jars/absent.jar", root.getChildren().get(0).getPath());
    }

    /// Metadata that cannot be parsed is reported and does not abort the jar.
    @Test
    void recordsMalformedMetadata() throws IOException {
        Path file = write("malformed.jar", zip(Map.of(
                "fabric.mod.json", text("{not json"),
                "mcmod.info", text("""
                        [{"modid":"forgeonly","name":"Forge Only","version":"1.0"}]
                        """))));

        JarNode root = JarParser.DEFAULT.parse(file);

        assertTrue(root.getProblems().stream().anyMatch(problem -> problem.kind() == JarProblemKind.MALFORMED_METADATA));
        assertEquals("forgeonly", root.getMods().get(0).getId());
    }

    /// A TOML file is kept readable even when it uses inline tables and lines TOML rejects.
    ///
    /// Real mod metadata contains both, and discarding the file would hide a mod the game loads.
    @Test
    void toleratesSloppyModsToml() throws IOException {
        Path file = write("sloppy.jar", zip(Map.of(
                "META-INF/neoforge.mods.toml", text("""
                        modLoader = 'javafml'
                        loaderVersion = '[1,)'
                        ${template} = 'left over from the build'
                        mods = [
                            { modId = 'sloppy', version = '1.0', displayName = 'Sloppy', authors = ['A', 'B'] },
                        ]

                        [[dependencies.sloppy]]
                        modId = 'neoforge'
                        versionRange = '[21,)'
                        type = 'required'
                        """))));

        JarNode root = JarParser.DEFAULT.parse(file);

        assertTrue(root.getProblems().isEmpty(), () -> "Unexpected problems: " + root.getProblems());
        ModInfo mod = root.getMods().get(0);
        assertEquals("sloppy", mod.getId());
        assertEquals(ModLoaderType.NEO_FORGE, mod.getLoader());
        assertEquals("1.0", mod.getVersion());
        assertEquals(List.of("A", "B"), mod.getAuthors());
        assertEquals(1, mod.getDependencies().size());
    }

    /// Scanning can be reduced to the metadata of the file itself.
    @Test
    void skipsEmbeddedJarsWhenDisabled() throws IOException {
        Path file = write("flat.jar", zip(Map.of(
                "fabric.mod.json", text("""
                        {"schemaVersion":1,"id":"flat","version":"1.0","jars":[{"file":"META-INF/jars/api.jar"}]}
                        """),
                "META-INF/jars/api.jar", zip(Map.of("fabric.mod.json", text("{\"id\":\"api\",\"version\":\"1\"}"))))));

        JarNode root = new JarParser(JarParserOptions.builder().scanNestedJars(false).build()).parse(file);

        assertTrue(root.getChildren().isEmpty());
        assertEquals("flat", root.getMods().get(0).getId());
    }

    /// Undeclared jars are listed only when asked for.
    @Test
    void listsUndeclaredJarsOnDemand() throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("fabric.mod.json", text("""
                {"schemaVersion":1,"id":"declared","version":"1.0"}
                """));
        entries.put("extra/library.jar", zip(Map.of("META-INF/MANIFEST.MF", text("Manifest-Version: 1.0\n"))));
        Path file = write("extra.jar", zip(entries));

        assertTrue(JarParser.DEFAULT.parse(file).getChildren().isEmpty());

        JarNode root = new JarParser(JarParserOptions.builder().includeUndeclaredJars(true).build()).parse(file);
        assertEquals(1, root.getChildren().size());
        assertEquals("extra/library.jar", root.getChildren().get(0).getPath());
        assertTrue(root.getChildren().get(0).getSources().isEmpty());
    }

    /// Forge metadata resolves its jar version placeholder from the manifest.
    @Test
    void resolvesJarVersionPlaceholder() throws IOException {
        Path file = write("forge.jar", zip(Map.of(
                "META-INF/MANIFEST.MF", text("Manifest-Version: 1.0\nImplementation-Version: 1.2.3\n"),
                "META-INF/mods.toml", text("""
                        modLoader = "javafml"
                        loaderVersion = "[47,)"
                        [[mods]]
                        modId = "forgemod"
                        version = "${file.jarVersion}"
                        displayName = "Forge Mod"
                        authors = "someone"
                        [[dependencies.forgemod]]
                        modId = "forge"
                        mandatory = true
                        versionRange = "[47,)"
                        side = "BOTH"
                        """))));

        JarNode root = JarParser.DEFAULT.parse(file);
        ModInfo mod = root.getMods().get(0);

        assertEquals("1.2.3", mod.getVersion());
        assertEquals(ModLoaderType.FORGE, mod.getLoader());
        assertEquals(List.of("someone"), mod.getAuthors());
        assertTrue(mod.getDependencies().stream().anyMatch(dependency ->
                dependency.modId().equals("forge") && dependency.kind() == DependencyKind.REQUIRED));
    }

    /// A jar declaring the same mod for Forge and NeoForge yields one mod per loader, NeoForge first.
    @Test
    void readsForgeAndNeoForgeMetadataSeparately() throws IOException {
        Path file = write("neo.jar", zip(Map.of(
                "META-INF/neoforge.mods.toml", text("""
                        modLoader = "javafml"
                        [[mods]]
                        modId = "neomod"
                        version = "1.0"
                        displayName = "Neo Mod"
                        """),
                "META-INF/mods.toml", text("""
                        modLoader = "javafml"
                        [[mods]]
                        modId = "neomod"
                        version = "1.0"
                        displayName = "Old Name"
                        """))));

        List<ModInfo> mods = JarParser.DEFAULT.parse(file).getMods();

        assertEquals(2, mods.size());
        assertEquals(ModLoaderType.NEO_FORGE, mods.get(0).getLoader());
        assertEquals("Neo Mod", mods.get(0).getName());
        assertEquals(ModLoaderType.FORGE, mods.get(1).getLoader());
        assertEquals("Old Name", mods.get(1).getName());
    }

    /// Two formats describing the same mod for the same loader are merged, the first one winning.
    @Test
    void mergesMetadataOfSameLoader() throws IOException {
        Path file = write("dual.jar", zip(Map.of(
                "META-INF/mods.toml", text("""
                        modLoader = "javafml"
                        [[mods]]
                        modId = "dual"
                        version = "2.0"
                        displayName = "From TOML"
                        """),
                "mcmod.info", text("""
                        [{"modid":"dual","name":"From mcmod.info","description":"described later"}]
                        """))));

        List<ModInfo> mods = JarParser.DEFAULT.parse(file).getMods();

        assertEquals(1, mods.size());
        assertEquals("From TOML", mods.get(0).getName());
        assertEquals("described later", mods.get(0).getDescription());
    }

    /// `mcmod.info` becomes a Forge mod whose `mcversion` is a required dependency on the game.
    @Test
    void readsMcmodInfo() throws IOException {
        Path file = write("legacy.jar", zip(Map.of("mcmod.info", text("""
                [{"modid":"legacy","name":"Legacy Mod","version":"1.0","mcversion":"1.12.2",
                  "authorList":["someone"],"dependencies":["other@[1.0,)"]}]
                """))));

        ModInfo mod = JarParser.DEFAULT.parse(file).getMods().get(0);

        assertEquals(ModLoaderType.FORGE, mod.getLoader());
        assertTrue(mod.getDependencies().stream().anyMatch(dependency ->
                dependency.modId().equals("minecraft") && "1.12.2".equals(dependency.versionRange())));
        assertTrue(mod.getDependencies().stream().anyMatch(dependency ->
                dependency.modId().equals("other") && "[1.0,)".equals(dependency.versionRange())));
    }

    /// A LiteLoader mod keeps its loader, and the `mcmod.info` next to it only describes it.
    @Test
    void mergesLiteLoaderModWithMcmodInfo() throws IOException {
        Path file = write("lite.jar", zip(Map.of(
                "litemod.json", text("""
                        {"name":"lItem","version":"1.0","mcversion":"1.12.2","author":"someone"}
                        """),
                "mcmod.info", text("""
                        [{"modid":"lItem","description":"A LiteLoader mod"}]
                        """))));

        List<ModInfo> mods = JarParser.DEFAULT.parse(file).getMods();

        assertEquals(1, mods.size());
        assertEquals(ModLoaderType.LITE_LOADER, mods.get(0).getLoader());
        assertEquals("A LiteLoader mod", mods.get(0).getDescription());
    }

    /// JarJar declarations keep their Maven coordinates.
    @Test
    void readsJarJarCoordinates() throws IOException {
        Path file = write("jarjar.jar", zip(Map.of(
                "META-INF/jarjar/metadata.json", text("""
                        {"jars":[{"identifier":{"group":"org.example","artifact":"library","version":"2.0"},
                                  "path":"META-INF/jarjar/library-2.0.jar","isObfuscated":false}]}
                        """),
                "META-INF/jarjar/library-2.0.jar",
                zip(Map.of("META-INF/MANIFEST.MF", text("Manifest-Version: 1.0\n"))))));

        JarNode nested = JarParser.DEFAULT.parse(file).getChildren().get(0);

        assertEquals(Set.of(JiJSource.JAR_JAR), nested.getSources());
        assertEquals(new MavenArtifact("org.example", "library", "2.0"), nested.getArtifact());
    }

    /// A batch reports a broken file without hiding the others.
    @Test
    void isolatesBatchFailures() throws IOException {
        Path good = write("good.jar", zip(Map.of("fabric.mod.json", text("{\"id\":\"good\",\"version\":\"1\"}"))));
        Path bad = write("bad.jar", text("not an archive"));

        List<JarParseResult> results = JarParser.DEFAULT.parseAll(List.of(good, bad));

        assertEquals(2, results.size());
        assertTrue(results.get(0).isSucceeded());
        assertFalse(results.get(1).isSucceeded());
        assertNotNull(results.get(1).error());
    }

    /// Writes the jar into the temporary directory.
    private Path write(String name, byte[] content) throws IOException {
        Path file = tempDir.resolve(name);
        Files.write(file, content);
        return file;
    }

    /// Encodes the text as UTF-8.
    private static byte[] text(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    /// Packs the entries into a zip archive.
    private static byte[] zip(Map<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(output)) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(Objects.requireNonNull(entry.getKey())));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
        }
        return output.toByteArray();
    }
}
