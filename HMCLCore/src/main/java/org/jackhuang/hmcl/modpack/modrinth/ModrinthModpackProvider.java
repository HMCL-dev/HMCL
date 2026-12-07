// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.modpack.modrinth;

import com.google.gson.JsonParseException;
import kala.compress.archivers.zip.ZipArchiveReader;
import org.jackhuang.hmcl.addon.RemoteAddon;
import org.jackhuang.hmcl.addon.repository.ModrinthRemoteAddonRepository;
import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.game.DefaultGameInstance;
import org.jackhuang.hmcl.game.GameInstanceID;
import org.jackhuang.hmcl.modpack.*;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.SimpleMultimap;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.io.CompressingUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.*;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

@NotNullByDefault
public final class ModrinthModpackProvider implements ModpackProvider {
    public static final ModrinthModpackProvider INSTANCE = new ModrinthModpackProvider();

    @Override
    public String getName() {
        return "Modrinth";
    }

    @Override
    public Task<?> createCompletionTask(DefaultDependencyManager dependencyManager, DefaultGameInstance instance) {
        return new ModrinthCompletionTask(dependencyManager, instance);
    }

    @Override
    public Task<?> createUpdateTask(
            DefaultDependencyManager dependencyManager,
            DefaultGameInstance instance,
            Path zipFile,
            Modpack modpack,
            @Nullable Set<String> excludedFiles) throws MismatchedModpackTypeException {
        if (!(modpack.getManifest() instanceof ModrinthManifest modrinthManifest))
            throw new MismatchedModpackTypeException(getName(), modpack.getManifest().getProvider().getName());

        return new ModpackUpdateTask(instance, new ModrinthInstallTask(dependencyManager, zipFile, modpack, modrinthManifest, instance, null, excludedFiles));
    }

    @Override
    public Modpack readManifest(ZipArchiveReader zip, Path file) throws IOException, JsonParseException {
        try {
            ModrinthManifest manifest = JsonUtils.fromNonNullJson(CompressingUtils.readTextZipEntry(zip, "modrinth.index.json"), ModrinthManifest.class);

            return new Modpack(manifest.name(), "", manifest.versionId(), manifest.getGameVersion(), manifest.summary(), manifest) {
                @Override
                public Task<?> getInstallTask(
                        DefaultDependencyManager dependencyManager,
                        Path zipFile,
                        GameInstanceID instanceId,
                        String iconUrl,
                        @Nullable Set<String> excludedFiles) {
                    return new ModrinthInstallTask(dependencyManager, zipFile, this, manifest, instanceId, iconUrl, excludedFiles);
                }
            };
        } catch (IOException | JsonParseException ex) {
            try (var os = new PrintStream("/dev/stdout")) {
                ex.printStackTrace(os);
            }
            throw ex;
        }
    }

    @Override
    public ModpackManifest loadFiles(DownloadProvider downloadProvider, ModpackManifest manifest1) {
        if (!(manifest1 instanceof ModrinthManifest manifest))
            throw new IllegalArgumentException("Manifest is not a ModrinthManifest");
        SimpleMultimap<String, ModrinthManifest.File, List<ModrinthManifest.File>> filesToFetch = new SimpleMultimap<>(HashMap::new, ArrayList::new);
        for (var file : manifest.files()) {
            if (file.optional() && !file.addonQueried()) {
                String sha1 = file.hashes().get("sha1");
                if (DigestUtils.isSha1Digest(sha1)) filesToFetch.put(sha1.toLowerCase(Locale.ROOT), file);
            }
        }

        Map<ModrinthManifest.File, RemoteAddon.Version> remoteVersions = new HashMap<>();
        try {
            Map<String, RemoteAddon.Version> fetched = ModrinthRemoteAddonRepository.getInstance().getRemoteVersionsBySHA1(filesToFetch.keys());
            for (Map.Entry<String, RemoteAddon.Version> entry : fetched.entrySet()) {
                String s = entry.getKey().toLowerCase(Locale.ROOT);
                RemoteAddon.Version version = entry.getValue();
                filesToFetch.get(s).forEach(f -> remoteVersions.put(f, version));
            }
        } catch (IOException | JsonParseException e) {
            LOG.warning("Failed to fetch mod ids", e);
            return manifest;
        }
        return manifest.withFiles(manifest.files().parallelStream().map(file -> {
            if (file.optional() && !file.addonQueried()) {
                if (!remoteVersions.containsKey(file)) return file.withAddon(null);
                try {
                    return file.withAddon(ModrinthRemoteAddonRepository.getInstance().getAddonById(
                            downloadProvider,
                            remoteVersions.get(file).projectId()
                    ));
                } catch (IOException | JsonParseException e) {
                    LOG.warning("Unable to fetch the mod id for " + file.fileName(), e);
                }
            }
            return file;
        }).toList());
    }
}
