// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.update;

import org.jackhuang.hmcl.addon.LocalAddonFile;
import org.jackhuang.hmcl.addon.RemoteAddon;
import org.jackhuang.hmcl.addon.mod.LocalModFile;
import org.jackhuang.hmcl.addon.repository.CurseForgeRemoteAddonRepository;
import org.jackhuang.hmcl.addon.repository.CurseForgeRemoteAddonRepository.FileListQuery;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.util.Pair;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.stream.Stream;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

public class AddonCheckUpdatesTask extends Task<AddonUpdates> {
    private final List<Task<Pair<AddonUpdate, @Nullable AddonUpdate>>> dependents;
    private final List<Path> modFiles;
    private FutureTask<Map<Path, Optional<RemoteAddon.Version>>> curseForgeVersions;
    private final ConcurrentMap<FileListQuery, FutureTask<List<RemoteAddon.Version>>> curseForgeFileLists = new ConcurrentHashMap<>();

    public AddonCheckUpdatesTask(DownloadProvider downloadProvider, String gameVersion, Collection<? extends LocalAddonFile<?>> addons) {
        modFiles = addons.stream().filter(LocalModFile.class::isInstance).map(LocalAddonFile::getFile).toList();
        dependents = addons.stream().map(addon -> {
            var curseForge = Task.supplyAsync(Schedulers.io(),
                            () -> checkUpdates(downloadProvider, gameVersion, addon, RemoteAddon.Source.CURSEFORGE))
                    .setName(addon.getFileName()).setSignificance(TaskSignificance.MAJOR);
            var modrinth = Task.supplyAsync(Schedulers.io(),
                            () -> checkUpdates(downloadProvider, gameVersion, addon, RemoteAddon.Source.MODRINTH))
                    .setSignificance(TaskSignificance.MINOR);
            return Task.combine(curseForge, modrinth)
                    .thenApplyAsync(results -> mergeCandidates(results.key(), results.value()))
                    .setSignificance(TaskSignificance.MINOR).withCounter("update.checking");
        }).toList();

        setStage("update.checking");
        getProperties().put("total", dependents.size());
    }

    @Override
    public boolean doPreExecute() {
        return true;
    }

    @Override
    public void preExecute() {
        notifyPropertiesChanged();
        curseForgeFileLists.clear();
        curseForgeVersions = modFiles.size() > 1
                ? new FutureTask<>(() -> CurseForgeRemoteAddonRepository.getRemoteVersionsByLocalFiles(modFiles, this::isCancelled))
                : null;
    }

    private Pair<AddonUpdate, AddonUpdate> checkUpdates(
            DownloadProvider downloadProvider, String gameVersion, LocalAddonFile<?> addon, RemoteAddon.Source source)
            throws InterruptedException, ExecutionException {
        if (isCancelled()) throw new CancellationException();
        try {
            if (source == RemoteAddon.Source.CURSEFORGE) {
                Map<Path, Optional<RemoteAddon.Version>> currentVersions = Map.of();
                var fingerprints = curseForgeVersions;
                if (addon instanceof LocalModFile && fingerprints != null) {
                    fingerprints.run();
                    currentVersions = fingerprints.get();
                    if (isCancelled()) throw new CancellationException();
                }
                return addon.checkUpdates(downloadProvider, gameVersion, source, currentVersions, this::getCurseForgeFileList);
            }
            return addon.checkUpdates(downloadProvider, gameVersion, source);
        } catch (IOException e) {
            LOG.warning(String.format("Cannot check update for addon %s.", addon.getFileName()), e);
            return null;
        }
    }

    private static Pair<AddonUpdate, AddonUpdate> mergeCandidates(
            Pair<AddonUpdate, AddonUpdate> curseForge, Pair<AddonUpdate, AddonUpdate> modrinth) {
        if (curseForge == null) return modrinth;
        if (modrinth == null) return curseForge;

        AddonUpdate candidate = curseForge.key().targetVersion().datePublished().isBefore(modrinth.key().targetVersion().datePublished())
                ? modrinth.key() : curseForge.key();
        AddonUpdate release = curseForge.value();
        AddonUpdate modrinthRelease = modrinth.value();
        if (modrinthRelease != null && (release == null
                || release.targetVersion().datePublished().isBefore(modrinthRelease.targetVersion().datePublished()))) {
            release = modrinthRelease;
        }
        return Pair.pair(candidate, release);
    }

    private Stream<RemoteAddon.Version> getCurseForgeFileList(FileListQuery query) throws IOException {
        var request = curseForgeFileLists.computeIfAbsent(query, key -> new FutureTask<>(() -> key.fetch().toList()));
        request.run();
        try {
            return request.get().stream();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        } catch (ExecutionException e) {
            curseForgeFileLists.remove(query, request);
            var cause = e.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error error) throw error;
            throw cause instanceof IOException io ? io : new IOException(cause);
        }
    }

    @Override
    public Collection<? extends Task<?>> getDependents() {
        return dependents;
    }

    @Override
    public boolean isRelyingOnDependents() {
        return false;
    }

    @Override
    public void execute() throws Exception {
        List<AddonUpdate> commonUpdates = new ArrayList<>(), releaseUpdates = new ArrayList<>();
        dependents.stream().map(Task::getResult).filter(Objects::nonNull)
                .forEachOrdered(pair -> {
                    commonUpdates.add(pair.key());
                    if (pair.value() != null) releaseUpdates.add(pair.value());
                });
        setResult(new AddonUpdates(commonUpdates, releaseUpdates));
    }
}
