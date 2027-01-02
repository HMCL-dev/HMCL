// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.jackhuang.hmcl.download.DownloadSplitPolicy;
import org.jackhuang.hmcl.util.io.ContentEncoding;
import org.jackhuang.hmcl.util.io.IOUtils;
import org.jackhuang.hmcl.util.io.UrlResponseInfo;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/// Coordinates the disjoint ranges of one HTTP response. The original request owns
/// the entire file until a second request proves it can supply a specific suffix.
/// This object's lock protects range ownership, progress and worker lifetimes.
/// Network reads and positional writes take place outside the lock.
@NotNullByDefault
final class HttpSplitDownload {
    /// Returns a coordinator for a fresh, seekable response with a reliable way to
    /// validate its contents, or null to keep using sequential download and resumption.
    static @Nullable HttpSplitDownload create(DownloadSplitPolicy policy, FetchTask.Context<?> sink,
                                              UrlResponseInfo response, long length, ContentEncoding encoding,
                                              SplitHttpClient client,
                                              TaskExecutionContext execution) {
        if (policy.maxConnections() <= 1 || length / 2 < policy.minSplitSize()
                || !(sink instanceof FileDownloadContext<?> file)
                || response.responseCode() != HttpURLConnection.HTTP_OK
                || encoding != ContentEncoding.IDENTITY
                || !"bytes".equalsIgnoreCase(FetchTask.singleHeader(response, "accept-ranges")))
            return null;

        @Nullable String tag = FetchTask.singleHeader(response, "etag");
        if (!FetchTask.isStrongETag(tag)) {
            if (!file.hasExpectedChecksum())
                return null;
            tag = null;
        }
        return new HttpSplitDownload(policy, file, length, tag, client, execution);
    }

    /// Remaining half-open interval owned by one request.
    @NotNullByDefault
    private static final class Segment {
        /// First byte not yet claimed for writing. The cancellation check reads this
        /// without taking the lock, which may be held by a progress listener.
        private volatile long position;
        /// Exclusive upper bound, reduced only after a valid range response.
        private long end;
        /// Whether another request is negotiating a split of this segment.
        private boolean pending;

        /// Assigns the interval from `start` inclusive to `end` exclusive.
        private Segment(long start, long end) {
            this.position = start;
            this.end = end;
        }

        /// Returns the number of bytes still available to split.
        private long remaining() {
            return end - position;
        }
    }

    /// Limits inherited from the entire redirect chain.
    private final DownloadSplitPolicy policy;
    /// Temporary file shared by the writers.
    private final FileDownloadContext<?> file;
    /// Number of bytes required to complete the file.
    private final long total;
    /// Strong validator sent with each request, absent only with an expected checksum.
    private final @Nullable String tag;
    /// Target and cancellation state shared by the original request and its ranges.
    private final SplitHttpClient client;
    /// Cancellation source for the file and all its writers.
    private final TaskExecutionContext execution;
    /// Progress reporter obtained on the file task's thread.
    private final TaskProgress progress;
    /// Serializes progress listener callbacks outside this coordinator's lock.
    private final ReentrantLock progressLock = new ReentrantLock();
    /// Guards range ownership, progress accounting, failure state and worker lifetime.
    private final ReentrantLock lock = new ReentrantLock();
    /// Signalled once every admitted request has finished and released its slot.
    private final Condition requestsFinished = lock.newCondition();
    /// Highest cumulative byte count already delivered to [#progress].
    private long reportedWritten;
    /// Throughput measurements for this response.
    private final DownloadSplitController controller = new DownloadSplitController(System.nanoTime());
    /// Interval served by the original connection.
    private final Segment primary;
    /// Requests with confirmed range ownership, including the original request.
    private final ArrayList<Segment> segments = new ArrayList<>();

    /// Number of bytes successfully written across all disjoint intervals.
    private long written;
    /// Requests still holding slots, including the original until it closes.
    private int requests = 1;
    /// Number of unresolved range requests in the current expansion.
    private int pending;
    /// Whether any split was accepted during the current round of handshakes.
    private boolean expanded;
    /// First failure of the transfer, superseded only by an error.
    private @Nullable Throwable failure;

    /// Initializes the original interval before any bytes are read.
    private HttpSplitDownload(DownloadSplitPolicy policy, FileDownloadContext<?> file,
                              long total, @Nullable String tag, SplitHttpClient client, TaskExecutionContext execution) {
        this.policy = policy;
        this.file = file;
        this.total = total;
        this.tag = tag;
        this.client = client;
        this.execution = execution;
        this.progress = execution.progress();
        this.primary = new Segment(0, total);
        segments.add(primary);
    }

    /// Returns whether any suffix acquired ownership. Call only after transfer ends.
    boolean isSplit() {
        return file.isSplit();
    }

    /// Returns the number of successful bytes, a contiguous prefix only if no split was accepted.
    long written() {
        return written;
    }

    /// Counts confirmed intervals with bytes still to claim, under the lock.
    private int active() {
        int count = 0;
        for (Segment segment : segments) {
            if (segment.remaining() > 0)
                count++;
        }
        return count;
    }

    /// Samples throughput even at capacity and offers the largest remaining intervals
    /// to new writers. Must be called with the lock held.
    private void expand() {
        if (pending != 0 || failure != null || execution.isCancelled())
            return;

        int active = active();
        int target = controller.target(System.nanoTime(), written, total, active, policy.maxConnections());
        int available = Math.min(target - active, policy.maxConnections() - requests);
        expanded = false;
        while (available-- > 0) {
            @Nullable Segment largest = null;
            for (Segment segment : segments) {
                if (!segment.pending && segment.remaining() / 2 >= policy.minSplitSize()
                        && (largest == null || segment.remaining() > largest.remaining()))
                    largest = segment;
            }
            if (largest == null)
                return;

            Segment source = largest;
            Segment suffix = new Segment(source.position + source.remaining() / 2, source.end);
            if (!FetchTask.SCHEDULER.tryAcquireRange())
                return;
            try {
                Schedulers.io().execute(() -> runRange(source, suffix));
            } catch (Throwable e) {
                FetchTask.SCHEDULER.release();
                if (e instanceof RejectedExecutionException) {
                    controller.stop();
                    return;
                }
                throw e;
            }
            source.pending = true;
            pending++;
            requests++;
        }
    }

    /// Returns a borrowed slot when any request finishes, even if the original
    /// finishes first. FetchTask retains the last slot until the task exits.
    private void releaseRequest() {
        if (--requests > 0)
            FetchTask.SCHEDULER.release();
        else
            requestsFinished.signalAll();
    }

    /// Closes the original input after its interval and waits for every admitted writer, including
    /// on failure or interruption. Until a range is accepted, successfully appended
    /// bytes remain a sequential prefix that the caller may resume.
    ///
    /// @throws IOException if a transfer or write fails or the file is incomplete
    /// @throws InterruptedException if cancellation or interruption is detected
    void transfer(InputStream input) throws IOException, InterruptedException {
        try (input) {
            copy(primary, input);
        } catch (Throwable e) {
            fail(e);
        }

        boolean interrupted = false;
        lock.lock();
        try {
            releaseRequest();
            while (requests != 0) {
                try {
                    requestsFinished.await();
                } catch (InterruptedException e) {
                    interrupted = true;
                    fail(e);
                }
            }
        } finally {
            lock.unlock();
        }
        if (interrupted)
            Thread.currentThread().interrupt();
        if (failure instanceof Error error)
            throw error;
        if (execution.isCancelled() || failure instanceof InterruptedException)
            throw new InterruptedException();
        if (failure instanceof RuntimeException runtime)
            throw runtime;
        if (failure instanceof IOException io)
            throw io;
        if (failure != null || written != total)
            throw new IOException("Incomplete parallel download: " + written + " of " + total, failure);
    }

    /// Stops sibling exchanges, including those waiting for a response header.
    private void fail(Throwable cause) {
        lock.lock();
        try {
            if (failure == null || cause instanceof Error)
                failure = cause;
            client.abort();
        } finally {
            lock.unlock();
        }
    }

    /// Resolves exactly one handshake, including stale proposals. A mixed round
    /// starts its measurement when the last proposal resolves, in any order.
    private void resolved(Segment source, boolean accepted) {
        source.pending = false;
        expanded |= accepted;
        if (--pending == 0 && expanded)
            controller.expanded(System.nanoTime(), written, active());
    }

    /// Fetches a proposed suffix. Only a validated response transfers ownership.
    /// A late response leaves the original request and future probes intact.
    private void runRange(Segment source, Segment suffix) {
        boolean accepted = false;
        try {
            lock.lock();
            try {
                if (failure != null || execution.isCancelled() || source.position >= suffix.position)
                    return;
            } finally {
                lock.unlock();
            }

            long start = suffix.position;
            var headers = new HashMap<String, String>();
            headers.put("Accept-Encoding", "identity");
            headers.put("Range", "bytes=" + start + "-" + (suffix.end - 1));
            if (tag != null)
                headers.put("If-Range", tag);

            var response = client.get(headers, null, () -> source.position >= start);
            try (InputStream input = response.body()) {
                boolean matches = response.info().headers().firstValue("x-bmclapi-hash").isEmpty()
                        && FetchTask.matchesRange(response.info(), start, suffix.end, total, tag);
                lock.lock();
                try {
                    if (failure != null || execution.isCancelled() || source.position >= suffix.position)
                        return;
                    if (!matches) {
                        controller.stop();
                        return;
                    }
                    source.end = suffix.position;
                    if (!file.isSplit())
                        file.beginSplit();
                    segments.add(suffix);
                    accepted = true;
                    resolved(source, true);
                } finally {
                    lock.unlock();
                }
                copy(suffix, input);
            }
        } catch (Throwable e) {
            if (!accepted && e instanceof IOException) {
                lock.lock();
                try {
                    if (failure == null && source.position < suffix.position)
                        controller.stop();
                } finally {
                    lock.unlock();
                }
            } else {
                fail(e);
            }
        } finally {
            lock.lock();
            try {
                if (accepted)
                    segments.remove(suffix);
                else
                    resolved(source, false);
                releaseRequest();
            } finally {
                lock.unlock();
            }
        }
    }

    /// Reads until the current boundary, which may move while a read is in progress.
    /// Only bytes reserved under the lock may reach the positional writer.
    private void copy(Segment segment, InputStream input) throws IOException, InterruptedException {
        byte[] buffer = new byte[IOUtils.DEFAULT_BUFFER_SIZE];
        while (true) {
            int requested;
            lock.lock();
            try {
                if (failure != null || segment.remaining() == 0)
                    return;
                if (execution.isCancelled())
                    throw new InterruptedException();
                requested = (int) Math.min(buffer.length, segment.remaining());
            } finally {
                lock.unlock();
            }

            int n = input.read(buffer, 0, requested);
            if (n > 0)
                FetchTask.updateDownloadSpeed(n);

            long offset;
            boolean positional;
            lock.lock();
            try {
                if (failure != null || segment.remaining() == 0)
                    return;
                if (n < 0)
                    throw new IOException("Unexpected end of HTTP range");
                if (n == 0)
                    continue;
                offset = segment.position;
                n = (int) Math.min(n, segment.remaining());
                segment.position += n;
                positional = file.isSplit();
            } finally {
                lock.unlock();
            }
            // A sequential write claimed before the first split still owns its
            // prefix even if the suffix starts writing before this call returns.
            if (positional)
                file.writeAt(offset, buffer, 0, n);
            else
                file.append(buffer, n);
            long currentWritten;
            lock.lock();
            try {
                written += n;
                currentWritten = written;
                expand();
            } finally {
                lock.unlock();
            }
            progressLock.lock();
            try {
                if (currentWritten > reportedWritten) {
                    reportedWritten = currentWritten;
                    progress.update(currentWritten, total);
                }
            } finally {
                progressLock.unlock();
            }
        }
    }
}
