// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.update;

import org.jackhuang.hmcl.addon.LocalAddonFile;
import org.jackhuang.hmcl.addon.RemoteAddon;
import org.jackhuang.hmcl.addon.mod.LocalModFile;
import org.jackhuang.hmcl.addon.repository.CurseForgeRemoteAddonRepository;
import org.jackhuang.hmcl.addon.repository.CurseForgeRemoteAddonRepository.FileListQuery;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.game.HMCLGameInstance;
import org.jackhuang.hmcl.setting.DownloadProviders;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.task.TaskStage;
import org.jackhuang.hmcl.ui.Controllers;
import org.jackhuang.hmcl.ui.construct.MessageDialogPane;
import org.jackhuang.hmcl.ui.construct.TaskDialogPane;
import org.jackhuang.hmcl.ui.instances.AddonUpdatesPage;
import org.jackhuang.hmcl.util.Pair;
import org.jackhuang.hmcl.util.TaskCancellationAction;
import org.jackhuang.hmcl.util.versioning.GameVersionNumber;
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
import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Checks CurseForge and Modrinth concurrently and selects the newest updates per addon.
@NotNullByDefault
public class AddonCheckUpdatesTask extends Task<AddonUpdates> {
    /// Checking for addon updates.
    public static final TaskStage STAGE = new TaskStage.Simple("update.checking");

    /// Submits an update check and opens the results for the supplied directory if updates are available.
    /// Cancellation dismisses the check without reporting a failure.
    ///
    /// @param instance the instance whose game version determines compatible updates
    /// @param addons the local addons to check
    /// @param addonsDirectory the target directory for updates selected on the results page
    /// @return the task dialog for the submitted check
    public static TaskDialogPane openAddonsCheckUpdateDialog(HMCLGameInstance instance, Collection<? extends LocalAddonFile<?>> addons, Path addonsDirectory) {
        return Controllers.taskDialog(
                Task.composeOptionalAsync(() -> {
                    GameVersionNumber version = instance.getVersion();
                    if (version == GameVersionNumber.unknown()) {
                        LOG.warning("Failed to check for updates, due to unable to get instance game version");
                        return null;
                    }
                    return new AddonCheckUpdatesTask(DownloadProviders.getDownloadProvider(), version.toString(), addons);
                }).whenCompleteAsync(Schedulers.javafx(), (result, exception) -> {
                    if (exception instanceof CancellationException) return;
                    if (exception != null || result == null) {
                        Controllers.dialog(i18n("addon.check_update.failed_check"), i18n("message.failed"), MessageDialogPane.MessageType.ERROR);
                        if (exception != null) LOG.warning("Failed to check for updates", exception);
                    } else if (result.commonUpdates().isEmpty()) {
                        Controllers.dialog(i18n("addon.check_update.empty"));
                    } else {
                        Controllers.navigateForward(new AddonUpdatesPage(DownloadProviders.getDownloadProvider(), addonsDirectory, result));
                    }
                }).withStageHints(STAGE),
                i18n("addon.check_update"), TaskCancellationAction.NORMAL);
    }

    /// One counted check per addon, in input order.
    private final @Unmodifiable List<Task<@Nullable Pair<AddonUpdate, @Nullable AddonUpdate>>> dependents;

    /// Shares in-flight and successful file list queries within this check.
    private final ConcurrentMap<FileListQuery, FutureTask<@Unmodifiable List<RemoteAddon.Version>>> curseForgeFileLists = new ConcurrentHashMap<>();

    /// Creates checks for the supplied addons against the specified game version.
    public AddonCheckUpdatesTask(DownloadProvider downloadProvider, String gameVersion, Collection<? extends LocalAddonFile<?>> addons) {
        setSignificance(Task.Significance.MODERATE);

        @Unmodifiable List<Path> modFiles = addons.stream().filter(LocalModFile.class::isInstance)
                .map(LocalAddonFile::getFile).distinct().toList();
        Map<Path, FingerprintBatch> batches = new HashMap<>();
        if (modFiles.size() > 1) {
            for (int start = 0; start < modFiles.size(); start += FINGERPRINT_BATCH_SIZE) {
                @UnmodifiableView List<Path> files = modFiles.subList(start, Math.min(start + FINGERPRINT_BATCH_SIZE, modFiles.size()));
                var batch = new FingerprintBatch(files);
                files.forEach(file -> batches.put(file, batch));
            }
        }

        dependents = addons.stream().map(addon -> {
            @Nullable FingerprintBatch batch = addon instanceof LocalModFile ? batches.get(addon.getFile()) : null;
            var curseForge = checkUpdates(downloadProvider, gameVersion, addon, RemoteAddon.Source.CURSEFORGE, batch)
                    .setName(addon.getFileName()).setSignificance(Task.Significance.MAJOR);
            var modrinth = checkUpdates(downloadProvider, gameVersion, addon, RemoteAddon.Source.MODRINTH, null)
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

    /// Shares one fingerprint lookup among the CurseForge checks for a group of mod files.
    private static final class FingerprintBatch {
        /// Distinct paths assigned to this request.
        private final @UnmodifiableView List<Path> files;

        /// Selects the first checking worker to perform the request on its own I/O thread.
        private final AtomicBoolean started = new AtomicBoolean();

        /// The lookup outcome observed by every check in this batch.
        private final CompletableFuture<@Unmodifiable Map<Path, Optional<RemoteAddon.Version>>> result = new CompletableFuture<>();

        /// Creates a batch without reading any files.
        private FingerprintBatch(@UnmodifiableView List<Path> files) {
            this.files = files;
        }

        /// Runs the lookup once or waits for the worker already performing it.
        private @Unmodifiable Map<Path, Optional<RemoteAddon.Version>> lookup(BooleanSupplier cancelled)
                throws InterruptedException, ExecutionException {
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
            RemoteAddon.Source source, @Nullable FingerprintBatch batch) {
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
                try {
                    if (source == RemoteAddon.Source.CURSEFORGE) {
                        @Unmodifiable Map<Path, Optional<RemoteAddon.Version>> versions = batch == null
                                ? Map.of() : batch.lookup(context::isCancelled);
                        context.checkCancellation();
                        return addon.checkUpdates(downloadProvider, gameVersion, source, versions, AddonCheckUpdatesTask.this::getCurseForgeFileList);
                    }
                    return addon.checkUpdates(downloadProvider, gameVersion, source);
                } catch (IOException e) {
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
