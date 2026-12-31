// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.glavo.url.WebURL;
import org.jackhuang.hmcl.util.io.IOUtils;
import org.jackhuang.hmcl.util.io.NetworkUtils;
import org.jackhuang.hmcl.util.io.UrlResponseInfo;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

/// Opens GET requests for one download target. Each request uses its own
/// [HttpURLConnection]. The caller handles redirects, retries and decoding.
@NotNullByDefault
final class SplitHttpClient {
    /// Target of the initial request and all its ranges.
    private final WebURL url;
    /// Connection timeout in milliseconds, or zero for no timeout.
    private final int connectTimeout;
    /// Socket read timeout in milliseconds, or zero for no timeout.
    private final int readTimeout;
    /// Source of cancellation for the download.
    private final TaskExecutionContext execution;
    /// Set when a failed range invalidates its siblings.
    private volatile boolean aborted;

    /// Binds requests to the same target, timeouts and cancellation source.
    SplitHttpClient(WebURL url, Duration connectTimeout, Duration readTimeout, TaskExecutionContext execution) {
        this.url = url;
        this.connectTimeout = Math.toIntExact(connectTimeout.toMillis());
        this.readTimeout = Math.toIntExact(readTimeout.toMillis());
        this.execution = execution;
    }

    /// Stops pending requests on the next cancellation check.
    void abort() {
        aborted = true;
    }

    /// A response whose body owns the connection until closed.
    ///
    /// @param info response status, target and headers
    /// @param body undecoded stream, which must be closed even when rejecting the response
    @NotNullByDefault
    record Response(UrlResponseInfo info, InputStream body) {
    }

    /// Sends a GET request and waits for its headers. The caller must close the
    /// returned body. The supplier may be polled until the headers arrive.
    ///
    /// @param snapshot cache entry observed before the request, or `null` for requests without a cache lookup
    /// @throws IOException if the request fails or is abandoned
    Response get(Map<String, String> headers, @Nullable UrlResponseInfo.CacheSnapshot snapshot,
                 BooleanSupplier obsolete) throws IOException {
        checkRequest(obsolete);
        HttpURLConnection connection = NetworkUtils.createHttpConnection(url);
        connection.setConnectTimeout(connectTimeout);
        connection.setReadTimeout(readTimeout);
        headers.forEach(connection::setRequestProperty);
        var request = Schedulers.io().submit(() -> {
            // A platform thread can complete a SOCKS handshake after cancellation.
            // Check again before the URL handler sends the GET.
            connection.connect();
            if (Thread.currentThread().isInterrupted()) {
                connection.disconnect();
                throw new CancellationException("HTTP request cancelled while connecting");
            }
            return UrlResponseInfo.of(connection, snapshot);
        });
        try {
            var info = await(request, obsolete);
            @Nullable InputStream input = info.responseCode() >= 400
                    ? connection.getErrorStream() : connection.getInputStream();
            return new Response(info, new Body(input == null ? InputStream.nullInputStream() : input));
        } catch (Throwable failure) {
            // A disconnect during TLS negotiation can itself block.
            request.cancel(true);
            Schedulers.io().execute(connection::disconnect);
            throw failure;
        }
    }

    /// Rejects cancelled downloads, failed siblings and overtaken proposals.
    private void checkRequest(BooleanSupplier obsolete) throws IOException {
        execution.checkCancellation();
        if (aborted || obsolete.getAsBoolean())
            throw new IOException("HTTP request no longer needed");
    }

    /// Waits for network I/O without imposing a deadline on a progressing
    /// response. The URL handler enforces the configured socket timeouts.
    private <T> T await(Future<T> operation, BooleanSupplier obsolete) throws IOException {
        try {
            while (true) {
                try {
                    return operation.get(100, TimeUnit.MILLISECONDS);
                } catch (TimeoutException pending) {
                    checkRequest(obsolete);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CancellationException("Interrupted during HTTP request");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException io)
                throw io;
            if (e.getCause() instanceof RuntimeException runtime)
                throw runtime;
            if (e.getCause() instanceof Error error)
                throw error;
            throw new IOException(e.getCause());
        }
    }

    /// Owns a blocking read until it returns. A platform thread may remain in
    /// the socket read until data arrives or the configured timeout expires.
    @NotNullByDefault
    private static final class PendingRead extends FutureTask<Integer> {
        /// Stream to release if cancellation transfers ownership to this worker.
        private final InputStream input;

        /// Reads into storage reserved for this response.
        PendingRead(InputStream input, byte[] buffer, int length) {
            super(() -> input.read(buffer, 0, Math.min(buffer.length, length)));
            this.input = input;
        }

        /// Closes the stream after a cancelled read, including cancellation before startup.
        @Override
        public void run() {
            try {
                super.run();
            } finally {
                if (isCancelled())
                    IOUtils.closeQuietly(input);
            }
        }
    }

    /// Reads available bytes directly. A potentially blocking read runs on an
    /// I/O worker with a private buffer, so cancellation can release the caller
    /// even when the URL handler cannot interrupt a platform thread's socket read.
    @NotNullByDefault
    private final class Body extends InputStream {
        /// Response stream released on close or by the cancelled read.
        private final InputStream input;
        /// Reused only after the previous worker has returned.
        private final byte[] buffer = new byte[IOUtils.DEFAULT_BUFFER_SIZE];
        /// Prevents reuse after cancellation or explicit closure.
        private boolean closed;

        /// Takes ownership of the undecoded response stream.
        Body(InputStream input) {
            this.input = input;
        }

        /// Returns the number of bytes the URL handler estimates can be read without blocking.
        @Override
        public int available() throws IOException {
            return closed ? 0 : input.available();
        }

        /// Reads one byte while observing cancellation.
        @Override
        public int read() throws IOException {
            return read(buffer, 0, 1) < 0 ? -1 : buffer[0] & 0xff;
        }

        /// Reads at most one block. A cancelled worker cannot modify the caller's buffer.
        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, bytes.length);
            if (closed)
                throw new IOException("Stream closed");
            if (length == 0)
                return 0;
            checkRequest(() -> false);
            int available = input.available();
            if (available > 0)
                return input.read(bytes, offset, Math.min(available, length));

            var read = new PendingRead(input, buffer, length);
            Schedulers.io().execute(read);
            int count;
            try {
                count = await(read, () -> false);
            } catch (Throwable failure) {
                // A cancelled worker owns the stream until it leaves the socket read.
                if (read.cancel(true))
                    closed = true;
                throw failure;
            }
            if (count > 0)
                System.arraycopy(buffer, 0, bytes, offset, count);
            return count;
        }

        /// Releases the response to the URL handler once.
        @Override
        public void close() throws IOException {
            if (!closed) {
                closed = true;
                input.close();
            }
        }
    }
}
