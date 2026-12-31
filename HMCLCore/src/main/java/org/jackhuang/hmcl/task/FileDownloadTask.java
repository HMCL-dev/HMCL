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
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.*;

import static java.util.Objects.requireNonNull;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Downloads a file to the destination after applying the configured integrity checks.
/// Stages the download beside its destination before attempting optional cache writes.
/// Cache I/O failures are logged without retrying or failing the download.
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
    protected Context<@Nullable Void> getContext(@Nullable UrlResponseInfo response, boolean checkETag, @Nullable String bmclapiHash) throws IOException {
        @Nullable String algorithm;
        @Nullable String checksum;
        if (integrityCheck != null) {
            algorithm = integrityCheck.algorithm();
            checksum = integrityCheck.checksum();
        } else if (bmclapiHash != null && DigestUtils.isSha1Digest(bmclapiHash)) {
            algorithm = "SHA-1";
            checksum = bmclapiHash;
        } else {
            algorithm = null;
            checksum = null;
        }

        @Nullable MessageDigest digest = algorithm != null ? DigestUtils.getDigest(algorithm) : null;

        @Nullable Path parent = file.toAbsolutePath().getParent();
        if (parent == null)
            throw new IOException("Missing parent directory for " + file);
        Path temp = Files.createTempFile(Files.createDirectories(parent), "hmcl-download-", ".tmp");
        FileChannel fileOutput;
        try {
            fileOutput = FileChannel.open(temp, StandardOpenOption.WRITE);
        } catch (Throwable failure) {
            deleteTempFile(temp);
            throw failure;
        }
        return new Context<>() {
            /// Whether the temporary file has been moved to the destination.
            private boolean moved;

            /// {@inheritDoc}
            @Override
            public void write(byte[] buffer, int offset, int len) throws IOException {
                if (digest != null) {
                    digest.update(buffer, offset, len);
                }

                ByteBuffer byteBuffer = ByteBuffer.wrap(buffer, offset, len);
                while (byteBuffer.hasRemaining()) {
                    //noinspection ResultOfMethodCallIgnored
                    fileOutput.write(byteBuffer);
                }
            }

            /// {@inheritDoc}
            @Override
            public @Nullable Void finish() throws IOException {
                fileOutput.close();

                checkIntegrity(temp);

                if (checksum != null && !checksum.isEmpty()) {
                    String actualChecksum = HexFormat.of().formatHex(digest.digest());
                    if (!checksum.equalsIgnoreCase(actualChecksum)) {
                        throw new ChecksumMismatchException(algorithm, checksum, actualChecksum);
                    }
                }

                // Cache the verified bytes before another download can replace the destination.
                if (caching && algorithm != null)
                    tryCache(() -> repository.cacheFile(temp, algorithm, checksum));
                if (checkETag)
                    tryCache(() -> repository.cacheRemoteFile(requireNonNull(response), temp));

                try {
                    Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException | FileAlreadyExistsException e) {
                    Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
                }
                moved = true;

                return null;
            }

            /// {@inheritDoc}
            @Override
            public void close() throws IOException {
                try {
                    fileOutput.close();
                } catch (IOException e) {
                    LOG.warning("Failed to close file: " + temp, e);
                    throw e;
                } finally {
                    if (!moved) {
                        deleteTempFile(temp);
                    }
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
