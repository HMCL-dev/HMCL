// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.datapack;

import com.google.gson.JsonParseException;
import org.jackhuang.hmcl.game.World;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.io.CompressingUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.Unzipper;
import org.jackhuang.hmcl.util.versioning.GameVersionNumber;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.jackhuang.hmcl.addon.LocalAddonManager.DISABLED_EXTENSION;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

@NotNullByDefault
public class DataPackManager {
    private final World world;
    private final Path directory;
    protected final Set<DataPackFile> localFiles = new LinkedHashSet<>();
    private final ReentrantLock lock = new ReentrantLock();

    private boolean loaded;

    public DataPackManager(World world) {
        this.world = world;
        directory = world.getFile().resolve("datapacks");
    }

    public void importDataPack(Path sourcePackPath) throws IOException {
        lock.lock();
        try {
            boolean containsMultiplePacks;
            @Unmodifiable List<String> fileNames;
            @Unmodifiable Set<String> packNames;
            try (FileSystem fs = CompressingUtils.readonly(sourcePackPath).build()) {
                Path dataPacks = fs.getPath("datapacks");
                containsMultiplePacks = Files.exists(dataPacks);
                if (containsMultiplePacks) {
                    try (Stream<Path> stream = Files.list(dataPacks)) {
                        @Unmodifiable List<Path> entries = stream.toList();
                        fileNames = entries.stream().map(FileUtils::getName).toList();
                        packNames = entries.stream().map(FileUtils::getNameWithoutExtension).collect(Collectors.toUnmodifiableSet());
                    }
                } else if (Files.exists(fs.getPath("pack.mcmeta"))) {
                    fileNames = List.of(FileUtils.getName(sourcePackPath));
                    packNames = Set.of(FileUtils.getNameWithoutExtension(sourcePackPath));
                } else {
                    throw new IOException("Malformed datapack zip");
                }
            }

            if (!loaded)
                refresh();

            if (Files.isDirectory(directory)) {
                try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
                    for (Path dir : stream) {
                        String packName = FileUtils.getNameWithoutExtension(StringUtils.removeSuffix(FileUtils.getName(dir), DISABLED_EXTENSION));
                        if (packNames.contains(packName)) {
                            if (Files.isDirectory(dir)) {
                                FileUtils.deleteDirectory(dir);
                            } else if (Files.isRegularFile(dir)) {
                                Files.delete(dir);
                            }
                        }
                    }
                }
            }

            if (!containsMultiplePacks) {
                FileUtils.copyFile(sourcePackPath, directory.resolve(FileUtils.getName(sourcePackPath)));
            } else {
                new Unzipper(sourcePackPath, directory)
                        .setReplaceExistentFile(true)
                        .setSubDirectory("/datapacks/")
                        .unzip();
            }

            for (String fileName : fileNames) {
                Path target = directory.resolve(fileName);
                if (Files.exists(target)) {
                    addDataPackInfo(target);
                }
            }

            if (containsMultiplePacks) {
                Path targetResourceZipPath;
                // When the version cannot be obtained, the old version logic is used by default.
                @Nullable GameVersionNumber gameVersion = world.getGameVersion();
                boolean useNewResourcePath = gameVersion != null && gameVersion.compareTo("26.1-snapshot-6") >= 0;

                if (useNewResourcePath) {
                    Files.createDirectories(directory.resolveSibling("resourcepacks"));
                    targetResourceZipPath = directory.resolveSibling("resourcepacks/resources.zip");
                } else {
                    targetResourceZipPath = directory.resolveSibling("resources.zip");
                }

                try (FileSystem outputResourcesZipFS = CompressingUtils.createWritableZipFileSystem(targetResourceZipPath);
                     FileSystem inputPackZipFS = CompressingUtils.createReadOnlyZipFileSystem(sourcePackPath)) {
                    Path resourcesZip = inputPackZipFS.getPath("resources.zip");
                    if (Files.isRegularFile(resourcesZip)) {
                        Path tempResourcesFile = Files.createTempFile("hmcl", ".zip");
                        try {
                            Files.copy(resourcesZip, tempResourcesFile, StandardCopyOption.REPLACE_EXISTING);
                            try (FileSystem resources = CompressingUtils.createReadOnlyZipFileSystem(tempResourcesFile)) {
                                FileUtils.copyDirectory(resources.getPath("/"), outputResourcesZipFS.getPath("/"));
                            }
                        } finally {
                            Files.deleteIfExists(tempResourcesFile);
                        }
                    }
                    Path packMcMeta = outputResourcesZipFS.getPath("pack.mcmeta");
                    String metaContent = """
                            {
                                "pack": {
                                    "pack_format": 4,
                                    "description": "Modified by HMCL."
                                }
                            }
                            """;
                    Files.writeString(packMcMeta, metaContent, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);

                    Path packPng = outputResourcesZipFS.getPath("pack.png");
                    if (Files.isRegularFile(packPng))
                        Files.delete(packPng);
                }
            }
        } finally {
            lock.unlock();
        }
    }

    public void removePack(DataPackFile dataPack) throws IOException {
        lock.lock();
        try {
            if (dataPack.manager == this) {
                dataPack.delete();
                localFiles.remove(dataPack);
            }
        } finally {
            lock.unlock();
        }
    }

    public Path getDirectory() {
        return directory;
    }

    public @Unmodifiable List<DataPackFile> getLocalFiles() throws IOException {
        lock.lock();
        try {
            if (!loaded) {
                refresh();
            }
            return localFiles.stream().sorted(getComparator()).toList();
        } finally {
            lock.unlock();
        }
    }

    public void refresh() throws IOException {
        lock.lock();
        try {
            localFiles.clear();
            if (Files.isDirectory(directory)) {
                try (Stream<Path> stream = Files.list(directory)) {
                    stream.forEach(this::addDataPackInfo);
                }
            }
            loaded = true;
        } finally {
            lock.unlock();
        }
    }

    /// Reads one pack into the local file cache, logging and skipping unreadable packs.
    private void addDataPackInfo(Path path) {
        try {
            localFiles.add(new DataPackFile(this, path));
        } catch (IOException | JsonParseException e) {
            LOG.warning("Failed to load pack " + path, e);
        }
    }

    public Comparator<DataPackFile> getComparator() {
        return DataPackFile::compareTo;
    }
}
