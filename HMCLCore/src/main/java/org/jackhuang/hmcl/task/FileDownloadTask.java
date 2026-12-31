// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.glavo.url.WebURL;
import org.jackhuang.hmcl.download.CacheRepository;
import org.jackhuang.hmcl.download.DownloadCandidates;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.io.ChecksumMismatchException;
import org.jackhuang.hmcl.util.io.CompressingUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.UrlResponseInfo;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static java.util.Objects.requireNonNull;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Downloads a file to the destination after applying the configured integrity checks.
/// Caches verified bytes before replacing the destination. Cache I/O failures
/// are logged and do not prevent installation. A cache entry may remain if
/// installation fails or the task is cancelled before the move.
///
/// @author huangyuhui
public class FileDownloadTask extends FetchTask<@Nullable Void> {

    /// Digest algorithm and expected checksum for a downloaded file.
    ///
    /// @param algorithm digest algorithm name
    /// @param checksum hexadecimal digest, or an empty string to skip the checksum comparison
    public record IntegrityCheck(String algorithm, String checksum) {
        /// Requires both parts of a checksum.
        public IntegrityCheck {
            requireNonNull(algorithm);
            requireNonNull(checksum);
        }

        /// Creates a check when the remote metadata supplies a checksum.
        public static @Nullable IntegrityCheck of(String algorithm, @Nullable String checksum) {
            return checksum == null ? null : new IntegrityCheck(algorithm, checksum);
        }
    }

    /// Destination of the completed download.
    private final Path file;
    /// Optional expected checksum for downloaded and cached content.
    private final @Nullable IntegrityCheck integrityCheck;
    /// Whether to look up and store files by checksum.
    private boolean caching;
    /// Optional local file to check when the cache lacks a matching entry.
    private @Nullable Path candidate;
    /// Additional checks run in registration order before installation.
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

    /// Downloads from the supplied candidates without a caller-supplied checksum.
    public FileDownloadTask(DownloadCandidates candidates, Path file) {
        this(candidates, file, null);
    }

    /// Downloads from the supplied candidates with an optional checksum requirement.
    public FileDownloadTask(DownloadCandidates candidates, Path path, @Nullable IntegrityCheck integrityCheck) {
        super(candidates);
        this.file = path;
        this.integrityCheck = integrityCheck;

        setName(path.getFileName().toString());
    }

    /// Returns the destination path.
    public Path getPath() {
        return file;
    }

    /// Enables or disables checksum-based caching.
    public void setCaching(boolean caching) {
        this.caching = caching;
    }

    /// Sets a local file to try on a checksum cache miss, or `null` to clear it.
    ///
    /// @return this task
    public FileDownloadTask setCandidate(@Nullable Path candidate) {
        this.candidate = candidate;
        return this;
    }

    /// Registers an additional check for cached and downloaded files.
    public void addIntegrityCheckHandler(IntegrityCheckHandler handler) {
        integrityCheckHandlers.add(requireNonNull(handler));
    }

    /// Prefers a cache hit, then a local candidate to verify during installation.
    @Override
    protected @Nullable Path findCachedFile() {
        if (integrityCheck == null || !caching || integrityCheck.checksum().isEmpty())
            return null;
        @Nullable Path cached = repository.findCachedFile(integrityCheck.algorithm(), integrityCheck.checksum(),
                this::checkCancellation);
        if (cached != null)
            return cached;
        return candidate != null && Files.isRegularFile(candidate) ? candidate : null;
    }

    /// {@inheritDoc}
    @Override
    protected boolean shouldCheckETag() {
        return integrityCheck == null || !caching;
    }

    /// {@inheritDoc}
    @Override
    protected void beforeDownload(WebURL url) {
        LOG.trace("Downloading " + url + " to " + file);
    }

    /// Verifies the staged copy and installs it before attempting to cache a local candidate.
    @Override
    protected @Nullable Void useCachedResult(Path cache, String contentType) throws IOException {
        FileUtils.copyVerifiedFile(cache, file, staged -> {
            checkIntegrity(staged);
            if (integrityCheck != null && !integrityCheck.checksum().isEmpty())
                ChecksumMismatchException.verifyChecksum(staged, integrityCheck.algorithm(), integrityCheck.checksum(),
                        this::checkCancellation);
            checkCancellation();
        });
        if (caching && integrityCheck != null && cache.equals(candidate))
            tryCache(() -> repository.cacheFile(file, integrityCheck.algorithm(), integrityCheck.checksum()));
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
    protected Context<@Nullable Void> getContext(@Nullable UrlResponseInfo response) throws IOException {
        @Nullable IntegrityCheck check = integrityCheck != null || response == null
                ? integrityCheck : IntegrityCheck.of(CacheRepository.SHA1, bmclapiHash(response));
        @Nullable MessageDigest digest = check != null && !check.checksum().isEmpty()
                ? DigestUtils.getDigest(check.algorithm()) : null;
        return new FileDownloadContext<>(file, integrityCheck != null && !integrityCheck.checksum().isEmpty()) {
            /// Tracks the checksum of sequential writes until a split requires reading the assembled file.
            @Override
            public void write(byte[] buffer, int offset, int len) throws IOException {
                super.write(buffer, offset, len);
                if (digest != null)
                    digest.update(buffer, offset, len);
            }

            /// Caches the checked staging file while it is still private to this transfer.
            @Override
            @Nullable Void publish(Runnable checkCancellation) throws IOException {
                if (check != null && !check.checksum().isEmpty())
                    verifyChecksum(check.algorithm(), check.checksum(), digest, checkCancellation);
                checkIntegrity(temp);
                checkCancellation.run();
                if (caching && check != null && !check.checksum().isEmpty())
                    tryCache(() -> repository.cacheFile(temp, check.algorithm(), check.checksum()));
                if (response != null && response.cacheSnapshot() != null)
                    tryCache(() -> repository.cacheRemoteFile(response, temp, checkCancellation));
                checkCancellation.run();
                moveTo(file);
                return null;
            }
        };
    }

    /// Verifies a local file before it is installed.
    public interface IntegrityCheckHandler {
        /// Check whether the file is corrupted or not.
        ///
        /// @param filePath        the file locates in (maybe in temp directory)
        /// @param destinationPath for real file name
        /// @throws IOException if the file is corrupted
        void checkIntegrity(Path filePath, Path destinationPath) throws IOException;
    }

    /// Checks that files with a ZIP or JAR destination can be opened as ZIP archives.
    public static final IntegrityCheckHandler ZIP_INTEGRITY_CHECK_HANDLER = (filePath, destinationPath) -> {
        String ext = FileUtils.getExtension(destinationPath).toLowerCase(Locale.ROOT);
        if (ext.equals("zip") || ext.equals("jar")) {
            try (FileSystem ignored = CompressingUtils.createReadOnlyZipFileSystem(filePath)) {
                // test for zip format
            }
        }
    };
}
