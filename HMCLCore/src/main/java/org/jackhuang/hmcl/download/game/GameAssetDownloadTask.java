// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download.game;

import com.google.gson.JsonParseException;
import org.jackhuang.hmcl.download.AbstractDependencyManager;
import org.jackhuang.hmcl.download.CacheRepository;
import org.jackhuang.hmcl.download.DownloadCandidates;
import org.jackhuang.hmcl.download.InstallStage;
import org.jackhuang.hmcl.game.*;
import org.jackhuang.hmcl.task.FetchTask;
import org.jackhuang.hmcl.task.FileDownloadTask;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.task.TaskProgress;
import org.jackhuang.hmcl.task.TaskStage;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Obtains the asset index and the asset files it references.
///
/// @author huangyuhui
@NotNullByDefault
public final class GameAssetDownloadTask extends Task<@Nullable Void> {

    /// Provides the repository layout, download candidates, and cache.
    private final AbstractDependencyManager dependencyManager;
    /// Resolved manifest identifying the asset index.
    private final GameInstanceManifest manifest;
    /// Index metadata used to locate the local index file.
    private final AssetIndexInfo assetIndexInfo;
    /// Local index file read before scheduling asset downloads.
    private final Path assetIndexFile;
    /// Whether to fetch the index even when the local copy passes validation.
    private final boolean forceDownloadingIndex;
    /// Whether to check the hashes of existing asset files.
    private final boolean integrityCheck;

    /// Creates an asset download task for the resolved manifest.
    ///
    /// @param forceDownloadingIndex whether to fetch the index even if a valid local copy exists
    /// @param integrityCheck whether to verify existing assets against the index
    public GameAssetDownloadTask(AbstractDependencyManager dependencyManager, GameInstanceManifest manifest, boolean forceDownloadingIndex, boolean integrityCheck) {
        this.dependencyManager = dependencyManager;
        this.manifest = manifest;
        this.assetIndexInfo = this.manifest.getAssetIndex();
        GameRepository gameRepository = dependencyManager.getGameRepository();
        String assetId = assetIndexInfo.getId();
        this.assetIndexFile = gameRepository.getLayout().getAssetIndexFile(assetId);
        this.forceDownloadingIndex = forceDownloadingIndex;
        this.integrityCheck = integrityCheck;
    }

    /// Returns the stage shared by this task and its counted items.
    @Override
    public TaskStage getStage() {
        return InstallStage.ASSETS;
    }

    /// Obtains the asset index, verifies existing assets and downloads the missing or invalid files in parallel.
    @Override
    public @Nullable Void execute(TaskExecutionContext context) throws Exception {
        context.run(new GameAssetIndexDownloadTask(dependencyManager, this.manifest, forceDownloadingIndex));
        List<Task<?>> dependencies = new ArrayList<>();
        AssetIndex index;
        try {
            index = JsonUtils.fromNonNullJson(Files.readString(assetIndexFile), AssetIndex.class);
        } catch (IOException | JsonParseException e) {
            throw new GameAssetIndexDownloadTask.GameAssetIndexMalformedException();
        }

        CacheRepository cache = dependencyManager.getCacheRepository();
        TaskProgress progress = context.progress();
        int completed = 0;
        for (AssetObject assetObject : index.getObjects().values()) {
            if (context.isCancelled())
                throw new InterruptedException();

            GameRepository gameRepository = dependencyManager.getGameRepository();
            Path file = gameRepository.getLayout().getAssetObject(assetObject);
            boolean download = !Files.isRegularFile(file);
            try {
                if (!download && integrityCheck && !assetObject.validateChecksum(file, true))
                    download = true;
            } catch (IOException e) {
                LOG.warning("Unable to calc hash value of file " + file, e);
            }
            if (download) {
                DownloadCandidates candidates = dependencyManager.getDownloadProvider().getAssetObjectCandidates(assetObject);
                var task = new FileDownloadTask(candidates, file, new FileDownloadTask.IntegrityCheck("SHA-1", assetObject.hash()));
                task.setName(assetObject.hash());
                @Nullable Path commonDirectory = cache.getCommonDirectory();
                if (commonDirectory != null)
                    task.setCandidate(commonDirectory.resolve("assets").resolve("objects").resolve(assetObject.getLocation()));
                task.setCacheRepository(cache);
                task.setCaching(true);
                dependencies.add(task.withCounter());
            } else if (cache.getCacheDirectory() != null) {
                try {
                    cache.tryCacheFile(file, CacheRepository.SHA1, assetObject.hash());
                } catch (IOException e) {
                    LOG.warning("Unable to cache asset " + file, e);
                }
            }

            progress.update(++completed, index.getObjects().size());
        }

        context.addStageItems(dependencies.size());
        context.runAll(dependencies, FetchTask.getDownloadExecutorConcurrency());
        return null;
    }

    /// Requests a fresh index even if a valid local copy exists.
    public static final boolean DOWNLOAD_INDEX_FORCIBLY = true;
    /// Allows reuse of a valid local index.
    public static final boolean DOWNLOAD_INDEX_IF_NECESSARY = false;
}
