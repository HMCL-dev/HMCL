// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod;

import javafx.beans.property.ReadOnlyBooleanProperty;
import javafx.beans.property.ReadOnlyBooleanWrapper;
import org.jackhuang.hmcl.addon.AddonLoader;
import org.jackhuang.hmcl.addon.LocalAddonFile;
import org.jackhuang.hmcl.addon.LocalAddonManager;
import org.jackhuang.hmcl.addon.update.AddonUpdateConditions;
import org.jackhuang.hmcl.image.ImageLoader;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.function.ExceptionalFunction;
import org.jackhuang.hmcl.util.io.CompressingUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.tree.ZipFileTree;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/**
 *
 * @author huangyuhui
 */
public final class LocalModFile extends LocalAddonFile<LocalModFile> {

    private Path file;
    private final ModManager modManager;
    private final LocalMod mod;
    private final String name;
    private final Description description;
    private final String authors;
    private final String version;
    private final String gameVersion;
    private final String url;
    private final String fileName;
    private final String logoPath;
    private final List<String> archiveEntries;
    private final ReadOnlyBooleanWrapper activeProperty;

    public LocalModFile(ModManager modManager, LocalMod mod, Path file, String name, Description description) {
        this(modManager, mod, file, name, description, "", "", "", "", "");
    }

    public LocalModFile(ModManager modManager, LocalMod mod, Path file, String name, Description description, String authors, String version, String gameVersion, String url, String logoPath) {
        this(modManager, mod, file, name, description, authors, version, gameVersion, url, logoPath, List.of());
    }

    public LocalModFile(ModManager modManager, LocalMod mod, Path file, String name, Description description,
                        String authors, String version, String gameVersion, String url, String logoPath, List<String> archiveEntries) {
        super();
        this.modManager = modManager;
        this.mod = mod;
        this.file = file;
        this.name = name;
        this.description = description;
        this.authors = authors;
        this.version = version;
        this.gameVersion = gameVersion;
        this.url = url;
        this.logoPath = logoPath;
        this.archiveEntries = List.copyOf(archiveEntries);

        activeProperty = new ReadOnlyBooleanWrapper(this, "active", !modManager.isDisabled(file));

        fileName = FileUtils.getNameWithoutExtension(LocalAddonManager.getLocalAddonName(file));

        if (isOld()) {
            mod.getOldFiles().add(this);
        } else {
            mod.getFiles().add(this);
        }
    }

    public ModManager getModManager() {
        return modManager;
    }

    public LocalMod getMod() {
        return mod;
    }

    @Override
    public Path getFile() {
        return file;
    }

    public ModLoaderType getModLoaderType() {
        return mod.getModLoaderType();
    }

    public String getId() {
        return mod.getId();
    }

    public String getName() {
        return name;
    }

    public <T> T readArchive(ExceptionalFunction<ZipFileTree, T, IOException> reader) throws IOException {
        try (ZipFileTree tree = CompressingUtils.openZipTree(getFile())) {
            return readArchive(tree, 0, reader);
        }
    }

    private <T> T readArchive(ZipFileTree tree, int depth, ExceptionalFunction<ZipFileTree, T, IOException> reader) throws IOException {
        if (depth == archiveEntries.size()) {
            return reader.apply(tree);
        }

        return readEmbeddedArchive(tree, archiveEntries.get(depth),
                embedded -> readArchive(embedded, depth + 1, reader));
    }

    public static <T> T readEmbeddedArchive(ZipFileTree tree, String entryName,
                                            ExceptionalFunction<ZipFileTree, T, IOException> reader) throws IOException {
        Path tempFile = Files.createTempFile("hmcl-", ".zip");
        try {
            try (var input = tree.getInputStream(entryName)) {
                Files.copy(input, tempFile, StandardCopyOption.REPLACE_EXISTING);
            }
            try (ZipFileTree embedded = CompressingUtils.openZipTree(tempFile)) {
                return reader.apply(embedded);
            }
        } finally {
            Files.deleteIfExists(tempFile);
        }
    }

    public Description getDescription() {
        return description;
    }

    public String getAuthors() {
        return authors;
    }

    public String getVersion() {
        return version;
    }

    public String getGameVersion() {
        return gameVersion;
    }

    public String getUrl() {
        return url;
    }

    public <I> @Nullable I loadIcon(ImageLoader<I> loader) {
        if (StringUtils.isBlank(logoPath))
            return null;

        try (var zipFileTree = CompressingUtils.openZipTree(getFile())) {
            @Nullable var iconEntry = zipFileTree.getEntry(logoPath);
            if (iconEntry == null)
                return null;

            try (var inputStream = zipFileTree.getInputStream(iconEntry)) {
                return loader.load(inputStream, name, 80, 80, true, true);
            }
        } catch (Exception e) {
            LOG.warning("Failed to load mod icon: " + getFile(), e);
            return null;
        }
    }

    public ReadOnlyBooleanProperty activeProperty() {
        return activeProperty.getReadOnlyProperty();
    }

    public boolean isActive() {
        return activeProperty.get();
    }

    public void setActive(boolean active) throws IOException {
        if (isOld() || active == isActive()) {
            return;
        }

        Path path = file.toAbsolutePath();
        file = active ? modManager.enableMod(path) : modManager.disableMod(path);
        activeProperty.set(active);
    }

    @Override
    public String getFileName() {
        return fileName;
    }

    public boolean isOld() {
        return modManager.isOld(file);
    }

    @Override
    public void setOld(boolean old) throws IOException {
        file = modManager.setOld(this, old);

        if (old) {
            mod.getFiles().remove(this);
            mod.getOldFiles().add(this);
        } else {
            mod.getOldFiles().remove(this);
            mod.getFiles().add(this);
        }
    }

    @Override
    public boolean keepOldFiles() {
        return true;
    }

    @Override
    public void markDisabled() throws IOException {
        file = modManager.disableMod(file);
    }

    @Override
    public void delete() throws IOException {
        Files.deleteIfExists(file);
    }

    @Override
    protected AddonUpdateConditions getTargetVersionRestrictions() {
        return new AddonUpdateConditions(v -> v.loaders().stream().map(AddonLoader::type).collect(Collectors.toSet()).contains(getModLoaderType()));
    }

    @Override
    public boolean equals(Object obj) {
        return obj instanceof LocalModFile && Objects.equals(getFileName(), ((LocalModFile) obj).getFileName());
    }

    @Override
    public int hashCode() {
        return Objects.hash(getFileName());
    }
}
