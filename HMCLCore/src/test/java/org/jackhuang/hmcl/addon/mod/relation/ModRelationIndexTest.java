// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.relation;

import org.jackhuang.hmcl.addon.mod.parse.JarNode;
import org.jackhuang.hmcl.addon.mod.parse.JarParser;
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

/// Verifies judging what the installed mods provide and what they require.
@NotNullByDefault
final class ModRelationIndexTest {

    /// Where the test writes the jars it indexes.
    @TempDir
    Path tempDir;

    /// A dependency on a jar embedded in the same file is satisfied by that jar.
    @Test
    void satisfiesDependencyInsideFile() throws IOException {
        Path host = write("host.jar", Map.of(
                "fabric.mod.json", text("""
                        {"schemaVersion":1,"id":"host","version":"1.0",
                         "jars":[{"file":"META-INF/jars/lib.jar"}],
                         "depends":{"lib":">=1.0.0"}}
                        """),
                "META-INF/jars/lib.jar", fabricJar("""
                        {"schemaVersion":1,"id":"lib","version":"1.5"}
                        """)));

        ModRelationIndex index = ModRelationIndex.builder("1.20.1").file(host, true, parse(host)).build();
        DependencyIssue issue = issueOf(index, "lib");

        assertEquals(DependencyStatus.SATISFIED_IN_FILE, issue.status());
        assertEquals("1.5", issue.providerVersion());
        assertFalse(issue.isProblem());
        assertTrue(index.isComplete());
    }

    /// A dependency on another installed file is satisfied by that file.
    @Test
    void satisfiesDependencyFromInstalledFile() throws IOException {
        Path lib = write("lib.jar", fabricJar("""
                {"schemaVersion":1,"id":"lib","version":"1.2"}
                """));
        Path host = write("host.jar", fabricJar("""
                {"schemaVersion":1,"id":"host","version":"1.0","depends":{"lib":">=1.0"}}
                """));

        ModRelationIndex index = ModRelationIndex.builder("1.20.1")
                .file(host, true, parse(host))
                .file(lib, true, parse(lib))
                .build();

        assertEquals(DependencyStatus.SATISFIED_BY_INSTALLED, issueOf(index, "lib").status());
    }

    /// A provider outside the declared range is reported as a version mismatch.
    @Test
    void reportsVersionMismatch() throws IOException {
        Path lib = write("lib.jar", fabricJar("""
                {"schemaVersion":1,"id":"lib","version":"1.2"}
                """));
        Path host = write("host.jar", fabricJar("""
                {"schemaVersion":1,"id":"host","version":"1.0","depends":{"lib":">=2.0"}}
                """));

        ModRelationIndex index = ModRelationIndex.builder("1.20.1")
                .file(host, true, parse(host))
                .file(lib, true, parse(lib))
                .build();

        DependencyIssue issue = issueOf(index, "lib");
        assertEquals(DependencyStatus.VERSION_MISMATCH, issue.status());
        assertEquals("1.2", issue.providerVersion());
        assertTrue(issue.isProblem());
        assertEquals(1, index.getProblems().size());
    }

    /// A required dependency nothing provides is reported as missing.
    @Test
    void reportsMissingDependency() throws IOException {
        Path host = write("host.jar", fabricJar("""
                {"schemaVersion":1,"id":"host","version":"1.0","depends":{"absent":">=1.0"}}
                """));

        ModRelationIndex index = ModRelationIndex.builder("1.20.1").file(host, true, parse(host)).build();

        assertEquals(DependencyStatus.MISSING, issueOf(index, "absent").status());
        assertTrue(issueOf(index, "absent").isProblem());
    }

    /// A provider of another loader family cannot serve the dependency.
    @Test
    void reportsLoaderMismatch() throws IOException {
        Path forgeMod = write("forge.jar", zip(Map.of("META-INF/mods.toml", text("""
                modLoader = "javafml"
                [[mods]]
                modId = "forgemod"
                version = "1.0"
                """))));
        Path host = write("host.jar", fabricJar("""
                {"schemaVersion":1,"id":"host","version":"1.0","depends":{"forgemod":"*"}}
                """));

        ModRelationIndex index = ModRelationIndex.builder("1.20.1")
                .file(host, true, parse(host))
                .file(forgeMod, true, parse(forgeMod))
                .build();

        assertEquals(DependencyStatus.LOADER_MISMATCH, issueOf(index, "forgemod").status());
    }

    /// The game version itself provides the game dependency, and only when the range accepts it.
    @Test
    void checksGameVersion() throws IOException {
        Path host = write("host.jar", fabricJar("""
                {"schemaVersion":1,"id":"host","version":"1.0","depends":{"minecraft":"1.20.1"}}
                """));

        ModRelationIndex matching = ModRelationIndex.builder("1.20.1").file(host, true, parse(host)).build();
        assertEquals(DependencyStatus.SATISFIED_BY_INSTALLED, issueOf(matching, "minecraft").status());

        ModRelationIndex other = ModRelationIndex.builder("1.21").file(host, true, parse(host)).build();
        assertEquals(DependencyStatus.VERSION_MISMATCH, issueOf(other, "minecraft").status());
    }

    /// A disabled file provides nothing, because the loader does not load it.
    @Test
    void ignoresDisabledFiles() throws IOException {
        Path lib = write("lib.jar", fabricJar("""
                {"schemaVersion":1,"id":"lib","version":"1.2"}
                """));
        Path host = write("host.jar", fabricJar("""
                {"schemaVersion":1,"id":"host","version":"1.0","depends":{"lib":"*"}}
                """));

        ModRelationIndex index = ModRelationIndex.builder("1.20.1")
                .file(host, true, parse(host))
                .file(lib, false, parse(lib))
                .build();

        assertEquals(DependencyStatus.MISSING, issueOf(index, "lib").status());
    }

    /// A file that could not be read keeps the index from claiming completeness.
    @Test
    void marksIncompleteScan() {
        ModRelationIndex index = ModRelationIndex.builder("1.20.1")
                .file(tempDir.resolve("broken.jar"), true, null)
                .build();

        assertFalse(index.isComplete());
        assertTrue(index.getFiles().isEmpty());
    }

    /// Two mods that refuse each other are reported once.
    @Test
    void reportsConflictsOnce() throws IOException {
        Path first = write("first.jar", fabricJar("""
                {"schemaVersion":1,"id":"first","version":"1.0","breaks":{"second":"*"}}
                """));
        Path second = write("second.jar", fabricJar("""
                {"schemaVersion":1,"id":"second","version":"1.0","breaks":{"first":"*"}}
                """));

        ModRelationIndex index = ModRelationIndex.builder("1.20.1")
                .file(first, true, parse(first))
                .file(second, true, parse(second))
                .build();

        assertEquals(1, index.getConflicts().size());
        assertTrue(index.getConflicts().get(0).isIncompatible());
    }

    /// Copies embedded for another game version are superseded by the copy the game selects.
    @Test
    void selectsEmbeddedCopyForGameVersion() throws IOException {
        Path host = write("host.jar", Map.of(
                "fabric.mod.json", text("""
                        {"schemaVersion":1,"id":"host","version":"1.0",
                         "jars":[{"file":"lib-1.jar"},{"file":"lib-2.jar"}],
                         "depends":{"lib":">=2.0"}}
                        """),
                "lib-1.jar", fabricJar("""
                        {"schemaVersion":1,"id":"lib","version":"1.0.0","depends":{"minecraft":"1.20.1"}}
                        """),
                "lib-2.jar", fabricJar("""
                        {"schemaVersion":1,"id":"lib","version":"2.0.0","depends":{"minecraft":"1.21"}}
                        """)));

        ModRelationIndex index = ModRelationIndex.builder("1.21").file(host, true, parse(host)).build();

        assertEquals(1, index.getBundles().size());
        MultiVersionBundle bundle = index.getBundles().get(0);
        assertEquals("lib", bundle.modId());
        assertEquals(2, bundle.copies().size());
        assertEquals("lib-2.jar", Objects.requireNonNull(bundle.selected()).getPath());

        DependencyIssue issue = issueOf(index, "lib");
        assertEquals(DependencyStatus.SATISFIED_IN_FILE, issue.status());
        assertEquals("2.0.0", issue.providerVersion());

        // The copy that does not load must not report its own game version requirement as a problem.
        assertTrue(index.getProblems().isEmpty(), () -> "Unexpected problems: " + index.getProblems());
    }

    /// The files that satisfy another file's requirement are reported as its providers.
    @Test
    void reportsDependentsOfFiles() throws IOException {
        Path lib = write("lib.jar", fabricJar("""
                {"schemaVersion":1,"id":"lib","version":"1.2"}
                """));
        Path host = write("host.jar", fabricJar("""
                {"schemaVersion":1,"id":"host","version":"1.0","depends":{"lib":">=1.0"}}
                """));

        ModRelationIndex index = ModRelationIndex.builder("1.20.1")
                .file(host, true, parse(host))
                .file(lib, true, parse(lib))
                .build();

        List<DependencyIssue> dependents = index.getDependents(Set.of(lib));
        assertEquals(1, dependents.size());
        assertEquals("host", dependents.get(0).declaringMod().getId());
        assertEquals(lib, dependents.get(0).providerFile());

        assertTrue(index.getDependents(Set.of(host)).isEmpty());
        assertTrue(index.getDependents(Set.of()).isEmpty());
    }

    /// Returns the first issue declaring the given dependency.
    private static DependencyIssue issueOf(ModRelationIndex index, String modId) {
        return index.getIssues().stream()
                .filter(issue -> issue.dependency().modId().equals(modId))
                .findFirst()
                .orElseThrow(() -> new AssertionError("No dependency on " + modId + " in " + index.getIssues()));
    }

    /// Parses the jar written at the given path.
    private static JarNode parse(Path file) throws IOException {
        return JarParser.DEFAULT.parse(file);
    }

    /// Writes the jar into the temporary directory.
    private Path write(String name, byte[] content) throws IOException {
        Path file = tempDir.resolve(name);
        Files.write(file, content);
        return file;
    }

    /// Writes the entries as a jar into the temporary directory.
    private Path write(String name, Map<String, byte[]> entries) throws IOException {
        return write(name, zip(entries));
    }

    /// Encodes a Fabric mod jar declaring the given metadata.
    private static byte[] fabricJar(String json) throws IOException {
        return zip(Map.of("fabric.mod.json", text(json)));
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
