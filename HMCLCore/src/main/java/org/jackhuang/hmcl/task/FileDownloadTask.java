// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.glavo.url.WebURL;
import org.jackhuang.hmcl.download.CacheRepository;
import org.jackhuang.hmcl.download.DownloadCandidates;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.function.ExceptionalBiFunction;
import org.jackhuang.hmcl.util.io.ChecksumMismatchException;
import org.jackhuang.hmcl.util.io.CompressingUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.UrlResponseInfo;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

import static java.util.Objects.requireNonNull;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Downloads a file to the destination after applying the configured integrity checks.
/// Stages the download beside its destination before attempting optional cache writes.
/// Cache I/O failures are logged without retrying or failing the download.
///
/// @author huangyuhui
public class FileDownloadTask extends FetchTask<@Nullable Void> {

    /// Digest algorithm and expected checksum for a downloaded file.
    ///
    /// @param algorithm digest algorithm
    /// @param checksum expected hexadecimal digest, or an empty string to skip verification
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

    /// Destination replaced only after validation succeeds.
    private final Path file;
    /// Optional expected checksum for downloaded and cached content.
    private final @Nullable IntegrityCheck integrityCheck;
    /// Whether to look up and store content by the expected checksum.
    private boolean caching;
    /// Optional local file to check when the cache lacks a matching entry.
    private @Nullable Path candidate;
    /// Additional checks applied in registration order before installation.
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

    /// Creates a download task using the supplied candidate order and retry settings.
    public FileDownloadTask(DownloadCandidates candidates, Path file) {
        this(candidates, file, null);
    }

    /// Creates a download task with an optional checksum for the destination file.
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

    /// Enables or disables lookup and storage by checksum.
    public void setCaching(boolean caching) {
        this.caching = caching;
    }

    /// Sets a local file to try after a checksum cache miss and returns this task.
    public FileDownloadTask setCandidate(Path candidate) {
        this.candidate = candidate;
        return this;
    }

    /// Registers an additional check for both cached and downloaded files.
    public void addIntegrityCheckHandler(IntegrityCheckHandler handler) {
        integrityCheckHandlers.add(requireNonNull(handler));
    }

    /// Prefers a cache hit, then a local candidate to verify during installation.
    @Override
    protected @Nullable Path findCachedFile() {
        if (integrityCheck == null || !caching || integrityCheck.checksum().isEmpty())
            return null;
        @Nullable Path cached = repository.findCachedFile(integrityCheck.algorithm(), integrityCheck.checksum());
        if (cached != null)
            return cached;
        return candidate != null && Files.isRegularFile(candidate) ? candidate : null;
    }

    /// {@inheritDoc}
    @Override
    protected boolean shouldCheckETag() {
        return integrityCheck == null || !caching;
    }

    /// Logs the source URL and destination of the next attempt.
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
                ChecksumMismatchException.verifyChecksum(staged, integrityCheck.algorithm(), integrityCheck.checksum());
        });
        if (caching && integrityCheck != null && cache.equals(candidate))
            tryCache(() -> repository.cacheFile(file, integrityCheck.algorithm(), integrityCheck.checksum()));
        LOG.trace("Copied cached file " + cache + " to " + file);
        return null;
    }

    /// Runs the registered checks before the source file can replace the destination.
    private void checkIntegrity(Path source) throws IOException {
        for (IntegrityCheckHandler handler : integrityCheckHandlers) {
            handler.checkIntegrity(source, file);
        }
    }

    /// {@inheritDoc}
    @Override
    protected Context<@Nullable Void> getContext(@Nullable UrlResponseInfo response) throws IOException {
        @Nullable IntegrityCheck check = integrityCheck != null || response == null
                ? integrityCheck : IntegrityCheck.of(CacheRepository.SHA1, response.bmclapiHash());
        return fileContext(FileUtils.createTempSibling(file), check, (temp, completed) -> {
            checkIntegrity(temp);
            // Cache the verified bytes before another download can replace the destination.
            if (caching && check != null)
                tryCache(() -> repository.cacheFile(temp, check.algorithm(), check.checksum()));
            if (completed != null && completed.cacheSnapshot() != null)
                tryCache(() -> repository.cacheRemoteFile(completed, temp));
            FileUtils.moveReplacing(temp, file);
            return null;
        });
    }

    /// Owns the temporary file across range requests and publishes it only after checksum verification.
    static <T extends @Nullable Object> Context<T> fileContext(Path temp, @Nullable IntegrityCheck check,
                                                              ExceptionalBiFunction<Path, @Nullable UrlResponseInfo, T, IOException> publish) throws IOException {
        @Nullable MessageDigest digest;
        OutputStream output;
        try {
            digest = check != null && !check.checksum().isEmpty() ? DigestUtils.getDigest(check.algorithm()) : null;
            output = Files.newOutputStream(temp, StandardOpenOption.WRITE);
        } catch (IOException | RuntimeException e) {
            deleteTempFile(temp);
            throw e;
        }
        return new Context<>() {
            /// {@inheritDoc}
            @Override
            public void write(byte[] buffer, int offset, int len) throws IOException {
                output.write(buffer, offset, len);
                if (digest != null)
                    digest.update(buffer, offset, len);
            }

            /// {@inheritDoc}
            @Override
            public T finish(@Nullable UrlResponseInfo response) throws IOException {
                output.close();
                if (digest != null) {
                    String actual = HexFormat.of().formatHex(digest.digest());
                    if (!check.checksum().equalsIgnoreCase(actual))
                        throw new ChecksumMismatchException(check.algorithm(), check.checksum(), actual);
                }
                return publish.apply(temp, response);
            }

            /// {@inheritDoc}
            @Override
            public void close() throws IOException {
                try {
                    output.close();
                } finally {
                    deleteTempFile(temp);
                }
            }
        };
    }

    /// Removes an unpublished file, logging any cleanup failure.
    private static void deleteTempFile(Path temp) {
        try {
            Files.deleteIfExists(temp);
        } catch (IOException e) {
            LOG.warning("Failed to delete file: " + temp, e);
        }
    }

    /// Validates a staged file before it replaces the destination.
    public interface IntegrityCheckHandler {
        /// Check whether the file is corrupted or not.
        ///
        /// @param filePath        the file locates in (maybe in temp directory)
        /// @param destinationPath for real file name
        /// @throws IOException if the file is corrupted
        void checkIntegrity(Path filePath, Path destinationPath) throws IOException;
    }

    /// Checks that a destination named with a ZIP or JAR extension can be opened as a ZIP file system.
    public static final IntegrityCheckHandler ZIP_INTEGRITY_CHECK_HANDLER = (filePath, destinationPath) -> {
        String ext = FileUtils.getExtension(destinationPath).toLowerCase(Locale.ROOT);
        if (ext.equals("zip") || ext.equals("jar")) {
            try (FileSystem ignored = CompressingUtils.createReadOnlyZipFileSystem(filePath)) {
                // test for zip format
            }
        }
    };
}
