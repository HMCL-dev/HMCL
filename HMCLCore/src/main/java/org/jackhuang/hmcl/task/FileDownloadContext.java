// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.io.ChecksumMismatchException;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Stages a response in a temporary file. After an optional sequential prefix, the
/// downloader may call [#beginSplit()] and write disjoint ranges concurrently.
/// All writers must finish before the downloader calls [#finish(Runnable)] or [#close()].
///
/// @param <R> the result of publishing the completed file
@NotNullByDefault
abstract class FileDownloadContext<R extends @Nullable Object> extends FetchTask.Context<R> {
    /// Staging file owned by this context until moved or deleted.
    final Path temp;
    /// Channel shared by the range writers.
    private final FileChannel output;
    /// Whether publication requires a checksum supplied by the caller.
    private final boolean expectedChecksum;
    /// Whether the downloader has switched to positional writes.
    private boolean split;
    /// Whether the staging path was released by a successful move.
    private boolean moved;

    /// Creates an empty staging file and opens it for writing.
    ///
    /// @param destination path whose parent should contain the staging file, or
    ///        `null` to use the system temporary directory for a cache-only download
    /// @param expectedChecksum whether the subclass verifies a caller-supplied checksum
    /// @throws IOException if the temporary file cannot be created or opened
    FileDownloadContext(@Nullable Path destination, boolean expectedChecksum) throws IOException {
        this.expectedChecksum = expectedChecksum;
        temp = destination == null ? Files.createTempFile("hmcl-download-", null) : FileUtils.createTempSibling(destination);
        try {
            output = FileChannel.open(temp, StandardOpenOption.WRITE);
        } catch (Throwable failure) {
            deleteTempFile();
            throw failure;
        }
    }

    /// Returns whether publication requires a checksum independent of the HTTP response.
    final boolean hasExpectedChecksum() {
        return expectedChecksum;
    }

    /// Switches new writes to positional mode. A sequential prefix write already
    /// reserved by the downloader may still finish concurrently.
    final void beginSplit() {
        split = true;
    }

    /// Returns whether positional writes may have contributed to the staged file.
    final boolean isSplit() {
        return split;
    }

    /// Appends bytes reserved before [#beginSplit()]. The caller must serialize appends.
    @Override
    public void write(byte[] buffer, int offset, int len) throws IOException {
        ByteBuffer bytes = ByteBuffer.wrap(buffer, offset, len);
        while (bytes.hasRemaining()) {
            output.write(bytes);
        }
    }

    /// Writes `len` bytes from `buffer` starting at `offset` to the absolute byte
    /// position in the staging file, without changing the channel position.
    /// The caller may reuse the buffer on return.
    ///
    /// @throws IOException if a write fails, possibly after writing part of the range
    final void writeAt(long position, byte[] buffer, int offset, int len) throws IOException {
        ByteBuffer bytes = ByteBuffer.wrap(buffer, offset, len);
        while (bytes.hasRemaining()) {
            position += output.write(bytes, position);
        }
    }

    /// Closes the channel and publishes the response without checking for task cancellation.
    @Override
    public final R finish() throws IOException {
        return finish(() -> {});
    }

    /// Closes the channel before checking for cancellation and validating the staged file.
    @Override
    final R finish(Runnable checkCancellation) throws IOException {
        output.close();
        checkCancellation.run();
        return publish(checkCancellation);
    }

    /// Verifies the staged file using the digest of sequential writes, if available.
    /// After a split or in the absence of an incremental digest, reads the file in
    /// byte order and checks for cancellation between reads.
    ///
    /// @param algorithm digest algorithm used for both sequential and split downloads
    /// @param expected hexadecimal checksum, compared without regard to case
    /// @param sequentialDigest digest updated by sequential writes, or `null` to read
    ///        the file from disk. Finishing a sequential digest resets it.
    /// @param checkCancellation check that throws on cancellation
    /// @throws java.util.concurrent.CancellationException if cancellation is detected during verification
    /// @throws ChecksumMismatchException if the computed checksum differs from the expected one
    /// @throws IOException if the staged file cannot be read
    final void verifyChecksum(String algorithm, String expected, @Nullable MessageDigest sequentialDigest,
                              Runnable checkCancellation) throws IOException {
        String actual = split || sequentialDigest == null
                ? DigestUtils.digestToString(algorithm, temp, checkCancellation)
                : HexFormat.of().formatHex(sequentialDigest.digest());
        checkCancellation.run();
        if (!expected.equalsIgnoreCase(actual))
            throw new ChecksumMismatchException(algorithm, expected, actual);
    }

    /// Validates and publishes [#temp] after the channel has closed.
    ///
    /// @param checkCancellation check to run before committing the file
    /// @throws java.util.concurrent.CancellationException if cancellation is detected before publication
    /// @throws IOException if validation or publication fails
    abstract R publish(Runnable checkCancellation) throws IOException;

    /// Replaces the destination with the staging file and relinquishes its original path.
    ///
    /// @throws IOException if the move fails
    final void moveTo(Path destination) throws IOException {
        FileUtils.moveReplacing(temp, destination);
        moved = true;
    }

    /// Closes the channel and attempts to delete any remaining temporary file.
    @Override
    public final void close() throws IOException {
        try {
            output.close();
        } finally {
            if (!moved)
                deleteTempFile();
        }
    }

    /// Removes the temporary copy, logging any cleanup failure.
    private void deleteTempFile() {
        try {
            Files.deleteIfExists(temp);
        } catch (IOException e) {
            LOG.warning("Failed to delete file: " + temp, e);
        }
    }
}
