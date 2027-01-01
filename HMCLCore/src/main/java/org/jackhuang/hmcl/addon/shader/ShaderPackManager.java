// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.shader;

import kala.encdet.EncodingDetector;
import org.jackhuang.hmcl.addon.LocalAddonManager;
import org.jackhuang.hmcl.game.DefaultGameInstance;
import org.jackhuang.hmcl.util.PropertiesOrdered;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Manages the shader packs in one game instance's `shaderpacks` directory.
@NotNullByDefault
public final class ShaderPackManager extends LocalAddonManager<ShaderPackFile> {

    /// Comment written when saving Iris configuration files.
    private static final String IRIS_COMMENT =
            "This file stores configuration options for Iris, such as the currently active shaderpack";

    /// Whether the next list request can reuse the loaded packs.
    private boolean loaded;

    /// Creates a manager that scans the instance's shader packs on first use.
    public ShaderPackManager(DefaultGameInstance instance) {
        super(instance);
    }

    /// Returns the instance's shader pack directory without creating it.
    @Override
    public Path getDirectory() {
        return instance.getShadersDirectory();
    }

    /// Returns an unmodifiable snapshot of the packs, scanning on first use and after
    /// imports or removals. Call [#refresh()] to pick up external changes.
    @Override
    public @Unmodifiable List<ShaderPackFile> getLocalFiles() throws IOException {
        lock.lock();
        try {
            if (!loaded)
                refresh();
            return super.getLocalFiles();
        } finally {
            lock.unlock();
        }
    }

    /// Orders packs by their file names as defined by [ShaderPackFile#compareTo(ShaderPackFile)].
    @Override
    public Comparator<ShaderPackFile> getComparator() {
        return ShaderPackFile::compareTo;
    }

    /// Replaces the loaded set with recognized packs in the shader pack directory.
    /// A missing directory yields an empty set. Unreadable archives are logged and skipped.
    /// If listing fails, the next [#getLocalFiles()] retries the scan.
    @Override
    public void refresh() throws IOException {
        lock.lock();
        try {
            loaded = false;
            localFiles.clear();
            Path directory = getDirectory();
            if (Files.isDirectory(directory)) {
                try (var entries = Files.newDirectoryStream(directory)) {
                    for (Path file : entries) {
                        try {
                            @Nullable ShaderPackFile pack = ShaderPackFile.fromFile(this, file);
                            if (pack != null)
                                localFiles.add(pack);
                        } catch (IOException e) {
                            LOG.warning("Failed to load shader pack " + file, e);
                        }
                    }
                }
            }
            loaded = true;
        } finally {
            lock.unlock();
        }
    }

    /// Copies a recognized pack under its original name into the instance's shader pack
    /// directory, creating it if necessary. Matching files are replaced and unrelated
    /// entries in existing directories are retained. A failed copy may leave partial results.
    ///
    /// @param file the source archive or directory, which must have a file name and
    ///             must not contain the destination directory
    /// @throws IllegalArgumentException if [ShaderPackFile#isFileShaderPack(Path)] rejects the source
    /// @throws IOException if the pack cannot be copied
    public void importShaderPack(Path file) throws IOException {
        lock.lock();
        try {
            if (!ShaderPackFile.isFileShaderPack(file))
                throw new IllegalArgumentException("Not a shader pack: " + file);

            loaded = false;
            FileUtils.copyTo(file, getDirectory());
        } finally {
            lock.unlock();
        }
    }

    /// Deletes the given packs managed by this instance, including directory contents.
    /// Packs belonging to other managers are ignored. Deletion stops at the first failure
    /// without restoring files already deleted.
    ///
    /// @throws IOException if a pack cannot be deleted
    public void removeShaderPacks(List<ShaderPackFile> files) throws IOException {
        lock.lock();
        try {
            for (ShaderPackFile file : files) {
                if (file.manager == this) {
                    loaded = false;
                    file.delete();
                }
            }
        } finally {
            lock.unlock();
        }
    }

    /// Renames a shader pack's sibling configuration file and updates Iris and OptiFine
    /// references when the pack is replaced under a different file name.
    ///
    /// @param pack the updated shader pack whose original file name is being replaced
    /// @param newFileNameWithExt the replacement file name with extension
    public void updateConfig(ShaderPackFile pack, String newFileNameWithExt) {
        String oldFileNameWithExt = pack.getFileNameWithExtension();
        if (oldFileNameWithExt.equals(newFileNameWithExt))
            return;

        lock.lock();
        try {
            Path shaderConfigPath = pack.getFile().resolveSibling(oldFileNameWithExt + ".txt");
            if (Files.isRegularFile(shaderConfigPath)) {
                Path newConfigPath = pack.getFile().resolveSibling(newFileNameWithExt + ".txt");
                try {
                    Files.move(shaderConfigPath, newConfigPath);
                } catch (IOException e) {
                    LOG.warning("Failed to rename shader config file " + shaderConfigPath, e);
                }
            }

            iris:
            {
                Path irisConf = instance.getRunDirectory().resolve("config").resolve("iris.properties");
                if (!Files.isRegularFile(irisConf)) break iris;

                var prop = new Properties();
                try (InputStream in = Files.newInputStream(irisConf)) {
                    prop.load(in);
                } catch (IOException e) {
                    LOG.warning("Failed to load Iris config from " + irisConf, e);
                    break iris;
                }

                if (oldFileNameWithExt.equals(prop.getProperty("shaderPack"))) {
                    prop.setProperty("shaderPack", newFileNameWithExt);
                    try (OutputStream out = Files.newOutputStream(irisConf)) {
                        prop.store(out, IRIS_COMMENT);
                    } catch (IOException e) {
                        LOG.warning("Failed to save Iris config to " + irisConf, e);
                    }
                }
            }

            optifine:
            {
                Path optifineConf = instance.getRunDirectory().resolve("optionsshaders.txt");
                if (!Files.isRegularFile(optifineConf)) break optifine;

                byte[] bytes;
                try {
                    bytes = Files.readAllBytes(optifineConf);
                } catch (IOException | UncheckedIOException e) {
                    LOG.warning("Failed to read OptiFine shaders options from " + optifineConf, e);
                    break optifine;
                }

                EncodingDetector.@Nullable Encoding bestEncoding = EncodingDetector.MODERN_WEB.detect(bytes).bestEncoding();
                if (bestEncoding == EncodingDetector.Encoding.ASCII)
                    bestEncoding = EncodingDetector.Encoding.UTF_8;
                @Nullable Charset approximate = bestEncoding != null ? bestEncoding.approximateCharset() : null;
                Charset encoding = approximate != null ? approximate : StandardCharsets.UTF_8;

                var prop = new PropertiesOrdered();
                try (var reader = new InputStreamReader(new ByteArrayInputStream(bytes), encoding)) {
                    prop.load(reader);
                } catch (IOException e) {
                    LOG.warning("Failed to read OptiFine shaders options from " + optifineConf, e);
                    break optifine;
                }

                if (oldFileNameWithExt.equals(prop.getProperty("shaderPack"))) {
                    prop.setProperty("shaderPack", newFileNameWithExt);
                    try (Writer writer = Files.newBufferedWriter(optifineConf, encoding)) {
                        prop.store(writer, null);
                    } catch (IOException e) {
                        LOG.warning("Failed to save OptiFine config to " + optifineConf, e);
                    }
                }
            }
        } finally {
            lock.unlock();
        }
    }
}
