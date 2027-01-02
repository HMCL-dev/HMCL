// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.game;

import javafx.scene.image.Image;
import org.glavo.nbt.io.NBTCodec;
import org.glavo.nbt.tag.*;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.IOUtils;
import org.jackhuang.hmcl.util.io.Zipper;
import org.jackhuang.hmcl.util.versioning.GameVersionNumber;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.zip.GZIPOutputStream;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

@NotNullByDefault
public final class World implements Comparable<World> {
    final Path file;
    final WorldManager worldManager;
    private final String fileName;
    private final @Nullable Image icon;
    private static final Object SESSION_LOCK_MONITOR = new Object();

    private volatile WorldData worldData;

    public World(WorldManager worldManager, Path file) throws IOException {
        this.worldManager = worldManager;
        this.file = file.toAbsolutePath().normalize();
        icon = loadIcon(this.file);
        fileName = FileUtils.getName(this.file);
        reloadWorldData();
    }

    static @Nullable Image loadIcon(Path root) {
        Path iconFile = root.resolve("icon.png");
        @Nullable Image icon = null;
        if (Files.isRegularFile(iconFile)) {
            try (InputStream inputStream = Files.newInputStream(iconFile)) {
                icon = new Image(inputStream, 64, 64, true, false);
                if (icon.isError())
                    throw icon.getException();
            } catch (Exception e) {
                LOG.warning("Failed to load world icon", e);
            }
        }
        return icon;
    }

    static @Nullable Path resolveDatFile(Path root) {
        Path levelDataPath = root.resolve("level.dat");
        if (!Files.exists(levelDataPath)) // version 20w14infinite
            levelDataPath = root.resolve("special_level.dat");
        if (!Files.exists(levelDataPath))
            return null;
        return levelDataPath;
    }

    static LevelData resolveLevelData(Path root, String missingLevelDataMessage) throws IOException {
        @Nullable Path levelDataPath = resolveDatFile(root);
        if (levelDataPath == null)
            throw new IOException(missingLevelDataMessage);

        CompoundTag levelData = NBTCodec.of().readTag(levelDataPath, TagType.COMPOUND);
        if (!(levelData.get("Data") instanceof CompoundTag data))
            throw new IOException("level.dat missing Data");

        if (!(data.get("LevelName") instanceof StringTag levelName))
            throw new IOException("level.dat missing LevelName");

        if (!(data.get("LastPlayed") instanceof LongTag lastPlayed))
            throw new IOException("level.dat missing LastPlayed");
        return new LevelData(data, levelName, lastPlayed, levelData, levelDataPath);
    }

    public Path getFile() {
        return file;
    }

    public String getFileName() {
        return fileName;
    }

    public @Nullable Image getIcon() {
        return icon;
    }

    public String getWorldName() {
        return worldData.levelData.levelName.get();
    }

    public LevelData getLevelData() {
        return worldData.levelData;
    }

    public @Nullable CompoundTag getNormalizedWorldGenSettingsData() {
        return worldData.worldGenSettingsData.data;
    }

    public @Nullable CompoundTag getPlayerData() {
        return worldData.playerData.data;
    }

    public long getLastPlayed() {
        return worldData.levelData.lastPlayed.get();
    }

    public @Nullable GameVersionNumber getGameVersion() {
        return worldData.levelData.getGameVersion();
    }

    public @Nullable Long getSeed() {
        // Valid after 1.16(20w20a)
        CompoundTag worldGen = worldData.worldGenSettingsData.data;
        if (worldGen != null && worldGen.get("seed") instanceof LongTag seedTag) {
            return seedTag.getValue();
        }
        // Valid before 1.16(20w20a)
        if (worldData.levelData.data.get("RandomSeed") instanceof LongTag seedTag) {
            return seedTag.getValue();
        }
        return null;
    }

    public boolean isLargeBiomes() {
        CompoundTag worldGen = worldData.worldGenSettingsData.data;
        // Valid before 1.16(20w20a)
        if (worldData.levelData.data.get("generatorName") instanceof StringTag generatorNameTag) {
            return "largeBiomes".equals(generatorNameTag.getValue());
        }
        // Unified handling of logic after version 1.16
        else if (worldGen != null && worldGen.get("dimensions") instanceof CompoundTag dimensionsTag) {
            if (dimensionsTag.get("minecraft:overworld") instanceof CompoundTag overworldTag
                    && overworldTag.get("generator") instanceof CompoundTag generatorTag) {
                // Valid between 1.16(20w20a) and 1.18(21w37a)
                if (generatorTag.get("biome_source") instanceof CompoundTag biomeSourceTag
                        && biomeSourceTag.get("large_biomes") instanceof ByteTag largeBiomesTag) {
                    return largeBiomesTag.get() == (byte) 1;
                }
                // Valid after 1.18(21w37a)
                else if (generatorTag.get("settings") instanceof StringTag settingsTag) {
                    return "minecraft:large_biomes".equals(settingsTag.get());
                }
            }
        }
        return false;
    }

    public boolean supportDataPacks() {
        return getGameVersion() != null && getGameVersion().isAtLeast("1.13", "17w43a");
    }

    public void reloadWorldData() throws IOException {
        LevelData levelData = resolveLevelData(file, "Not a valid world directory since level.dat or special_level.dat cannot be found.");

        WorldGenSettingsData worldGenSettingsData;
        Path worldGenSettingsDatPath = file.resolve("data/minecraft/world_gen_settings.dat");
        if (levelData.data().get("WorldGenSettings") instanceof CompoundTag worldGenSettingsTag) {
            worldGenSettingsData = new WorldGenSettingsData(null, worldGenSettingsTag, worldGenSettingsTag);
        } else if (Files.isRegularFile(worldGenSettingsDatPath)) {
            CompoundTag raw = NBTCodec.of().readTag(worldGenSettingsDatPath, TagType.COMPOUND);
            if (raw.get("data") instanceof CompoundTag compoundTag) {
                worldGenSettingsData = new WorldGenSettingsData(worldGenSettingsDatPath, raw, compoundTag);
            } else {
                worldGenSettingsData = new WorldGenSettingsData(null, null, null);
            }
        } else {
            worldGenSettingsData = new WorldGenSettingsData(null, null, null);
        }

        PlayerData playerData;
        if (levelData.data().get("Player") instanceof CompoundTag playerTag) {
            playerData = new PlayerData(null, playerTag);
        } else if (levelData.data().get("singleplayer_uuid") instanceof IntArrayTag uuidTag && uuidTag.isUUID()) {
            String playerUUID = uuidTag.getUUID().toString();
            Path playerDatPath = file.resolve("players/data/" + playerUUID + ".dat");
            if (Files.exists(playerDatPath)) {
                playerData = new PlayerData(playerDatPath, NBTCodec.of().readTag(playerDatPath, TagType.COMPOUND));
            } else {
                playerData = new PlayerData(null, null);
            }
        } else {
            playerData = new PlayerData(null, null);
        }
        worldData = new WorldData(levelData, worldGenSettingsData, playerData);
    }

    public void setWorldName(String worldName) throws IOException {
        try (Lock ignored = lock()) {
            LevelData levelData = requireCurrentWorldData().levelData;
            levelData.levelName().setValue(worldName);
            writeTag(levelData.rootTag(), levelData.file());
        }
    }

    public Path getLockFile() {
        return file.resolve("session.lock");
    }

    public void delete() throws IOException {
        worldManager.delete(this);
    }

    public void copy(String newName) throws IOException {
        worldManager.copy(this, newName);
    }

    public void export(Path zip, String worldName) throws IOException {
        try (Lock ignored = lock(); Zipper zipper = new Zipper(zip)) {
            zipper.putDirectory(file, worldName, path -> !path.equals("session.lock"));
        }
    }

    public void editWorldData(Runnable edit) throws IOException {
        try (Lock ignored = lock()) {
            WorldData snapshot = requireCurrentWorldData();
            edit.run();
            writeTag(snapshot.levelData.rootTag(), snapshot.levelData.file());
            writeTag(snapshot.worldGenSettingsData.back, snapshot.worldGenSettingsData.file);
            writeTag(snapshot.playerData.data, snapshot.playerData.file);
        }
    }

    private WorldData requireCurrentWorldData() throws IOException {
        WorldData origin = worldData;
        reloadWorldData();
        if (!origin.equals(worldData))
            throw new IOException("World data changed on disk: " + file);
        return worldData;
    }

    public Lock lock() throws IOException {
        Path directory = file.toRealPath();
        synchronized (SESSION_LOCK_MONITOR) {
            @Nullable FileChannel channel = null;
            boolean acquired = false;
            try {
                channel = FileChannel.open(directory.resolve("session.lock"),
                        StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                if (channel.tryLock() == null)
                    throw lockedException();

                channel.write(StandardCharsets.UTF_8.encode("☃"));
                channel.force(true);
                Lock handle = new Lock(channel);
                acquired = true;
                return handle;
            } catch (OverlappingFileLockException | AccessDeniedException e) {
                throw new WorldLockedException("The world " + file + " has been locked", e);
            } finally {
                if (!acquired)
                    IOUtils.closeQuietly(channel);
            }
        }
    }

    private WorldLockedException lockedException() {
        return new WorldLockedException("The world " + file + " has been locked");
    }

    private void writeTag(@Nullable CompoundTag nbt, @Nullable Path path) throws IOException {
        if (nbt == null || path == null)
            return;
        FileUtils.saveSafely(path, os -> {
            try (OutputStream gos = new GZIPOutputStream(os)) {
                NBTCodec.of().writeTag(gos, nbt);
            }
        });
    }

    public boolean isLocked() {
        try {
            Path directory = file.toRealPath();
            synchronized (SESSION_LOCK_MONITOR) {
                try (FileChannel channel = FileChannel.open(directory.resolve("session.lock"), StandardOpenOption.WRITE)) {
                    return channel.tryLock() == null;
                }
            }
        } catch (AccessDeniedException | OverlappingFileLockException e) {
            return true;
        } catch (NoSuchFileException e) {
            return false;
        } catch (IOException e) {
            LOG.warning("Failed to open the lock file " + getLockFile(), e);
            return false;
        }
    }

    @Override
    public int compareTo(World o) {
        return getFile().compareTo(o.getFile());
    }

    @Override
    public boolean equals(Object obj) {
        return obj instanceof World world && getFile().equals(world.getFile());
    }

    @Override
    public int hashCode() {
        return getFile().hashCode();
    }

    private record WorldData(LevelData levelData, WorldGenSettingsData worldGenSettingsData, PlayerData playerData) {
    }

    private record WorldGenSettingsData(@Nullable Path file, @Nullable CompoundTag back, @Nullable CompoundTag data) {
    }

    private record PlayerData(@Nullable Path file, @Nullable CompoundTag data) {
    }

    public record LevelData(CompoundTag data, StringTag levelName, LongTag lastPlayed, CompoundTag rootTag, Path file) {
        public @Nullable GameVersionNumber getGameVersion() {
            if (data.get("Version") instanceof CompoundTag versionTag &&
                    versionTag.get("Name") instanceof StringTag nameTag) {
                return GameVersionNumber.asGameVersion(nameTag.getValue());
            }
            return null;
        }
    }

    @NotNullByDefault
    public static final class Lock implements AutoCloseable {
        private @Nullable FileChannel channel;

        private Lock(FileChannel channel) {
            this.channel = channel;
        }

        @Override
        public void close() {
            synchronized (SESSION_LOCK_MONITOR) {
                if (channel != null) {
                    IOUtils.closeQuietly(channel);
                    channel = null;
                }
            }
        }
    }
}
