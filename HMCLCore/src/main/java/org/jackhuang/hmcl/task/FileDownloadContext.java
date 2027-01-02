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
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.CancellationException;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Stages a response in a temporary file. After an optional sequential prefix,
/// the downloader may write disjoint ranges concurrently using [#writeAt].
/// It must supply all file bytes and wait for all writers before calling
/// [#finish(Runnable)]. On failure it must stop the writers and close the context.
/// If an interrupt closes the shared channel, the interrupted writer receives
/// a [CancellationException] caused by [ClosedByInterruptException]. Other
/// writers may then fail with an [IOException].
///
/// @param <R> the result of publishing the completed file
@NotNullByDefault
final class FileDownloadContext<R extends @Nullable Object> extends FetchTask.Context<R> {
    /// Validates and publishes the completed staging file before any final move.
    ///
    /// @param <R> the result returned by publication
    @NotNullByDefault
    @FunctionalInterface
    interface Publisher<R extends @Nullable Object> {
        /// Runs post-checksum validation and optional cache writes against `temp`.
        ///
        /// @throws CancellationException if cancellation is detected
        /// @throws IOException if validation or publication fails
        R publish(Path temp, Runnable checkCancellation) throws IOException;
    }

    /// Staging file owned by this context until moved or deleted.
    final Path temp;
    /// Final destination to replace after publication, or `null` for cache-only downloads.
    private final @Nullable Path destination;
    /// Channel shared by the range writers.
    private final FileChannel output;
    /// Optional checksum verified after the staging channel closes.
    private final FileDownloadTask.@Nullable IntegrityCheck check;
    /// Incremental digest updated by sequential writes, or `null` when no checksum is configured.
    private final @Nullable MessageDigest digest;
    /// Whether publication requires a checksum supplied by the caller.
    private final boolean expectedChecksum;
    /// Callback that validates and publishes the verified staging file.
    private final Publisher<R> publisher;
    /// Whether the downloader has switched to positional writes.
    private volatile boolean split;
    /// Whether the staging path was released by a successful move.
    private boolean moved;

    /// Creates an empty staging file and opens it for writing.
    ///
    /// @param destination path whose parent should contain the staging file and which
    ///        is replaced on success, or `null` for a cache-only download in the system temp directory
    /// @param check optional checksum to verify before calling `publisher`
    /// @param expectedChecksum whether the caller supplied an independent checksum
    /// @param publisher callback run after closing the channel and verifying `check`
    /// @throws IllegalArgumentException if a nonempty checksum requires an unavailable algorithm
    /// @throws IOException if the temporary file cannot be created or opened
    FileDownloadContext(@Nullable Path destination, FileDownloadTask.@Nullable IntegrityCheck check,
                        boolean expectedChecksum, Publisher<R> publisher) throws IOException {
        this.destination = destination;
        this.check = check;
        this.expectedChecksum = expectedChecksum;
        this.publisher = publisher;
        this.digest = check != null && !check.checksum().isEmpty()
                ? DigestUtils.getDigest(check.algorithm()) : null;
        temp = destination == null ? Files.createTempFile("hmcl-download-", null) : FileUtils.createTempSibling(destination);
        try {
            output = FileChannel.open(temp, StandardOpenOption.WRITE);
        } catch (Throwable failure) {
            deleteTempFile();
            throw failure;
        }
    }

    /// Returns whether publication requires a checksum independent of the HTTP response.
    boolean hasExpectedChecksum() {
        return expectedChecksum;
    }

    /// Switches to positional mode, requiring any checksum to be computed from the
    /// complete file. A previously reserved sequential write may still finish concurrently.
    void beginSplit() {
        split = true;
    }

    /// Returns whether positional writes may have contributed to the staged file.
    boolean isSplit() {
        return split;
    }

    /// Appends bytes reserved before switching to positional mode. The caller must serialize appends.
    ///
    /// @throws CancellationException if interruption of this write closes the channel
    @Override
    public void write(byte[] buffer, int offset, int len) throws IOException {
        ByteBuffer bytes = ByteBuffer.wrap(buffer, offset, len);
        try {
            while (bytes.hasRemaining()) {
                output.write(bytes);
            }
        } catch (ClosedByInterruptException e) {
            throw interruptedWrite(e);
        }
        if (digest != null && !split)
            digest.update(buffer, offset, len);
    }

    /// Switches to positional mode if necessary and writes `len` bytes from `buffer`
    /// starting at `offset` to the absolute byte position in the staging file.
    /// The channel position is unchanged. The caller may reuse the buffer on return.
    ///
    /// @throws IllegalArgumentException if `position` is negative and `len` is positive
    /// @throws IndexOutOfBoundsException if the source range is outside the buffer
    /// @throws CancellationException if interruption of this write closes the channel
    /// @throws IOException if a write fails, possibly after writing part of the range
    void writeAt(long position, byte[] buffer, int offset, int len) throws IOException {
        ByteBuffer bytes = ByteBuffer.wrap(buffer, offset, len);
        if (!isSplit())
            beginSplit();
        try {
            while (bytes.hasRemaining()) {
                position += output.write(bytes, position);
            }
        } catch (ClosedByInterruptException e) {
            throw interruptedWrite(e);
        }
    }

    /// Reports an interrupted channel write as cancellation so the download is not retried.
    private static CancellationException interruptedWrite(ClosedByInterruptException cause) {
        var cancelled = new CancellationException("Interrupted while writing download");
        cancelled.initCause(cause);
        return cancelled;
    }

    /// Finishes the response as in [#finish(Runnable)] with a no-op cancellation check.
    @Override
    public R finish() throws IOException {
        return finish(() -> {});
    }

    /// Closes the channel, verifies any configured checksum, publishes [#temp],
    /// and replaces the destination when one was supplied. Cancellation detected
    /// after publication but before the move can leave a cache entry behind.
    ///
    /// @throws ChecksumMismatchException if the staged bytes fail verification
    @Override
    R finish(Runnable checkCancellation) throws IOException {
        output.close();
        checkCancellation.run();
        if (check != null && !check.checksum().isEmpty()) {
            String actual = split || digest == null
                    ? DigestUtils.digestToString(check.algorithm(), temp, checkCancellation)
                    : HexFormat.of().formatHex(digest.digest());
            checkCancellation.run();
            if (!check.checksum().equalsIgnoreCase(actual))
                throw new ChecksumMismatchException(check.algorithm(), check.checksum(), actual);
        }
        R result = publisher.publish(temp, checkCancellation);
        if (destination != null) {
            checkCancellation.run();
            FileUtils.moveReplacing(temp, destination);
            moved = true;
        }
        return result;
    }

    /// Closes the channel and attempts to delete any remaining temporary file.
    @Override
    public void close() throws IOException {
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
