// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.update;

import org.jackhuang.hmcl.addon.LocalAddonFile;
import org.jackhuang.hmcl.addon.RemoteAddon;
import org.jackhuang.hmcl.addon.mod.LocalModFile;
import org.jackhuang.hmcl.addon.repository.CurseForgeRemoteAddonRepository;
import org.jackhuang.hmcl.addon.repository.CurseForgeRemoteAddonRepository.FileListQuery;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.task.CompletableFutureTask;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskCompletableFuture;
import org.jackhuang.hmcl.task.TaskStage;
import org.jackhuang.hmcl.util.Pair;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

import static org.jackhuang.hmcl.addon.repository.CurseForgeRemoteAddonRepository.FINGERPRINT_BATCH_SIZE;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

public class AddonCheckUpdatesTask extends Task<AddonUpdates> {
    /// Checking for addon updates.
    public static final TaskStage STAGE = new TaskStage.Simple("update.checking");

    private final List<Task<Pair<AddonUpdate, @Nullable AddonUpdate>>> dependents;
    private final List<Path> modFiles;
    private final Map<Path, FingerprintBatch> fingerprintBatches = new HashMap<>();
    private final ConcurrentMap<FileListQuery, FutureTask<List<RemoteAddon.Version>>> curseForgeFileLists = new ConcurrentHashMap<>();

    public AddonCheckUpdatesTask(DownloadProvider downloadProvider, String gameVersion, Collection<? extends LocalAddonFile<?>> addons) {
        modFiles = addons.stream().filter(LocalModFile.class::isInstance).map(LocalAddonFile::getFile).distinct().toList();
        dependents = addons.stream().map(addon -> {
            var curseForge = (addon instanceof LocalModFile && modFiles.size() > 1
                    ? fingerprintBatch(addon.getFile()).thenApplyAsync(Schedulers.io(),
                    versions -> checkUpdates(downloadProvider, gameVersion, addon, RemoteAddon.Source.CURSEFORGE, versions))
                    : Task.supplyAsync(Schedulers.io(),
                    () -> checkUpdates(downloadProvider, gameVersion, addon, RemoteAddon.Source.CURSEFORGE, Map.of())))
                    .setName(addon.getFileName()).setSignificance(Task.Significance.MAJOR);
            var modrinth = Task.supplyAsync(Schedulers.io(),
                            () -> checkUpdates(downloadProvider, gameVersion, addon, RemoteAddon.Source.MODRINTH, Map.of()))
                    .setSignificance(Task.Significance.MINOR);
            return Task.combine(curseForge, modrinth)
                    .thenApplyAsync(results -> mergeCandidates(results.key(), results.value()))
                    .setSignificance(Task.Significance.MINOR).withCounter();
        }).toList();
    }

    /// Returns the stage shared by this task and its counted items.
    @Override
    public TaskStage getStage() {
        return STAGE;
    }

    @Override
    public boolean doPreExecute() {
        return true;
    }

    /// Announces the item total before the executor runs the counted tasks.
    @Override
    public void preExecute() {
        addStageItems(dependents.size());
        curseForgeFileLists.clear();
        fingerprintBatches.clear();
        if (modFiles.size() > 1) {
            for (int start = 0; start < modFiles.size(); start += FINGERPRINT_BATCH_SIZE) {
                var files = modFiles.subList(start, Math.min(start + FINGERPRINT_BATCH_SIZE, modFiles.size()));
                var batch = new FingerprintBatch(files);
                files.forEach(file -> fingerprintBatches.put(file, batch));
            }
        }
    }

    private Task<Map<Path, Optional<RemoteAddon.Version>>> fingerprintBatch(Path file) {
        return new CompletableFutureTask<Map<Path, Optional<RemoteAddon.Version>>>() {
            @Override
            public CompletableFuture<Map<Path, Optional<RemoteAddon.Version>>> getFuture(TaskCompletableFuture executor) {
                return fingerprintBatches.get(file).getFuture(executor);
            }
        }.setSignificance(Task.Significance.MINOR);
    }

    private final class FingerprintBatch {
        private final List<Path> files;
        private CompletableFuture<Map<Path, Optional<RemoteAddon.Version>>> future;

        private FingerprintBatch(List<Path> files) {
            this.files = files;
        }

        private synchronized CompletableFuture<Map<Path, Optional<RemoteAddon.Version>>> getFuture(TaskCompletableFuture executor) {
            if (future == null) {
                future = executor.one(Task.supplyAsync(Schedulers.io(),
                                () -> CurseForgeRemoteAddonRepository.getRemoteVersionsByLocalFiles(files, AddonCheckUpdatesTask.this::isCancelled))
                        .setSignificance(Task.Significance.MINOR));
            }
            return future;
        }
    }

    private Pair<AddonUpdate, AddonUpdate> checkUpdates(
            DownloadProvider downloadProvider, String gameVersion, LocalAddonFile<?> addon, RemoteAddon.Source source,
            Map<Path, Optional<RemoteAddon.Version>> currentVersions) {
        if (isCancelled()) throw new CancellationException();
        try {
            if (source == RemoteAddon.Source.CURSEFORGE) {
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
