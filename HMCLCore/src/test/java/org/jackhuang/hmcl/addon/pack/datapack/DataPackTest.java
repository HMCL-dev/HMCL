// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.pack.datapack;

import javafx.application.Platform;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/// Tests loading and deleting data packs in a world datapacks directory.
@NotNullByDefault
final class DataPackTest {

    /// Deleting one pack keeps another pack with the same display ID at a different path.
    @Test
    @EnabledIf("org.jackhuang.hmcl.JavaFXLauncher#isStarted")
    void deletePackRetainsSiblingPackWithSameId(@TempDir Path tempDir) throws Exception {
        Path directoryPack = Files.createDirectory(tempDir.resolve("foo"));
        Files.writeString(directoryPack.resolve("pack.mcmeta"),
                "{\"pack\":{\"pack_format\":15,\"description\":\"dir\"}}");

        Path zipPack = tempDir.resolve("foo.zip");
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(zipPack))) {
            out.putNextEntry(new ZipEntry("pack.mcmeta"));
            out.write("{\"pack\":{\"pack_format\":15,\"description\":\"zip\"}}".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }

        DataPack dataPack = new DataPack(tempDir);
        dataPack.loadFromDir();
        DataPack.Pack dirEntry = onFxThread(() -> {
            assertEquals(2, dataPack.getPacks().size());
            return dataPack.getPacks().stream()
                    .filter(DataPack.Pack::isDirectory)
                    .findFirst()
                    .orElseThrow();
        });

        dataPack.deletePack(dirEntry);

        onFxThread(() -> {
            assertFalse(Files.exists(directoryPack));
            assertTrue(Files.isRegularFile(zipPack));
            assertEquals(1, dataPack.getPacks().size());
            assertEquals(zipPack, dataPack.getPacks().get(0).getPath());
            return null;
        });
    }

    /// Runs a task on the JavaFX application thread and waits for its result.
    private static <T extends @Nullable Object> T onFxThread(Callable<T> action) throws Exception {
        FutureTask<T> task = new FutureTask<>(action);
        Platform.runLater(task);
        return task.get(30, TimeUnit.SECONDS);
    }
}
