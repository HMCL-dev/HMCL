// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download.game;

import org.jackhuang.hmcl.download.AbstractDependencyManager;
import org.jackhuang.hmcl.download.CacheRepository;
import org.jackhuang.hmcl.download.DownloadCandidates;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.game.Library;
import org.jackhuang.hmcl.task.DownloadException;
import org.jackhuang.hmcl.task.FileDownloadTask.IntegrityCheck;
import org.jackhuang.hmcl.task.FileDownloadTask;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.util.io.ChecksumMismatchException;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CancellationException;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Downloads a library or restores it from the cache, then publishes successful downloads to the cache.
@NotNullByDefault
public class LibraryDownloadTask extends Task<@Nullable Void> {
    /// Destination for the cached or downloaded file.
    protected final Path jar;
    /// Cache used for lookup and storage.
    protected final CacheRepository cacheRepository;
    /// Supplies the cache and download provider.
    protected final AbstractDependencyManager dependencyManager;
    /// Artifact to download, with the universal classifier applied for Forge.
    protected final Library library;
    /// Source URL used to obtain download candidates.
    protected final String url;
    /// Library supplied by the caller, used for cache lookup.
    private final Library originalLibrary;

    /// Creates a task that restores or downloads the library to the supplied file.
    public LibraryDownloadTask(AbstractDependencyManager dependencyManager, Path file, Library library) {
        this.dependencyManager = dependencyManager;
        this.originalLibrary = library;

        setSignificance(Task.Significance.MODERATE);

        if (library.is("net.minecraftforge", "forge"))
            library = library.setClassifier("universal");

        this.library = library;
        this.cacheRepository = dependencyManager.getCacheRepository();

        url = library.getDownload().getUrl();
        jar = file;
    }

    /// Restores the library from the cache or downloads it and attempts to cache the verified file.
    ///
    /// @throws LibraryDownloadException if downloading the library fails
    @Override
    public @Nullable Void execute(TaskExecutionContext context) throws Exception {
        Optional<Path> libPath = cacheRepository.getLibrary(originalLibrary);
        if (libPath.isPresent()) {
            Path source = libPath.get();
            try {
                FileUtils.copyVerifiedFile(source, jar, staged -> {
                    @Nullable String hash = originalLibrary.getDownload().getSha1();
                    if (hash != null)
                        ChecksumMismatchException.verifyChecksum(staged, CacheRepository.SHA1, hash);
                    verifyLibrary(staged, jar);
                });
                cacheRepository.tryCacheLibrary(originalLibrary, jar, source);
                return null;
            } catch (IOException e) {
                LOG.warning("Failed to copy file from cache", e);
                // We cannot copy cached file to current location
                // so we try to download a new one.
            }
        }

        DownloadProvider downloadProvider = dependencyManager.getDownloadProvider();
        DownloadCandidates urls = downloadProvider.getDownloadCandidates(url);
        var task = new FileDownloadTask(urls, jar,
                library.getDownload().getSha1() != null ? new IntegrityCheck("SHA-1", library.getDownload().getSha1()) : null);
        task.setCacheRepository(cacheRepository);
        task.setCaching(true);
        task.addIntegrityCheckHandler(this::verifyLibrary);

        try {
            context.run(task);
        } catch (DownloadException e) {
            throw new LibraryDownloadException(library, e.getCause());
        } catch (CancellationException | InterruptedException e) {
            throw e;
        } catch (Exception e) {
            throw new LibraryDownloadException(library, e);
        }

        try {
            boolean legacy = originalLibrary.getDownload().getSha1() == null
                    && originalLibrary.checksums() != null && !originalLibrary.checksums().isEmpty();
            cacheRepository.cacheLibrary(originalLibrary, jar, legacy);
        } catch (IOException e) {
            LOG.warning("Failed to cache downloaded library " + library, e);
        }
        return null;
    }

    /// Applies the same archive and legacy checksum checks to local and downloaded copies.
    private void verifyLibrary(Path file, Path destination) throws IOException {
        FileDownloadTask.ZIP_INTEGRITY_CHECK_HANDLER.checkIntegrity(file, destination);
        if (!originalLibrary.validateChecksums(file))
            throw new IOException("Invalid library checksum for " + originalLibrary);
    }
}
