// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.game;

import org.jackhuang.hmcl.modpack.Modpack;
import org.jackhuang.hmcl.modpack.UnsupportedModpackException;
import org.jackhuang.hmcl.util.io.Zipper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/// Tests for [ModpackHelper#resolveModpackArchive] unwrapping special packagings.
public final class ModpackHelperResolveModpackArchiveTest {

    @TempDir
    Path tempDir;

    /// Creates an archive at `file` whose entries are written by `writer`.
    private Path createZip(Path file, ThrowingConsumer<Zipper> writer) throws IOException {
        try (Zipper zipper = new Zipper(file)) {
            writer.accept(zipper);
        }
        return file;
    }

    /// Writes an entry whose content is the given text.
    private static void putText(Zipper zipper, String entryName, String text) throws IOException {
        try (var out = zipper.putStream(entryName)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    /// Writes the entries of a minimal Mcbbs modpack below the given prefix.
    private static void putMcbbsModpack(Zipper zipper, String prefix) throws IOException {
        putText(zipper, prefix + "mcbbs.packmeta",
                "{\"manifestType\":\"minecraftModpack\",\"manifestVersion\":1,\"name\":\"Test\","
                        + "\"addons\":[{\"id\":\"game\",\"version\":\"1.20.1\"}]}");
        putText(zipper, prefix + "minecraft/mods/some-mod.jar", "dummy");
    }

    @Test
    public void testPlainModpackUnchanged() throws IOException, UnsupportedModpackException, ManuallyCreatedModpackException {
        Path file = createZip(tempDir.resolve("plain.zip"), zipper -> putMcbbsModpack(zipper, ""));

        assertSame(file, ModpackHelper.resolveModpackArchive(file));
    }

    @Test
    public void testNestedArchive() throws IOException, UnsupportedModpackException, ManuallyCreatedModpackException {
        Path inner = createZip(tempDir.resolve("inner.zip"), zipper -> putMcbbsModpack(zipper, ""));
        Path wrapper = createZip(tempDir.resolve("wrapper.zip"), zipper -> {
            zipper.putFile(inner, "pack/Pack.zip");
            putText(zipper, "说明.txt", "readme");
        });

        Path resolved = ModpackHelper.resolveModpackArchive(wrapper);
        assertNotEquals(wrapper, resolved);

        Modpack modpack = ModpackHelper.readModpackManifest(resolved);
        assertEquals("Test", modpack.getName());
    }

    @Test
    public void testSingleRootFolder() throws IOException, UnsupportedModpackException, ManuallyCreatedModpackException {
        Path file = createZip(tempDir.resolve("wrapped.zip"), zipper -> putMcbbsModpack(zipper, "MyPack/"));

        Path resolved = ModpackHelper.resolveModpackArchive(file);
        assertNotEquals(file, resolved);

        Modpack modpack = ModpackHelper.readModpackManifest(resolved);
        assertEquals("Test", modpack.getName());
    }

    @Test
    public void testDoubleRootFolder() throws IOException, UnsupportedModpackException, ManuallyCreatedModpackException {
        Path file = createZip(tempDir.resolve("doubly-wrapped.zip"),
                zipper -> putMcbbsModpack(zipper, "Outer/Inner/"));

        Path resolved = ModpackHelper.resolveModpackArchive(file);
        assertNotEquals(file, resolved);

        Modpack modpack = ModpackHelper.readModpackManifest(resolved);
        assertEquals("Test", modpack.getName());
    }

    @Test
    public void testFolderWrappingNestedArchive() throws IOException, UnsupportedModpackException, ManuallyCreatedModpackException {
        Path inner = createZip(tempDir.resolve("inner.zip"), zipper -> putMcbbsModpack(zipper, ""));
        Path wrapper = createZip(tempDir.resolve("wrapper.zip"), zipper -> {
            zipper.putFile(inner, "outer/inner.zip");
        });

        Path resolved = ModpackHelper.resolveModpackArchive(wrapper);
        assertNotEquals(wrapper, resolved);

        Modpack modpack = ModpackHelper.readModpackManifest(resolved);
        assertEquals("Test", modpack.getName());
    }

    @Test
    public void testFolderWrappingNonModpackZipPayload() throws IOException, UnsupportedModpackException, ManuallyCreatedModpackException {
        Path file = createZip(tempDir.resolve("wrapper.zip"), zipper -> {
            putMcbbsModpack(zipper, "pack/");
            putText(zipper, "pack/textures.zip", "not a modpack archive");
        });

        Path resolved = ModpackHelper.resolveModpackArchive(file);
        assertNotEquals(file, resolved);

        Modpack modpack = ModpackHelper.readModpackManifest(resolved);
        assertEquals("Test", modpack.getName());
    }

    @Test
    public void testMultipleRootFoldersWrappingNonModpackZipPayload() throws IOException, UnsupportedModpackException, ManuallyCreatedModpackException {
        Path file = createZip(tempDir.resolve("wrapper.zip"), zipper -> {
            putMcbbsModpack(zipper, "Outer/pack/");
            putText(zipper, "Outer/pack/textures.zip", "not a modpack archive");
        });

        Path resolved = ModpackHelper.resolveModpackArchive(file);
        assertNotEquals(file, resolved);

        Modpack modpack = ModpackHelper.readModpackManifest(resolved);
        assertEquals("Test", modpack.getName());
    }

    @Test
    public void testMultipleInnerArchivesUnchanged() throws IOException, UnsupportedModpackException, ManuallyCreatedModpackException {
        Path first = createZip(tempDir.resolve("first.zip"), zipper -> putMcbbsModpack(zipper, ""));
        Path second = createZip(tempDir.resolve("second.zip"), zipper -> putMcbbsModpack(zipper, ""));
        Path wrapper = createZip(tempDir.resolve("wrapper.zip"), zipper -> {
            zipper.putFile(first, "first.zip");
            zipper.putFile(second, "second.zip");
        });

        assertSame(wrapper, ModpackHelper.resolveModpackArchive(wrapper));
    }

    @Test
    public void testUnknownContentUnchanged() throws IOException, UnsupportedModpackException, ManuallyCreatedModpackException {
        Path file = createZip(tempDir.resolve("unknown.zip"), zipper -> putText(zipper, "hello.txt", "hello"));

        assertSame(file, ModpackHelper.resolveModpackArchive(file));
    }

    /// A consumer of a [Zipper] that may throw an [IOException].
    private interface ThrowingConsumer<T> {
        void accept(T value) throws IOException;
    }
}
