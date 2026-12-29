// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.update;

import com.google.gson.JsonParseException;
import org.jackhuang.hmcl.addon.LocalAddonFile;
import org.jackhuang.hmcl.addon.RemoteAddon;
import org.jackhuang.hmcl.addon.repository.CurseForgeRemoteAddonRepository;
import org.jackhuang.hmcl.addon.repository.CurseForgeRemoteAddonRepository.FileListQuery;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.task.TaskStage;
import org.jackhuang.hmcl.util.Pair;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;
import org.jetbrains.annotations.UnmodifiableView;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import static org.jackhuang.hmcl.addon.repository.CurseForgeRemoteAddonRepository.FINGERPRINT_BATCH_SIZE;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Checks CurseForge and Modrinth concurrently and selects the newest updates per addon.
@NotNullByDefault
public class AddonCheckUpdatesTask extends Task<AddonUpdates> {
    /// Checking for addon updates.
    public static final TaskStage STAGE = new TaskStage.Simple("update.checking");

    /// One counted check per addon, in input order.
    private final @Unmodifiable List<Task<@Nullable Pair<AddonUpdate, @Nullable AddonUpdate>>> dependents;

    /// Shares in-flight and successful file list queries within this check.
    private final ConcurrentMap<FileListQuery, FutureTask<@Unmodifiable List<RemoteAddon.Version>>> curseForgeFileLists = new ConcurrentHashMap<>();

    /// Creates checks for the supplied addons against the specified game version.
    public AddonCheckUpdatesTask(DownloadProvider downloadProvider, String gameVersion, Collection<? extends LocalAddonFile<?>> addons) {
        @Unmodifiable List<Path> addonFiles = addons.stream().filter(addon -> addon.getTargetVersionRestrictions() != null)
                .map(LocalAddonFile::getFile).distinct().toList();
        Map<Path, VersionBatch> batches = new HashMap<>();
        if (addonFiles.size() > 1) {
            for (int start = 0; start < addonFiles.size(); start += FINGERPRINT_BATCH_SIZE) {
                @UnmodifiableView List<Path> files = addonFiles.subList(start, Math.min(start + FINGERPRINT_BATCH_SIZE, addonFiles.size()));
                var batch = new VersionBatch(files);
                files.forEach(file -> batches.put(file, batch));
            }
        }

        dependents = addons.stream().map(addon -> {
            @Nullable VersionBatch batch = batches.get(addon.getFile());
            var curseForge = checkUpdates(downloadProvider, gameVersion, addon, RemoteAddon.Source.CURSEFORGE, batch)
                    .setName(addon.getFileName()).setSignificance(Task.Significance.MAJOR);
            var modrinth = checkUpdates(downloadProvider, gameVersion, addon, RemoteAddon.Source.MODRINTH, batch)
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

    /// Collects available updates from all checks that completed successfully.
    @Override
    public AddonUpdates execute(TaskExecutionContext context) {
        context.addStageItems(dependents.size());
        context.tryRunAll(dependents);
        List<AddonUpdate> commonUpdates = new ArrayList<>(), releaseUpdates = new ArrayList<>();
        dependents.stream().map(Task::resultNowOrNull).filter(Objects::nonNull)
                .forEachOrdered(pair -> {
                    commonUpdates.add(pair.key());
                    if (pair.value() != null) releaseUpdates.add(pair.value());
                });
        return new AddonUpdates(commonUpdates, releaseUpdates);
    }

    /// Shares a separate lookup per repository among checks for the same group of files.
    private static final class VersionBatch {
        /// Distinct paths assigned to this request.
        private final @UnmodifiableView List<Path> files;

        /// Selects the first CurseForge worker to perform the fingerprint lookup.
        private final AtomicBoolean started = new AtomicBoolean();

        /// The fingerprint matches observed by every CurseForge check in this batch.
        private final CompletableFuture<@Unmodifiable Map<Path, Optional<RemoteAddon.Version>>> result = new CompletableFuture<>();

        /// The Modrinth request, run by the first Modrinth worker to reach this batch.
        private final FutureTask<@Unmodifiable Map<Path, Optional<RemoteAddon.Version>>> modrinth;

        /// Creates a batch without reading any files.
        private VersionBatch(@UnmodifiableView List<Path> files) {
            this.files = files;
            modrinth = new FutureTask<>(() -> {
                @Unmodifiable Map<Path, RemoteAddon.Version> matches;
                try {
                    matches = RemoteAddon.Source.MODRINTH.getRepository().getRemoteVersionsByLocalFiles(files);
                } catch (IOException | JsonParseException e) {
                    LOG.warning("Failed to match a batch of Modrinth files", e);
                    matches = Map.of();
                }
                Map<Path, Optional<RemoteAddon.Version>> versions = new HashMap<>();
                for (Path file : files) {
                    versions.put(file, Optional.ofNullable(matches.get(file)));
                }
                return Map.copyOf(versions);
            });
        }

        /// Runs the lookup once or waits for the worker already performing it.
        private @Unmodifiable Map<Path, Optional<RemoteAddon.Version>> lookup(RemoteAddon.Source source, BooleanSupplier cancelled)
                throws InterruptedException, ExecutionException {
            if (source == RemoteAddon.Source.MODRINTH) {
                modrinth.run();
                return modrinth.get();
            }
            if (started.compareAndSet(false, true)) {
                try {
                    result.complete(CurseForgeRemoteAddonRepository.getRemoteVersionsByLocalFiles(files, cancelled));
                } catch (Throwable failure) {
                    result.completeExceptionally(failure);
                }
            }
            return result.get();
        }
    }

    /// Creates a check for one source. An I/O failure leaves the other source's candidates available.
    private Task<@Nullable Pair<AddonUpdate, @Nullable AddonUpdate>> checkUpdates(
            DownloadProvider downloadProvider, String gameVersion, LocalAddonFile<?> addon,
            RemoteAddon.Source source, @Nullable VersionBatch batch) {
        return new Task<>() {
            /// Runs local hashing and remote queries on the I/O scheduler.
            @Override
            protected Executor getExecutor() {
                return Schedulers.io();
            }

            /// Returns the overall and release candidates, or null if no update was found.
            @Override
            public @Nullable Pair<AddonUpdate, @Nullable AddonUpdate> execute(TaskExecutionContext context) throws Exception {
                context.checkCancellation();
                if (!source.getRepository().isAvailable()) return null;
                try {
                    @Unmodifiable Map<Path, Optional<RemoteAddon.Version>> versions = batch == null
                            ? Map.of() : batch.lookup(source, context::isCancelled);
                    context.checkCancellation();
                    return addon.checkUpdates(downloadProvider, gameVersion, source, versions, AddonCheckUpdatesTask.this::getCurseForgeFileList);
                } catch (IOException | JsonParseException e) {
                    LOG.warning(String.format("Cannot check update for addon %s.", addon.getFileName()), e);
                    return null;
                }
            }
        };
    }

    /// Selects the newest overall and release candidates independently, preferring CurseForge on ties.
    private static @Nullable Pair<AddonUpdate, @Nullable AddonUpdate> mergeCandidates(
            @Nullable Pair<AddonUpdate, @Nullable AddonUpdate> curseForge,
            @Nullable Pair<AddonUpdate, @Nullable AddonUpdate> modrinth) {
        if (curseForge == null) return modrinth;
        if (modrinth == null) return curseForge;

        AddonUpdate candidate = curseForge.key().targetVersion().datePublished().isBefore(modrinth.key().targetVersion().datePublished())
                ? modrinth.key() : curseForge.key();
        @Nullable AddonUpdate release = curseForge.value();
        @Nullable AddonUpdate modrinthRelease = modrinth.value();
        if (modrinthRelease != null && (release == null
                || release.targetVersion().datePublished().isBefore(modrinthRelease.targetVersion().datePublished()))) {
            release = modrinthRelease;
        }
        return Pair.pair(candidate, release);
    }

    /// Returns a fresh stream over a shared file list. Failed requests may be retried.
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
            @Nullable Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error error) throw error;
            throw cause instanceof IOException io ? io : new IOException(cause);
        }
    }
}
