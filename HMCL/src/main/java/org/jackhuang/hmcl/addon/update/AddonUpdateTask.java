// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.update;

import org.jackhuang.hmcl.addon.LocalAddonFile;
import org.jackhuang.hmcl.addon.LocalAddonManager;
import org.jackhuang.hmcl.addon.RemoteAddon;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.task.FetchTask;
import org.jackhuang.hmcl.task.FileDownloadTask;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.task.TaskSignificance;
import org.jackhuang.hmcl.task.TaskStage;
import org.jackhuang.hmcl.util.StringUtils;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

public class AddonUpdateTask extends Task<@Nullable Void> {
    private static final TaskStage STAGE = new TaskStage("addon.check_update.confirm");

    private final List<Task<?>> dependents = new ArrayList<>();
    private final List<LocalAddonFile<?>> failedAddons = new ArrayList<>();

    public AddonUpdateTask(DownloadProvider downloadProvider, Path addonDirectory, List<AddonUpdate> addons) {
        setSignificance(TaskSignificance.MODERATE);
        for (AddonUpdate addon : addons) {
            dependents.add(createUpdateTask(downloadProvider, addonDirectory, addon));
        }
    }

    /// Creates a task that downloads one addon update, swaps it in place, and rolls back only completed mutations on failure.
    private Task<@Nullable Void> createUpdateTask(
            DownloadProvider downloadProvider,
            Path addonDirectory,
            AddonUpdate addon) {
        LocalAddonFile<?> local = addon.localAddonFile();
        RemoteAddon.Version remote = addon.targetVersion();
        boolean isDisabled = local.isDisabled();
        String fileName = remote.file().filename();
        if (isDisabled)
            fileName = StringUtils.addSuffix(fileName, LocalAddonManager.DISABLED_EXTENSION);
        String newFileName = fileName;
        Path targetFile = addonDirectory.resolve(newFileName);

        return new Task<@Nullable Void>() {
            {
                setSignificance(TaskSignificance.MODERATE);
            }

            /// {@inheritDoc}
            @Override
            public @Nullable Void execute(TaskExecutionContext context) throws Exception {
                AtomicReference<@Nullable Path> tempFileRef = new AtomicReference<>();
                AtomicBoolean markedOld = new AtomicBoolean();
                AtomicBoolean moved = new AtomicBoolean();
                AtomicBoolean updated = new AtomicBoolean();
                try {
                    Path tempFile = context.call(Schedulers.io(), () -> {
                        Path created = Files.createTempFile("hmcl-addon-update-", ".tmp");
                        tempFileRef.set(created);
                        return created;
                    });
                    context.run(new FileDownloadTask(downloadProvider.getDownloadCandidates(remote.file().url()), tempFile)
                            .setName(remote.name()));
                    context.checkCancellation();
                    context.call(Schedulers.javafx(), () -> {
                        context.checkCancellation();
                        local.setOld(true);
                        markedOld.set(true);
                        return null;
                    });
                    context.call(Schedulers.io(), () -> {
                        context.checkCancellation();
                        Files.move(tempFile, targetFile);
                        moved.set(true);
                        return null;
                    });
                    // Complete UI state updates even if cancellation arrived after the file swap.
                    boolean interrupted = Thread.interrupted();
                    try {
                        finalizeUpdatedAddon(context, local, newFileName, updated);
                    } finally {
                        if (interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    return null;
                } catch (Throwable failure) {
                    boolean interrupted = Thread.interrupted();
                    try {
                        if (moved.get() && !updated.get()) {
                            try {
                                finalizeUpdatedAddon(context, local, newFileName, updated);
                            } catch (Throwable finalizeFailure) {
                                if (finalizeFailure != failure)
                                    failure.addSuppressed(finalizeFailure);
                            }
                        } else if (markedOld.get() && !moved.get()) {
                            try {
                                context.call(Schedulers.javafx(), () -> {
                                    local.setOld(false);
                                    if (isDisabled)
                                        local.markDisabled();
                                    return null;
                                });
                            } catch (Throwable restoreFailure) {
                                if (restoreFailure != failure)
                                    failure.addSuppressed(restoreFailure);
                            }
                        }
                        if (!(failure instanceof CancellationException) && !(failure instanceof InterruptedException)) {
                            LOG.warning("Failed to update addon", failure);
                            try {
                                context.call(Schedulers.javafx(), () -> {
                                    failedAddons.add(local);
                                    return null;
                                });
                            } catch (Throwable recordFailure) {
                                if (recordFailure != failure)
                                    failure.addSuppressed(recordFailure);
                            }
                        }
                    } finally {
                        if (interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    throw failure;
                } finally {
                    @Nullable Path toDelete = tempFileRef.get();
                    if (toDelete != null) {
                        boolean interrupted = Thread.interrupted();
                        try {
                            context.call(Schedulers.io(), () -> {
                                Files.deleteIfExists(toDelete);
                                return null;
                            });
                        } catch (Throwable e) {
                            LOG.warning("Failed to delete temp file " + toDelete, e);
                        } finally {
                            if (interrupted) {
                                Thread.currentThread().interrupt();
                            }
                        }
                    }
                }
            }
        }.withCounter();
    }

    /// Updates UI state and removes the superseded file once the new addon has moved into place.
    private static void finalizeUpdatedAddon(
            TaskExecutionContext context,
            LocalAddonFile<?> local,
            String newFileName,
            AtomicBoolean updated) throws Exception {
        context.call(Schedulers.javafx(), () -> {
            if (!updated.compareAndSet(false, true)) {
                return null;
            }
            local.onUpdated(newFileName);
            if (!local.keepOldFiles()) {
                try {
                    local.delete();
                } catch (IOException e) {
                    LOG.warning("Failed to delete outdated addon: " + local.getFile(), e);
                }
            }
            return null;
        });
    }

    public List<LocalAddonFile<?>> getFailedAddons() {
        return failedAddons;
    }

    @Override
    public TaskStage getStage() {
        return STAGE;
    }

    @Override
    public @Nullable Void execute(TaskExecutionContext context) throws Exception {
        context.addStageItems(dependents.size());
        context.runAll(dependents, FetchTask.getDownloadExecutorConcurrency());
        return null;
    }
}
