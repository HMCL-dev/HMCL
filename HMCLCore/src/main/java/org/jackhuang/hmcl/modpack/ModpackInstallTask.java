// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.modpack;

import org.jackhuang.hmcl.game.DefaultGameInstance;
import org.jackhuang.hmcl.game.DefaultGameRepositoryDraft;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.io.Unzipper;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Predicate;

/// Extracts selected overrides and reconciles them with an earlier installation.
public class ModpackInstallTask<T> extends Task<@Nullable Void> {

    /// Source archive.
    private final Path modpackFile;
    /// Directory receiving the overrides.
    private final Path dest;
    /// Archive roots from which to extract overrides.
    private final List<String> subDirectories;
    /// File information recorded during the previous installation.
    private final List<ModpackConfiguration.FileInformation> overrides;
    /// Selects files by their paths relative to each archive root.
    private final Predicate<String> callback;

    /// Selects the archive roots and files to extract.
    ///
    /// @param modpackFile      a zip file
    /// @param dest             destination to store unpacked files
    /// @param subDirectories   the subdirectory of zip file to unpack
    /// @param callback         test whether the file (given full path) in zip file should be unpacked or not
    /// @param oldConfiguration old modpack information if upgrade
    public ModpackInstallTask(Path modpackFile, Path dest, List<String> subDirectories, Predicate<String> callback, @Nullable ModpackConfiguration<T> oldConfiguration) {
        this.modpackFile = modpackFile;
        this.dest = dest;
        this.subDirectories = subDirectories;
        this.callback = callback;

        if (oldConfiguration == null)
            overrides = Collections.emptyList();
        else
            overrides = oldConfiguration.getOverrides();
    }

    /// Rolls back a new installation whose post-installation work failed. Leaves a replacement
    /// instance untouched and attaches cleanup failures to the original failure.
    ///
    /// @param installed the exact instance published by the installation
    /// @param failure the failure that triggered rollback
    public static void removeFailedInstallation(DefaultGameInstance installed, Throwable failure) {
        try (DefaultGameRepositoryDraft draft = installed.getRepository().openDraft()) {
            if (draft.getBaseSnapshot().findInstance(installed.getId()) == installed) {
                draft.remove(installed.getId());
                draft.commit();
            }
        } catch (IOException | RuntimeException cleanupFailure) {
            if (cleanupFailure != failure)
                failure.addSuppressed(cleanupFailure);
        }
    }

    /// Extracts overrides and removes files that are absent from the new archive.
    @Override
    public @Nullable Void execute(TaskExecutionContext context) throws Exception {
        Set<String> entries = new HashSet<>();
        Files.createDirectories(dest);

        HashMap<String, ModpackConfiguration.FileInformation> files = new HashMap<>();
        for (ModpackConfiguration.FileInformation file : overrides)
            files.put(file.getPath(), file);


        for (String subDirectory : subDirectories) {
            new Unzipper(modpackFile, dest)
                    .setSubDirectory(subDirectory)
                    .setTerminateIfSubDirectoryNotExists()
                    .setReplaceExistentFile(true)
                    .setFilter((zipEntry, destFile, relativePath) -> {
                        if (zipEntry.isDirectory()) return true;
                        if (!callback.test(relativePath)) return false;
                        entries.add(relativePath);

                        if (!files.containsKey(relativePath)) {
                            // If old modpack does not have this entry, add this entry or override the file that user added.
                            return true;
                        } else if (!Files.exists(destFile)) {
                            // If both old and new modpacks have this entry, but the file is deleted by user, leave it missing.
                            return false;
                        } else {
                            // If both old and new modpacks have this entry, and user has modified this file,
                            // we will not replace it since this modified file is what user expects.
                            String fileHash = DigestUtils.digestToString("SHA-1", destFile);
                            String oldHash = files.get(relativePath).getHash();
                            return Objects.equals(oldHash, fileHash);
                        }
                    }).unzip();
        }

        // If old modpack have this entry, and new modpack deleted it. Delete this file.
        for (ModpackConfiguration.FileInformation file : overrides) {
            Path original = dest.resolve(file.getPath());
            if (Files.exists(original) && !entries.contains(file.getPath()))
                Files.deleteIfExists(original);
        }
        return null;
    }
}
