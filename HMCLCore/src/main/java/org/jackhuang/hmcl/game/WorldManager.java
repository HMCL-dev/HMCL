// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.game;

import javafx.scene.image.Image;
import org.jackhuang.hmcl.util.io.CompressingUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.Unzipper;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

@NotNullByDefault
public final class WorldManager {
    private final Object lock = new Object();
    private final Set<World> localFiles = new LinkedHashSet<>();
    private final Path savesDirectory;
    private boolean loaded = false;

    public WorldManager(Path savesDirectory) {
        this.savesDirectory = savesDirectory;
    }

    private static Path resolveRoot(FileSystem fs) throws IOException {
        Path root = fs.getPath("/");
        if (World.resolveDatFile(root) != null)
            return root;

        try (Stream<Path> stream = Files.list(root)) {
            @Unmodifiable List<Path> files = stream.toList();
            if (files.size() != 1 || !Files.isDirectory(files.get(0)))
                throw new IOException("Not a valid world zip file");

            return files.get(0);
        }
    }

    public static WorldInfo getWorldInfoFromZip(Path worldZip, boolean loadIcon) throws IOException {
        try (FileSystem fs = CompressingUtils.readonly(worldZip).build()) {
            Path root = resolveRoot(fs);
            World.LevelData levelData = World.resolveLevelData(root, "Not a valid world zip file since level.dat or special_level.dat cannot be found.");
            World.LevelData worldInfoLevelData = new World.LevelData(levelData.data(), levelData.levelName(), levelData.lastPlayed(), levelData.rootTag(), worldZip);
            String name = FileUtils.getName(root.equals(fs.getPath("/")) ? worldZip : root);
            return new WorldInfo(worldZip, name, worldInfoLevelData, loadIcon ? World.loadIcon(root) : null);
        }
    }

    public Path getDirectory() {
        return savesDirectory;
    }

    public void refresh() throws IOException {
        synchronized (lock) {
            localFiles.clear();

            if (Files.isDirectory(savesDirectory)) {
                try (Stream<Path> stream = Files.list(savesDirectory)) {
                    stream.filter(Files::isDirectory).forEach(world -> {
                        try {
                            localFiles.add(new World(this, world));
                        } catch (IOException e) {
                            LOG.warning("Failed to read world " + world, e);
                        }
                    });
                }
            }
            loaded = true;
        }
    }

    public @Unmodifiable List<World> getLocalFiles() throws IOException {
        synchronized (lock) {
            if (!loaded)
                refresh();
            return localFiles.stream().sorted(World::compareTo).toList();
        }
    }

    public void install(Path worldZip, String newName) throws IOException {
        synchronized (lock) {
            Files.createDirectories(savesDirectory);

            Path worldDir = savesDirectory.resolve(newName);
            if (Files.exists(worldDir))
                throw new FileAlreadyExistsException("World already exists");

            String root;
            try (FileSystem fs = CompressingUtils.readonly(worldZip).build()) {
                root = resolveRoot(fs).toString();
            }
            new Unzipper(worldZip, worldDir).setSubDirectory(root).unzip();

            World world = new World(this, worldDir);
            world.setWorldName(newName);
            localFiles.add(world);
        }
    }

    public void copy(World world, String newName) throws IOException {
        if (world.worldManager != this)
            throw new IOException("The world is not managed by this manager");

        try (World.Lock ignored = world.lock()) {
            synchronized (lock) {
                Path newPath = world.file.resolveSibling(newName);
                Files.createDirectory(newPath);
                try {
                    FileUtils.copyDirectory(world.file, newPath, path -> !path.equals("session.lock"));
                    World duplicate = new World(this, newPath);
                    duplicate.setWorldName(newName);
                    localFiles.add(duplicate);
                } catch (IOException | RuntimeException e) {
                    try {
                        FileUtils.deleteDirectory(newPath);
                    } catch (IOException cleanupException) {
                        e.addSuppressed(cleanupException);
                    }
                    throw e;
                }
            }
        }
    }

    public void delete(World world) throws IOException {
        if (world.worldManager != this)
            throw new IOException("The world is not managed by this manager");
        synchronized (lock) {
            // Windows requires the lock file to be closed before it can be removed.
            world.lock().close();
            FileUtils.deleteDirectory(world.file);
            localFiles.remove(world);
        }
    }

    public record WorldInfo(Path file, String fileName, World.LevelData levelData, @Nullable Image icon) {
    }
}
