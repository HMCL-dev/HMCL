// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod;

import com.google.gson.JsonParseException;
import org.jackhuang.hmcl.addon.LocalAddonFile;
import org.jackhuang.hmcl.addon.LocalAddonManager;
import org.jackhuang.hmcl.addon.mod.meta.*;
import org.jackhuang.hmcl.addon.mod.parse.JarNode;
import org.jackhuang.hmcl.addon.mod.parse.JarParseResult;
import org.jackhuang.hmcl.addon.mod.parse.JarParser;
import org.jackhuang.hmcl.addon.mod.parse.ModInfo;
import org.jackhuang.hmcl.addon.mod.relation.ModRelationIndex;
import org.jackhuang.hmcl.game.DefaultGameInstance;
import org.jackhuang.hmcl.game.GameComponentAnalyzer;
import org.jackhuang.hmcl.game.GameComponentType;
import org.jackhuang.hmcl.game.NoSuchGameInstanceException;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.util.Pair;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.io.CompressingUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.tree.ZipFileTree;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;

import static org.jackhuang.hmcl.util.Pair.pair;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

public final class ModManager extends LocalAddonManager<LocalModFile> {
    public static final List<String> MOD_EXTENSIONS = List.of("jar", "zip", "litemod");

    @FunctionalInterface
    private interface ModMetadataReader {
        LocalModFile fromFile(ModManager modManager, Path modFile, ZipFileTree tree) throws IOException, JsonParseException;
    }

    private static final Map<String, List<Pair<ModMetadataReader, ModLoaderType>>> READERS;

    static {
        var map = new HashMap<String, List<Pair<ModMetadataReader, ModLoaderType>>>();
        var zipReaders = List.<Pair<ModMetadataReader, ModLoaderType>>of(
                pair(ForgeNewModMetadata::fromForgeFile, ModLoaderType.FORGE),
                pair(ForgeNewModMetadata::fromNeoForgeFile, ModLoaderType.NEO_FORGE),
                pair(ForgeOldModMetadata::fromFile, ModLoaderType.FORGE),
                pair(FabricModMetadata::fromFile, ModLoaderType.FABRIC),
                pair(QuiltModMetadata::fromFile, ModLoaderType.QUILT)
        );

        map.put("jar", zipReaders);
        map.put("zip", zipReaders);
        map.put("litemod", List.of(pair(LiteModMetadata::fromFile, ModLoaderType.LITE_LOADER)));

        READERS = map;
    }

    private String gameVersion;
    private final HashMap<Pair<String, ModLoaderType>, LocalMod> localMods = new HashMap<>();
    private final EnumSet<ModLoaderType> supportedLoaders = EnumSet.noneOf(ModLoaderType.class);
    private GameComponentAnalyzer analyzer;

    private boolean loaded = false;

    /// The token of the newest background scan; results carrying an older token are discarded.
    private long bundledScanToken;
    /// What is told after a finished scan updates the bundled jars and supported loaders.
    private final List<Runnable> bundledScanListeners = new ArrayList<>(0);
    /// What the installed mods provide and require, as of the last finished scan.
    private volatile ModRelationIndex relationIndex = ModRelationIndex.empty();
    /// Whether [#relationIndex] describes the files as they are now.
    private volatile boolean relationIndexReady;

    /// Creates a mod manager for the given instance.
    ///
    /// @param instance the snapshot member whose mods directory this manager operates on
    public ModManager(DefaultGameInstance instance) {
        super(instance);
    }

    @Override
    public Path getDirectory() {
        return instance.getModsDirectory();
    }

    public GameComponentAnalyzer getComponentAnalyzer() {
        lock.lock();
        try {
            return analyzer;
        } finally {
            lock.unlock();
        }
    }

    public LocalMod getLocalMod(String modId, ModLoaderType modLoaderType) {
        lock.lock();
        try {
            return localMods.computeIfAbsent(pair(modId, modLoaderType),
                    x -> new LocalMod(x.getKey(), x.getValue()));
        } finally {
            lock.unlock();
        }
    }

    public boolean hasMod(String modId, ModLoaderType modLoaderType) {
        lock.lock();
        try {
            return localMods.containsKey(pair(modId, modLoaderType));
        } finally {
            lock.unlock();
        }
    }

    public String getGameVersion() {
        lock.lock();
        try {
            return gameVersion;
        } finally {
            lock.unlock();
        }
    }

    public EnumSet<ModLoaderType> getSupportedLoaders() {
        lock.lock();
        try {
            return EnumSet.copyOf(supportedLoaders);
        } finally {
            lock.unlock();
        }
    }

    private void addModInfo(Path file) {
        String fileName = StringUtils.removeSuffix(FileUtils.getName(file), DISABLED_EXTENSION, OLD_EXTENSION);
        String extension = fileName.substring(fileName.lastIndexOf(".") + 1);

        List<Pair<ModMetadataReader, ModLoaderType>> readersMap = READERS.get(extension);
        if (readersMap == null) {
            // Is not a mod file.
            return;
        }

        Set<ModLoaderType> modLoaderTypes = instance.getModLoaders();

        var supportedReaders = new ArrayList<ModMetadataReader>();
        var unsupportedReaders = new ArrayList<ModMetadataReader>();

        for (Pair<ModMetadataReader, ModLoaderType> reader : readersMap) {
            if (modLoaderTypes.contains(reader.getValue())) {
                supportedReaders.add(reader.getKey());
            } else {
                unsupportedReaders.add(reader.getKey());
            }
        }

        LocalModFile modInfo = null;

        List<Exception> exceptions = new ArrayList<>();
        try (ZipFileTree tree = CompressingUtils.openZipTree(file)) {
            for (ModMetadataReader reader : supportedReaders) {
                try {
                    modInfo = reader.fromFile(this, file, tree);
                    break;
                } catch (Exception e) {
                    exceptions.add(e);
                }
            }

            if (modInfo == null) {
                for (ModMetadataReader reader : unsupportedReaders) {
                    try {
                        modInfo = reader.fromFile(this, file, tree);
                        break;
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Exception e) {
            LOG.warning("Failed to open mod file " + file, e);
        }

        if (modInfo == null) {
            Exception exception = new Exception("Failed to read mod metadata");
            for (Exception e : exceptions) {
                exception.addSuppressed(e);
            }
            LOG.warning("Failed to read mod metadata", exception);

            String fileNameWithoutExtension = FileUtils.getNameWithoutExtension(file);

            modInfo = new LocalModFile(this,
                    getLocalMod(fileNameWithoutExtension, ModLoaderType.UNKNOWN),
                    file,
                    fileNameWithoutExtension,
                    new LocalAddonFile.Description("litemod".equals(extension) ? "LiteLoader Mod" : "")
            );
        }

        if (!modInfo.isOld()) {
            localFiles.add(modInfo);
        }
    }

    public void analyze() throws IOException {
        lock.lock();
        try {
            gameVersion = instance.getVersion().toString();
            analyzer = instance.getAnalyzer();
        } catch (NoSuchGameInstanceException e) {
            throw new IOException(e);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void refresh() throws IOException {
        lock.lock();
        try {
            localFiles.clear();
            localMods.clear();

            analyze();

            boolean supportSubfolders = analyzer.has(GameComponentType.FORGE)
                    || analyzer.has(GameComponentType.QUILT)
                    || analyzer.has(GameComponentType.CLEANROOM)
                    || analyzer.has(GameComponentType.LITELOADER);

            if (Files.isDirectory(getDirectory())) {
                try (DirectoryStream<Path> modsDirectoryStream = Files.newDirectoryStream(getDirectory())) {
                    for (Path subitem : modsDirectoryStream) {
                        if (supportSubfolders && Files.isDirectory(subitem) && !".connector".equalsIgnoreCase(subitem.getFileName().toString())) {
                            try (DirectoryStream<Path> subitemDirectoryStream = Files.newDirectoryStream(subitem)) {
                                for (Path subsubitem : subitemDirectoryStream) {
                                    addModInfo(subsubitem);
                                }
                            }
                        } else {
                            addModInfo(subitem);
                        }
                    }
                }
            }

            updateSupportedLoaders();

            loaded = true;

            startBundledScan();
        } finally {
            lock.unlock();
        }
    }

    /// Starts reading the jars embedded in the loaded files on the I/O executor.
    ///
    /// Reading every jar a mod file embeds is slow enough to keep a mod list waiting, so the scan
    /// runs in the background and reports through [LocalModFile#bundledJarCountProperty()] and
    /// [#getRelationIndex()]. Results of a scan started before the newest one are discarded.
    private void startBundledScan() {
        long token = ++bundledScanToken;
        // The snapshot of the previous scan stays visible until the new one lands, and is reported
        // as not ready meanwhile, so a caller never mistakes a scan in flight for a clean result.
        relationIndexReady = false;

        String version = gameVersion;
        List<ScanItem> items = new ArrayList<>(localFiles.size());
        for (LocalModFile file : localFiles) {
            items.add(new ScanItem(file.getFile(), file, file.isActive()));
        }

        CompletableFuture
                .supplyAsync(() -> scanBundled(items, version), Schedulers.io())
                .handleAsync((result, throwable) -> {
                    if (throwable != null) {
                        LOG.warning("Failed to scan the jars embedded in the mod files", throwable);
                    } else {
                        applyBundledScan(token, result);
                    }
                    return null;
                }, Schedulers.javafx());
    }

    /// Reads the given files off the JavaFX thread.
    private static ScanResult scanBundled(List<ScanItem> items, @Nullable String gameVersion) {
        List<JarParseResult> parsed = JarParser.DEFAULT.parseAll(items.stream().map(ScanItem::file).toList());
        ModRelationIndex.Builder index = ModRelationIndex.builder(gameVersion);
        List<ScannedFile> files = new ArrayList<>(items.size());

        for (int i = 0; i < items.size(); i++) {
            ScanItem item = items.get(i);
            JarNode jar = parsed.get(i).jar();
            index.file(item.file(), item.active(), jar);

            List<JarNode> embedded = jar == null ? List.of() : jar.descendants();
            List<ModInfo> mods = new ArrayList<>(0);
            for (JarNode node : embedded) {
                mods.addAll(node.getMods());
            }
            files.add(new ScannedFile(item.modFile(), embedded.size(), mods));
        }

        return new ScanResult(files, index.build());
    }

    /// Records the result of a finished scan on the JavaFX thread.
    private void applyBundledScan(long token, ScanResult result) {
        lock.lock();
        try {
            if (token != bundledScanToken)
                return;

            for (ScannedFile file : result.files()) {
                file.modFile().setBundledJarCount(file.bundledJarCount());
            }

            // An embedded jar is a mod the loader loads too, so it is answered for by id as well.
            // The ids are rebuilt from the scan: a jar that is no longer embedded is dropped, and
            // only files the loader actually loads register their embedded ids.
            localMods.clear();
            for (LocalModFile file : localFiles) {
                getLocalMod(file.getId(), file.getModLoaderType()).getFiles().add(file);
            }
            for (ScannedFile file : result.files()) {
                if (!file.modFile().isActive())
                    continue;
                for (ModInfo info : file.embeddedMods()) {
                    String id = info.getId();
                    if (id != null && !id.isBlank())
                        getLocalMod(id, info.getLoader());
                }
            }

            relationIndex = result.index();
            relationIndexReady = true;

            // Mods such as Kilt and Connector only enable another loader once they are known, and
            // they may themselves be embedded in another file.
            updateSupportedLoaders();
        } finally {
            lock.unlock();
        }

        for (Runnable listener : List.copyOf(bundledScanListeners)) {
            listener.run();
        }
    }

    /// Returns what the installed mods provide and require, as of the last finished scan.
    public ModRelationIndex getRelationIndex() {
        return relationIndex;
    }

    /// Returns whether [#getRelationIndex()] describes the files as they are now.
    ///
    /// A scan in flight leaves the previous snapshot in place, so a caller that must not miss a
    /// dependency should treat a not-ready answer as unknown rather than as an empty result.
    public boolean isRelationIndexReady() {
        return relationIndexReady;
    }

    /// Rescans the embedded jars after the files changed state, without reloading the list.
    ///
    /// The dependency snapshot of [#getRelationIndex()] describes the state of the last scan, so
    /// enabling or disabling a file makes it stale until this method runs again.
    public void rescanBundledJars() {
        lock.lock();
        try {
            if (loaded)
                startBundledScan();
        } finally {
            lock.unlock();
        }
    }

    /// Adds the listener told after a scan changes the embedded jars or the supported loaders.
    ///
    /// The listener runs on the JavaFX thread, so a page can refresh what it derived from the
    /// manager without polling it.
    ///
    /// @param listener the listener to add
    public void addBundledScanListener(Runnable listener) {
        lock.lock();
        try {
            bundledScanListeners.add(Objects.requireNonNull(listener));
        } finally {
            lock.unlock();
        }
    }

    /// Removes a listener added with [#addBundledScanListener(Runnable)].
    ///
    /// @param listener the listener to remove
    public void removeBundledScanListener(Runnable listener) {
        lock.lock();
        try {
            bundledScanListeners.remove(listener);
        } finally {
            lock.unlock();
        }
    }

    /// A file to read in the background.
    ///
    /// @param file the file on disk
    /// @param modFile the loaded file the result belongs to
    /// @param active whether the loader loads it
    @NotNullByDefault
    private record ScanItem(Path file, LocalModFile modFile, boolean active) {
    }

    /// What reading one file found.
    ///
    /// @param modFile the loaded file
    /// @param bundledJarCount the number of jars embedded in it at any depth
    /// @param embeddedMods the mods those jars declare
    @NotNullByDefault
    private record ScannedFile(LocalModFile modFile, int bundledJarCount, List<ModInfo> embeddedMods) {
    }

    /// The outcome of one background scan.
    ///
    /// @param files what was found per file, in scan order
    /// @param index what the installed mods provide and require
    @NotNullByDefault
    private record ScanResult(List<ScannedFile> files, ModRelationIndex index) {
    }

    @Override
    public Comparator<LocalModFile> getComparator() {
        return LocalModFile::compareTo;
    }

    public @Unmodifiable List<LocalModFile> getLocalFiles() throws IOException {
        lock.lock();
        try {
            if (!loaded)
                refresh();
            return super.getLocalFiles();
        } finally {
            lock.unlock();
        }
    }

    public void addMod(Path file) throws IOException {
        if (!isFileNameMod(file))
            throw new IllegalArgumentException("File " + file + " is not a valid mod file.");

        lock.lock();
        try {
            if (!loaded)
                refresh();

            Path modsDirectory = getDirectory();
            Files.createDirectories(modsDirectory);

            Path newFile = modsDirectory.resolve(file.getFileName());
            FileUtils.copyFile(file, newFile);

            addModInfo(newFile);

            startBundledScan();
        } finally {
            lock.unlock();
        }
    }

    private void updateSupportedLoaders() {
        supportedLoaders.clear();

        if (this.analyzer == null) {
            Collections.addAll(supportedLoaders, ModLoaderType.values());
            return;
        }

        for (GameComponentType type : GameComponentType.values()) {
            if (type.isModLoader() && this.analyzer.has(type)) {
                ModLoaderType modLoaderType = type.getModLoaderType();
                if (modLoaderType != null) {
                    supportedLoaders.add(modLoaderType);

                    if (modLoaderType == ModLoaderType.CLEANROOM)
                        supportedLoaders.add(ModLoaderType.FORGE);
                }
            }
        }

        if (this.analyzer.has(GameComponentType.NEO_FORGE) && "1.20.1".equals(gameVersion)) {
            supportedLoaders.add(ModLoaderType.FORGE);
        }

        if (this.analyzer.has(GameComponentType.QUILT)) {
            supportedLoaders.add(ModLoaderType.FABRIC);
        }

        if (this.analyzer.has(GameComponentType.LEGACY_FABRIC)) {
            supportedLoaders.add(ModLoaderType.FABRIC);
        }

        if (this.analyzer.has(GameComponentType.FABRIC) && hasMod("kilt", ModLoaderType.FABRIC)) {
            supportedLoaders.add(ModLoaderType.FORGE);
            supportedLoaders.add(ModLoaderType.NEO_FORGE);
        }

        // Sinytra Connector
        if (this.analyzer.has(GameComponentType.NEO_FORGE) && (hasMod("connector", ModLoaderType.NEO_FORGE) || hasMod("connectormod", ModLoaderType.NEO_FORGE))
                || "1.20.1".equals(gameVersion) && this.analyzer.has(GameComponentType.FORGE) && hasMod("connectormod", ModLoaderType.FORGE)) {
            supportedLoaders.add(ModLoaderType.FABRIC);
        }
    }

    public void rollback(LocalModFile from, LocalModFile to) throws IOException {
        lock.lock();
        try {
            if (!loaded) {
                throw new IllegalStateException("ModManager Not loaded");
            }
            if (!localFiles.contains(from)) {
                throw new IllegalStateException("Rolling back an unknown mod " + from.getFileName());
            }
            if (from.isOld()) {
                throw new IllegalArgumentException("Rolling back an old mod " + from.getFileName());
            }
            if (!to.isOld()) {
                throw new IllegalArgumentException("Rolling back to an old path " + to.getFileName());
            }
            if (from.getFileName().equals(to.getFileName())) {
                // We cannot roll back to the mod with the same name.
                return;
            }

            LocalMod mod = Objects.requireNonNull(from.getMod());
            if (mod != to.getMod()) {
                throw new IllegalArgumentException("Rolling back mod " + from.getFileName() + " to a different mod " + to.getFileName());
            }
            if (!mod.getFiles().contains(from)
                    || !mod.getOldFiles().contains(to)) {
                throw new IllegalStateException("LocalMod state corrupt");
            }

            boolean active = from.isActive();
            from.setActive(true);
            from.setOld(true);
            to.setOld(false);
            to.setActive(active);
        } finally {
            lock.unlock();
        }
    }

    public Path disableMod(Path file) throws IOException {
        if (isOld(file)) return file; // no need to disable an old mod.

        String fileName = FileUtils.getName(file);
        if (fileName.endsWith(DISABLED_EXTENSION)) return file;

        Path disabled = file.resolveSibling(fileName + DISABLED_EXTENSION);
        if (Files.exists(file))
            Files.move(file, disabled, StandardCopyOption.REPLACE_EXISTING);
        return disabled;
    }

    public Path enableMod(Path file) throws IOException {
        if (isOld(file)) return file;
        Path enabled = file.resolveSibling(StringUtils.removeSuffix(FileUtils.getName(file), DISABLED_EXTENSION));
        if (Files.exists(file))
            Files.move(file, enabled, StandardCopyOption.REPLACE_EXISTING);
        return enabled;
    }

    public boolean isOld(Path file) {
        return FileUtils.getName(file).endsWith(OLD_EXTENSION);
    }

    public boolean isDisabled(Path file) {
        return FileUtils.getName(file).endsWith(DISABLED_EXTENSION);
    }

    public static boolean isFileNameMod(Path file) {
        String name = getLocalAddonName(file);
        return MOD_EXTENSIONS.contains(FileUtils.getExtension(name).toLowerCase(Locale.ROOT));
    }

    public static boolean isFileMod(Path modFile) {
        try (FileSystem fs = CompressingUtils.createReadOnlyZipFileSystem(modFile)) {
            if (Files.exists(fs.getPath("mcmod.info")) || Files.exists(fs.getPath("META-INF/mods.toml"))) {
                // Forge mod
                return true;
            }

            if (Files.exists(fs.getPath("fabric.mod.json"))) {
                // Fabric mod
                return true;
            }

            if (Files.exists(fs.getPath("quilt.mod.json"))) {
                // Quilt mod
                return true;
            }

            if (Files.exists(fs.getPath("litemod.json"))) {
                // Liteloader mod
                return true;
            }

            return false;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Check if "mods" directory has mod file named "fileName" no matter the mod is disabled, upgraded or not
     *
     * @param fileName name of the file whose existence is being checked
     * @return true if the file exists
     */
    public boolean hasSimpleMod(String fileName) {
        return Files.exists(getDirectory().resolve(StringUtils.removeSuffix(fileName, DISABLED_EXTENSION)))
                || Files.exists(getDirectory().resolve(StringUtils.addSuffix(fileName, DISABLED_EXTENSION)))
                || Files.exists(getDirectory().resolve(StringUtils.removeSuffix(fileName, OLD_EXTENSION)))
                || Files.exists(getDirectory().resolve(StringUtils.addSuffix(fileName, OLD_EXTENSION)));
    }

    public Path getSimpleModPath(String fileName) {
        return getDirectory().resolve(fileName);
    }
}
