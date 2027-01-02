// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.modpack;

import kala.compress.archivers.zip.ZipArchiveEntry;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.io.CompressingUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.tree.ArchiveFileTree;
import org.jackhuang.hmcl.util.tree.ZipFileTree;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/// Writes the installed modpack configuration with hashes of the archived overrides.
@NotNullByDefault
public final class MinecraftInstanceTask<T> extends Task<ModpackConfiguration<T>> {

    /// Source modpack archive.
    private final Path zipFile;
    /// Normalized archive directories to scan for overrides.
    private final @Unmodifiable List<String> subDirectories;
    /// Destination for the JSON configuration.
    private final Path jsonFile;
    /// Provider-specific manifest to include in the configuration.
    private final T manifest;
    /// Name of the modpack provider.
    private final String type;
    /// Modpack name recorded in the configuration.
    private final String name;
    /// Modpack version, or `null` if unspecified.
    private final @Nullable String version;

    /// Creates a task that snapshots the normalized directory names and retains the manifest.
    public MinecraftInstanceTask(Path zipFile, List<String> subDirectories, T manifest, ModpackProvider modpackProvider, String name, @Nullable String version, Path jsonFile) {
        this.zipFile = zipFile;
        this.subDirectories = subDirectories.stream().map(FileUtils::normalizePath).toList();
        this.manifest = manifest;
        this.jsonFile = jsonFile;
        this.type = modpackProvider.getName();
        this.name = name;
        this.version = version;
    }

    /// Appends relative paths and SHA-1 hashes for files below the selected archive directory.
    private static void getOverrides(Map<String, ModpackConfiguration.FileInformation> overrides,
                                     ZipFileTree tree,
                                     ArchiveFileTree.Dir<ZipArchiveEntry> dir,
                                     List<String> names) throws IOException {
        String prefix = String.join("/", names);
        if (!prefix.isEmpty())
            prefix = prefix + "/";

        for (Map.Entry<String, ZipArchiveEntry> entry : dir.getFiles().entrySet()) {
            String path = prefix + entry.getKey();
            String hash;
            try (InputStream input = tree.getInputStream(entry.getValue())) {
                hash = DigestUtils.digestToString("SHA-1", input);
            }
            overrides.put(path, new ModpackConfiguration.FileInformation(path, hash));
        }

        for (ArchiveFileTree.Dir<ZipArchiveEntry> subDir : dir.getSubDirs().values()) {
            names.add(subDir.getName());
            getOverrides(overrides, tree, subDir, names);
            names.remove(names.size() - 1);
        }
    }

    /// Scans the directories that exist in the archive, writes the configuration, and returns it.
    @Override
    public ModpackConfiguration<T> execute(TaskExecutionContext context) throws Exception {
        Map<String, ModpackConfiguration.FileInformation> overrides = new LinkedHashMap<>();

        try (var tree = new ZipFileTree(CompressingUtils.openZipFile(zipFile))) {
            for (String subDirectory : subDirectories) {
                @Nullable ArchiveFileTree.Dir<ZipArchiveEntry> root = tree.getDirectory(subDirectory);
                if (root == null)
                    continue;
                var names = new ArrayList<String>();
                getOverrides(overrides, tree, root, names);
            }
        }
        ModpackConfiguration<T> configuration = new ModpackConfiguration<>(manifest, type, name, version, new ArrayList<>(overrides.values()));
        Files.createDirectories(jsonFile.getParent());
        JsonUtils.writeToJsonFile(jsonFile, configuration);
        return configuration;
    }
}
