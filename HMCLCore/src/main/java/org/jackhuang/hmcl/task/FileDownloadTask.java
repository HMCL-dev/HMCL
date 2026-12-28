// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.glavo.url.WebURL;
import org.jackhuang.hmcl.download.DownloadCandidates;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.io.ChecksumMismatchException;
import org.jackhuang.hmcl.util.io.CompressingUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.UrlResponseInfo;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;

import static java.util.Objects.requireNonNull;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Downloads a file to the destination after applying the configured integrity checks.
/// Caches verified bytes before replacing the destination. Cache I/O failures
/// are logged and do not prevent installation. A cache entry may remain if
/// installation fails or the task is cancelled before the move.
///
/// @author huangyuhui
public class FileDownloadTask extends FetchTask<@Nullable Void> {

    public record IntegrityCheck(String algorithm, String checksum) {
        public IntegrityCheck(String algorithm, String checksum) {
            this.algorithm = requireNonNull(algorithm);
            this.checksum = requireNonNull(checksum);
        }

        public static IntegrityCheck of(String algorithm, String checksum) {
            if (checksum == null) return null;
            else return new IntegrityCheck(algorithm, checksum);
        }

        @Override
        public @NotNull String toString() {
            return String.format("IntegrityCheck[algorithm='%s', checksum='%s']", algorithm, checksum);
        }
    }

    private final Path file;
    /// Optional expected checksum for downloaded and cached content.
    private final @Nullable IntegrityCheck integrityCheck;
    private boolean caching;
    /// Optional local file to check when the cache lacks a matching entry.
    private @Nullable Path candidate;
    private final ArrayList<IntegrityCheckHandler> integrityCheckHandlers = new ArrayList<>();

    /// Creates a download task for an absolute URL string.
    ///
    /// @param url  the URL of remote file.
    /// @param path the location that download to.
    public FileDownloadTask(String url, Path path) {
        this(List.of(WebURL.parse(url)), path, null);
    }

    /// Creates a download task with an optional integrity check for an absolute URL string.
    ///
    /// @param url            the URL of remote file.
    /// @param path           the location that download to.
    /// @param integrityCheck the integrity check to perform, null if no integrity check is to be performed
    public FileDownloadTask(String url, Path path, @Nullable IntegrityCheck integrityCheck) {
        this(List.of(WebURL.parse(url)), path, integrityCheck);
    }

    /// Creates a download task with a snapshot of nonempty candidate URLs.
    ///
    /// @param urls candidate URLs of the remote file, attempted in order
    /// @param file the location that download to.
    public FileDownloadTask(List<WebURL> urls, Path file) {
        this(urls, file, null);
    }

    /// Creates a download task with a snapshot of nonempty candidates and an optional integrity check.
    ///
    /// @param urls           candidate URLs of the remote file, attempted in order
    /// @param path           the location that download to.
    /// @param integrityCheck the integrity check to perform, null if no integrity check is to be performed
    public FileDownloadTask(List<WebURL> urls, Path path, @Nullable IntegrityCheck integrityCheck) {
        super(DownloadCandidates.ofUrls(urls));
        this.file = path;
        this.integrityCheck = integrityCheck;

        setName(path.getFileName().toString());
    }

    public FileDownloadTask(DownloadCandidates candidates, Path file) {
        this(candidates, file, null);
    }

    public FileDownloadTask(DownloadCandidates candidates, Path path, @Nullable IntegrityCheck integrityCheck) {
        super(candidates);
        this.file = path;
        this.integrityCheck = integrityCheck;

        setName(path.getFileName().toString());
    }

    public Path getPath() {
        return file;
    }

    public void setCaching(boolean caching) {
        this.caching = caching;
    }

    public FileDownloadTask setCandidate(Path candidate) {
        this.candidate = candidate;
        return this;
    }

    public void addIntegrityCheckHandler(IntegrityCheckHandler handler) {
        integrityCheckHandlers.add(Objects.requireNonNull(handler));
    }

    /// Looks for a verified local copy when checksum-based caching is enabled.
    @Override
    protected @Nullable Path findCachedFile() {
        if (integrityCheck == null || !caching)
            return null;
        return repository.checkExistentFile(candidate, integrityCheck.algorithm(), integrityCheck.checksum(),
                this::checkCancellation).orElse(null);
    }

    /// {@inheritDoc}
    @Override
    protected boolean shouldCheckETag() {
        return integrityCheck == null || !caching;
    }

    @Override
    protected void beforeDownload(WebURL url) {
        LOG.trace("Downloading " + url + " to " + file);
    }

    /// {@inheritDoc}
    @Override
    protected void verifyRemoteCache(Path cachedFile) throws IOException {
        if (integrityCheck != null && !integrityCheck.checksum().isEmpty())
            ChecksumMismatchException.verifyChecksum(cachedFile, integrityCheck.algorithm(), integrityCheck.checksum(),
                    this::checkCancellation);
    }

    /// Copies a verified cache hit to a sibling temporary file before replacing
    /// the destination. Cancellation during the copy leaves the destination intact.
    @Override
    protected @Nullable Void useCachedResult(Path cache) throws IOException {
        checkIntegrity(cache);
        if (Files.exists(file) && Files.isSameFile(cache, file))
            return null;
        FileUtils.replaceFile(file, copy -> {
            FileUtils.copyFile(cache, copy);
            checkCancellation();
        });
        LOG.trace("Copied cached file " + cache + " to " + file);
        return null;
    }

    /// Runs the registered checks before the source file can replace the destination.
    private void checkIntegrity(Path source) throws IOException {
        for (IntegrityCheckHandler handler : integrityCheckHandlers) {
            checkCancellation();
            handler.checkIntegrity(source, file);
        }
        checkCancellation();
    }

    /// {@inheritDoc}
    @Override
    protected Context<@Nullable Void> getContext(@Nullable UrlResponseInfo response, boolean checkETag, @Nullable String bmclapiHash) throws IOException {
        @Nullable IntegrityCheck check;
        if (integrityCheck != null) {
            check = integrityCheck;
        } else if (bmclapiHash != null && DigestUtils.isSha1Digest(bmclapiHash)) {
            check = new IntegrityCheck("SHA-1", bmclapiHash);
        } else {
            check = null;
        }

        @Nullable MessageDigest digest = check == null ? null : DigestUtils.getDigest(check.algorithm());
        return new FileDownloadContext<>(file, integrityCheck != null && !integrityCheck.checksum().isEmpty()) {
            /// {@inheritDoc}
            @Override
            public void write(byte[] buffer, int offset, int len) throws IOException {
                if (digest != null)
                    digest.update(buffer, offset, len);
                super.write(buffer, offset, len);
            }

            /// Caches the checked staging file while it is still private to this
            /// transfer. Another task could replace the destination immediately after a move.
            @Override
            @Nullable Void publish(Runnable checkCancellation) throws IOException {
                checkIntegrity(temp);

                if (check != null && !check.checksum().isEmpty())
                    verifyChecksum(check.algorithm(), check.checksum(), digest, checkCancellation);

                checkCancellation.run();
                if (caching && check != null) {
                    try {
                        repository.cacheFile(temp, check.algorithm(), check.checksum());
                    } catch (IOException e) {
                        LOG.warning("Failed to cache file", e);
                    }
                }

                if (checkETag) {
                    try {
                        repository.cacheRemoteFile(requireNonNull(response), temp, checkCancellation);
                    } catch (IOException e) {
                        LOG.warning("Failed to cache remote file", e);
                    }
                }
                checkCancellation.run();
                try {
                    moveTo(file);
                } catch (IOException e) {
                    throw new IOException("Unable to move temp file from " + temp + " to " + file, e);
                }
                return null;
            }
        };
    }

    public interface IntegrityCheckHandler {
        /// Check whether the file is corrupted or not.
        ///
        /// @param filePath        the file locates in (maybe in temp directory)
        /// @param destinationPath for real file name
        /// @throws IOException if the file is corrupted
        void checkIntegrity(Path filePath, Path destinationPath) throws IOException;
    }

    public static final IntegrityCheckHandler ZIP_INTEGRITY_CHECK_HANDLER = (filePath, destinationPath) -> {
        String ext = FileUtils.getExtension(destinationPath).toLowerCase(Locale.ROOT);
        if (ext.equals("zip") || ext.equals("jar")) {
            try (FileSystem ignored = CompressingUtils.createReadOnlyZipFileSystem(filePath)) {
                // test for zip format
            }
        }
    };
}
