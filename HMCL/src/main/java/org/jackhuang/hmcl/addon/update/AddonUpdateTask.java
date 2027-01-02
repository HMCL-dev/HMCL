// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.update;

import org.jackhuang.hmcl.addon.LocalAddonFile;
import org.jackhuang.hmcl.addon.LocalAddonManager;
import org.jackhuang.hmcl.addon.RemoteAddon;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.task.FileDownloadTask;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.task.TaskStage;
import org.jackhuang.hmcl.util.StringUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Downloads selected addon updates and records failures for each addon.
@NotNullByDefault
public class AddonUpdateTask extends Task<@Nullable Void> {
    /// Installing selected addon updates.
    private static final TaskStage STAGE = new TaskStage.Simple("addon.check_update.confirm");

    /// Counted update tasks, one per selected addon.
    private final Collection<Task<?>> dependents = new ArrayList<>();
    /// Local addons whose update tasks reported a failure.
    private final List<LocalAddonFile<?>> failedAddons = new ArrayList<>();

    /// Prepares updates in the target directory, preserving each addon's disabled state.
    public AddonUpdateTask(DownloadProvider downloadProvider, Path addonDirectory, List<AddonUpdate> addons) {
        setSignificance(Task.Significance.MODERATE);

        for (AddonUpdate addon : addons) {
            LocalAddonFile<?> local = addon.localAddonFile();
            RemoteAddon.Version remote = addon.targetVersion();
            boolean isDisabled = local.isDisabled();
            String fileName = remote.file().filename();
            if (isDisabled)
                fileName = StringUtils.addSuffix(fileName, LocalAddonManager.DISABLED_EXTENSION);
            String newFileName = fileName;
            Path targetFile = addonDirectory.resolve(newFileName);

            dependents.add(Task
                    .supplyAsync(Schedulers.io(), () -> Files.createTempFile("hmcl-addon-update-", ".tmp"))
                    .thenComposeAsync(tempFile ->
                            new FileDownloadTask(downloadProvider.getDownloadCandidates(remote.file().url()),
                                    tempFile, remote.file().getIntegrityCheck())
                                    .setName(remote.name())
                                    .thenRunAsync(Schedulers.javafx(), () -> local.setOld(true))
                                    .thenRunAsync(Schedulers.io(), () -> Files.move(tempFile, targetFile))
                                    .whenCompleteAsync(Schedulers.javafx(), (ignored, exception) -> {
                                        try {
                                            Files.deleteIfExists(tempFile);
                                        } catch (Exception e) {
                                            LOG.warning("Failed to delete temp file " + tempFile, e);
                                        }
                                        if (exception != null) {
                                            // restore state if failed
                                            local.setOld(false);
                                            if (isDisabled)
                                                local.markDisabled();
                                        } else {
                                            local.onUpdated(newFileName);
                                            if (!local.keepOldFiles()) {
                                                try {
                                                    local.delete();
                                                } catch (IOException e) {
                                                    LOG.warning("Failed to delete outdated addon: " + local.getFile(), e);
                                                }
                                            }
                                        }
                                    })
                    ).whenCompleteAsync(Schedulers.javafx(), (ignored, exception) -> {
                        if (exception != null) {
                            LOG.warning("Failed to update addon", exception);
                            failedAddons.add(local);
                        }
                    }).withCounter());
        }
    }

    /// Returns the stage shared by this task and its counted items.
    @Override
    public TaskStage getStage() {
        return STAGE;
    }

    /// Returns the live, mutable list of local addons whose updates failed.
    public List<LocalAddonFile<?>> getFailedAddons() {
        return failedAddons;
    }

    /// Runs the updates as a batch and returns `null` on success.
    @Override
    public @Nullable Void execute(TaskExecutionContext context) throws Exception {
        context.addStageItems(dependents.size());
        context.runAll(dependents);
        return null;
    }
}
