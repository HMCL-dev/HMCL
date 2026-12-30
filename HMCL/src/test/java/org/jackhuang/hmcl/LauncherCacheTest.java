// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl;

import org.jackhuang.hmcl.download.CacheRepository;
import org.jackhuang.hmcl.setting.EnumCommonDirectory;
import org.jackhuang.hmcl.setting.LauncherSettings;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/// Verifies the launcher's configuration of an existing cache repository.
@NotNullByDefault
final class LauncherCacheTest {
    /// Both settings affect the same repository, including fallback from invalid custom paths.
    @Test
    void tracksCommonDirectory(@TempDir Path directory) throws IOException {
        var settings = new LauncherSettings();
        settings.commonDirectoryTypeProperty().set(EnumCommonDirectory.CUSTOM);
        settings.commonDirectoryProperty().set(directory.toString());
        var cache = new CacheRepository();
        Launcher.initializeCacheRepository(settings, cache);
        assertEquals(directory, cache.getCommonDirectory());

        Path other = directory.resolve("other");
        settings.commonDirectoryProperty().set(other.toString());
        assertEquals(other, cache.getCommonDirectory());
        settings.commonDirectoryTypeProperty().set(EnumCommonDirectory.DEFAULT);
        Path fallback = Path.of(LauncherSettings.getDefaultCommonDirectory());
        assertEquals(fallback, cache.getCommonDirectory());
        settings.commonDirectoryTypeProperty().set(EnumCommonDirectory.CUSTOM);
        assertEquals(other, cache.getCommonDirectory());
        settings.commonDirectoryProperty().set(Files.createFile(directory.resolve("file")).toString());
        assertEquals(fallback, cache.getCommonDirectory());
    }
}
