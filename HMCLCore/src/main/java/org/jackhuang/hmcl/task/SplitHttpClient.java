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
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Opens GET requests for one download target. Each request uses its own
/// [HttpURLConnection]. The caller handles redirects, retries and decoding.
@NotNullByDefault
final class SplitHttpClient {
    /// Guards creation and cancellation of the shared cancellation timer task.
    private static final ReentrantLock MONITOR_LOCK = new ReentrantLock();
    /// Virtual-thread readers currently open across all downloads.
    private static final Set<ActiveReader> ACTIVE_READERS = ConcurrentHashMap.newKeySet();
    /// Daemon timer created on demand to observe cooperative cancellation for virtual-thread reads.
    private static @Nullable Timer monitorTimer;
    /// Scheduled polling task, present only while virtual-thread readers are active.
    private static @Nullable TimerTask monitorTask;

    /// Registers a virtual-thread reader with the shared cancellation monitor.
    private static void addMonitorReader(ActiveReader reader) {
        MONITOR_LOCK.lock();
        try {
            ACTIVE_READERS.add(reader);
            if (monitorTask == null) {
                if (monitorTimer == null)
                    monitorTimer = new Timer("HttpCancellationMonitor", true);
                monitorTask = new TimerTask() {
                    /// Interrupts virtual-thread readers whose downloads have been cancelled or aborted.
                    @Override
                    public void run() {
                        pollActiveReaders();
                    }
                };
                monitorTimer.schedule(monitorTask, 100, 100);
            }
        } finally {
            MONITOR_LOCK.unlock();
        }
    }

    /// Removes a reader from the shared cancellation monitor.
    private static void removeMonitorReader(ActiveReader reader) {
        ACTIVE_READERS.remove(reader);
    }

    /// Polls all registered virtual-thread readers and stops the timer task once idle.
    private static void pollActiveReaders() {
        for (ActiveReader reader : ACTIVE_READERS) {
            if (reader.shouldInterrupt())
                reader.interruptIfReading();
        }
        MONITOR_LOCK.lock();
        try {
            if (ACTIVE_READERS.isEmpty() && monitorTask != null) {
                monitorTask.cancel();
                monitorTask = null;
            }
        } finally {
            MONITOR_LOCK.unlock();
        }
    }

    /// Tracks one virtual thread reading from a response body so cancellation or abort
    /// interrupts only the socket read and never leaks the interrupt status afterward.
    @NotNullByDefault
    private static final class ActiveReader {
        /// Owning client providing cancellation and abort state.
        private final SplitHttpClient client;
        /// Virtual thread performing reads on the owning body.
        private final Thread thread;
        /// Whether `thread` is currently inside a blocking stream read.
        private boolean reading;
        /// Whether this monitor or [#abort()] interrupted `thread` for the current read.
        private boolean interrupted;

        /// Creates a tracker for `thread` on behalf of `client`.
        private ActiveReader(SplitHttpClient client, Thread thread) {
            this.client = client;
            this.thread = thread;
        }

        /// Returns whether the owning download has been cancelled or aborted.
        private boolean shouldInterrupt() {
            return client.aborted || client.execution.isCancelled();
        }

        /// Interrupts the thread once if it is currently blocked inside a read.
        private synchronized void interruptIfReading() {
            if (reading && !interrupted) {
                interrupted = true;
                thread.interrupt();
            }
        }
    }

    /// Target of the initial request and all its ranges.
    private final WebURL url;
    /// Connection timeout in milliseconds, or zero for no timeout.
    private final int connectTimeout;
    /// Socket read timeout in milliseconds, or zero for no timeout.
    private final int readTimeout;
    /// Source of cancellation for the download.
    private final TaskExecutionContext execution;
    /// Virtual-thread readers owned by this client for immediate interruption on [#abort()].
    private final Set<ActiveReader> readers = ConcurrentHashMap.newKeySet();
    /// Set when a failed range invalidates its siblings.
    private volatile boolean aborted;

    /// Binds requests to the same target, timeouts and cancellation source.
    SplitHttpClient(WebURL url, Duration connectTimeout, Duration readTimeout, TaskExecutionContext execution) {
        this.url = url;
        this.connectTimeout = Math.toIntExact(connectTimeout.toMillis());
        this.readTimeout = Math.toIntExact(readTimeout.toMillis());
        this.execution = execution;
    }

    /// Stops pending requests and interrupts any active virtual-thread reads immediately.
    void abort() {
        aborted = true;
        for (ActiveReader reader : readers) {
            reader.interruptIfReading();
        }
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
        var disconnectLock = new ReentrantLock();
        var request = Schedulers.io().submit(() -> {
            // A platform thread can complete a SOCKS handshake after cancellation.
            // Check again before the URL handler sends the GET.
            connection.connect();
            if (Thread.currentThread().isInterrupted()) {
                disconnectQuietly(connection, disconnectLock);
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
            try {
                Schedulers.io().execute(() -> disconnectQuietly(connection, disconnectLock));
            } catch (RejectedExecutionException ignored) {
                // Do not mask the original failure during shutdown.
            }
            throw failure;
        }
    }

    /// Serializes and contains failures from concurrent disconnect attempts.
    private static void disconnectQuietly(HttpURLConnection connection, ReentrantLock lock) {
        lock.lock();
        try {
            connection.disconnect();
        } catch (RuntimeException e) {
            LOG.trace("Ignored failure while disconnecting HTTP connection", e);
        } finally {
            lock.unlock();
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

    /// Reads directly on virtual threads using interruptible socket polling.
    /// On platform threads, reads available bytes directly and dispatches blocking
    /// reads to an I/O worker with a private buffer so cancellation never waits for the socket.
    @NotNullByDefault
    private final class Body extends InputStream {
        /// Response stream released on close or by a cancelled platform-thread read.
        private final InputStream input;
        /// Private buffer allocated lazily only for blocking platform-thread reads.
        private byte @Nullable [] platformBuffer;
        /// Active virtual-thread registration, cleared when closed.
        private @Nullable ActiveReader activeReader;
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
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        /// Reads at most `length` bytes while observing cancellation and abort requests.
        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, bytes.length);
            if (closed)
                throw new IOException("Stream closed");
            if (length == 0)
                return 0;
            if (Thread.currentThread().isVirtual())
                return readVirtual(bytes, offset, length);

            checkRequest(() -> false);
            int available = input.available();
            if (available > 0)
                return input.read(bytes, offset, Math.min(available, length));

            byte[] buffer = platformBuffer;
            if (buffer == null) {
                buffer = new byte[IOUtils.DEFAULT_BUFFER_SIZE];
                platformBuffer = buffer;
            }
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

        /// Reads directly on the calling virtual thread without per-read task dispatch.
        private int readVirtual(byte[] bytes, int offset, int length) throws IOException {
            ActiveReader reader = registerReader(Thread.currentThread());
            synchronized (reader) {
                checkRequest(() -> false);
                reader.reading = true;
            }
            try {
                return input.read(bytes, offset, length);
            } catch (InterruptedIOException e) {
                finishReading(reader);
                // SocketTimeoutException extends InterruptedIOException, so only remap actual cancellation/abort.
                if (execution.isCancelled())
                    throw new CancellationException("Cancelled during HTTP request");
                if (aborted)
                    throw new IOException("HTTP request no longer needed");
                throw e;
            } finally {
                finishReading(reader);
            }
        }

        /// Registers the calling virtual thread if needed and returns its tracker.
        private ActiveReader registerReader(Thread thread) {
            @Nullable ActiveReader current = activeReader;
            if (current != null && current.thread == thread)
                return current;
            if (current != null)
                unregisterReader();
            var reader = new ActiveReader(SplitHttpClient.this, thread);
            activeReader = reader;
            readers.add(reader);
            addMonitorReader(reader);
            return reader;
        }

        /// Removes the current virtual-thread registration from both the client and global monitor.
        private void unregisterReader() {
            @Nullable ActiveReader current = activeReader;
            if (current != null) {
                activeReader = null;
                readers.remove(current);
                removeMonitorReader(current);
            }
        }

        /// Marks the read finished and clears any interrupt injected by this client.
        private static void finishReading(ActiveReader reader) {
            synchronized (reader) {
                if (!reader.reading)
                    return;
                reader.reading = false;
                if (reader.interrupted) {
                    reader.interrupted = false;
                    Thread.interrupted();
                }
            }
        }

        /// Unregisters any active reader and releases the response to the URL handler once.
        @Override
        public void close() throws IOException {
            if (!closed) {
                closed = true;
                try {
                    unregisterReader();
                } finally {
                    input.close();
                }
            }
        }
    }
}
