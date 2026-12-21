// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.game;

import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.util.io.Unzipper;
import org.jetbrains.annotations.NotNullByDefault;

import java.nio.file.Path;
import java.nio.file.Paths;

import static org.jackhuang.hmcl.util.i18n.I18n.i18n;

/// Extracts the Minecraft directory of a manually created modpack.
@NotNullByDefault
public class ManuallyCreatedModpackInstallTask extends Task<Path> {

    /// Archive containing the game files.
    private final Path zipFile;
    /// Destination name relative to `externalgames`.
    private final String name;

    /// Creates a task to extract the specified archive under the given name.
    public ManuallyCreatedModpackInstallTask(Path zipFile, String name) {
        this.zipFile = zipFile;
        this.name = name;

        setName(i18n("modpack.installing"));
    }

    /// Locates and extracts the Minecraft directory and returns the destination path.
    @Override
    public Path execute(TaskExecutionContext context) throws Exception {
        String subdirectory = ModpackHelper.findMinecraftDirectoryInManuallyCreatedModpack(zipFile.toString(), zipFile);

        Path dest = Paths.get("externalgames").resolve(name);

        new Unzipper(zipFile, dest)
                .setSubDirectory(subdirectory)
                .setTerminateIfSubDirectoryNotExists()
                .unzip();
        return dest;
    }
}
