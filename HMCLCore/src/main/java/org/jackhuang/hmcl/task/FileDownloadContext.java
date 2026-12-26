// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Stages a response in a temporary file. After an optional sequential prefix, the
/// downloader may call [#beginSplit()] and write disjoint ranges concurrently.
/// All writers must finish before the downloader calls [#finish()] or [#close()].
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
    /// @param expectedChecksum whether the subclass verifies a caller-supplied checksum
    /// @throws IOException if the temporary file cannot be created or opened
    FileDownloadContext(boolean expectedChecksum) throws IOException {
        this.expectedChecksum = expectedChecksum;
        temp = Files.createTempFile("hmcl-download-", null);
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

    /// Closes the channel before validating and publishing the complete response.
    @Override
    public final R finish() throws IOException {
        output.close();
        return publish();
    }

    /// Validates and publishes [#temp] after the channel has closed.
    ///
    /// @throws IOException if validation or publication fails
    abstract R publish() throws IOException;

    /// Replaces the destination with the staging file and relinquishes its original path.
    ///
    /// @throws IOException if the move fails
    final void moveTo(Path destination) throws IOException {
        Files.move(temp, destination, StandardCopyOption.REPLACE_EXISTING);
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
