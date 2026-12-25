// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.glavo.url.WebURL;
import org.jackhuang.hmcl.download.DownloadSplitPolicy;
import org.jackhuang.hmcl.util.io.ContentEncoding;
import org.jackhuang.hmcl.util.io.IOUtils;
import org.jackhuang.hmcl.util.io.NetworkUtils;
import org.jackhuang.hmcl.util.io.UrlResponseInfo;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.RejectedExecutionException;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Coordinates the disjoint ranges of one HTTP response. The original request owns
/// the entire file until a second request proves it can supply a specific suffix.
/// This object's monitor protects range ownership, progress and worker lifetimes.
/// Network reads and positional writes take place outside the monitor.
@NotNullByDefault
final class HttpSplitDownload {
    /// Returns a coordinator for a fresh, seekable response with a reliable way to
    /// validate its contents, or null to keep using sequential download and resumption.
    static @Nullable HttpSplitDownload create(DownloadSplitPolicy policy, FetchTask.Context<?> sink,
                                              UrlResponseInfo response, long length, ContentEncoding encoding,
                                              Duration connectTimeout, Duration readTimeout,
                                              TaskExecutionContext execution) {
        if (policy.maxConnections() <= 1 || length / 2 < policy.minSplitSize()
                || !(sink instanceof FileDownloadContext<?> file)
                || response.responseCode() != HttpURLConnection.HTTP_OK
                || encoding != ContentEncoding.IDENTITY
                || !response.headers().firstValue("accept-ranges").orElse("").equalsIgnoreCase("bytes"))
            return null;

        @Nullable String tag = response.headers().firstValue("etag").orElse(null);
        if (!FetchTask.isStrongETag(tag)) {
            if (!file.hasExpectedChecksum())
                return null;
            tag = null;
        }
        return new HttpSplitDownload(policy, file, response.url(), length, tag, connectTimeout, readTimeout, execution);
    }

    /// Remaining half-open interval owned by one request.
    @NotNullByDefault
    private static final class Segment {
        /// First byte not yet claimed for writing.
        private long position;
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
    /// Final URL of the original response, reused without following further redirects.
    private final WebURL url;
    /// Number of bytes required to complete the file.
    private final long total;
    /// Strong validator sent with each request, absent only with an expected checksum.
    private final @Nullable String tag;
    /// Candidate connection timeout in milliseconds.
    private final int connectTimeout;
    /// Candidate read timeout in milliseconds.
    private final int readTimeout;
    /// Cancellation source for the file and all its writers.
    private final TaskExecutionContext execution;
    /// Progress reporter obtained on the file task's thread.
    private final TaskProgress progress;
    /// Throughput measurements for this response.
    private final DownloadSplitController controller = new DownloadSplitController(System.nanoTime());
    /// Interval served by the original connection.
    private final Segment primary;
    /// Requests with confirmed range ownership, including the original request.
    private final ArrayList<Segment> segments = new ArrayList<>();

    /// Number of bytes successfully written across all disjoint intervals.
    private long written;
    /// Number of auxiliary workers that have not yet returned their slots.
    private int workers;
    /// Number of unresolved range requests in the current expansion.
    private int pending;
    /// First failure that requires abandoning the staged file.
    private @Nullable Throwable failure;

    /// Initializes the original interval before any bytes are read.
    private HttpSplitDownload(DownloadSplitPolicy policy, FileDownloadContext<?> file, WebURL url,
                              long total, @Nullable String tag, Duration connectTimeout,
                              Duration readTimeout, TaskExecutionContext execution) {
        this.policy = policy;
        this.file = file;
        this.url = url;
        this.total = total;
        this.tag = tag;
        this.connectTimeout = (int) connectTimeout.toMillis();
        this.readTimeout = (int) readTimeout.toMillis();
        this.execution = execution;
        this.progress = execution.progress();
        this.primary = new Segment(0, total);
        segments.add(primary);
    }

    /// Samples the sequential prefix. When true, the caller must immediately pass the
    /// remainder of the original stream to [#transfer(InputStream)].
    synchronized boolean tryStart(long prefix) {
        primary.position = written = prefix;
        expand();
        if (workers == 0)
            return false;

        file.beginSplit();
        return true;
    }

    /// Tries to double the current parallelism, splitting each selected interval at
    /// most once per round. Must be called with the monitor held.
    private void expand() {
        if (pending != 0 || workers >= policy.maxConnections() - 1 || failure != null
                || !controller.shouldExpand(System.nanoTime(), written, total) || execution.isCancelled())
            return;

        int available = policy.maxConnections() - 1 - workers;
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
            } catch (RejectedExecutionException e) {
                FetchTask.SCHEDULER.release();
                controller.stop();
                return;
            } catch (Throwable e) {
                FetchTask.SCHEDULER.release();
                throw e;
            }

            source.pending = true;
            pending++;
            workers++;
        }
    }

    /// Finishes the original interval and waits for every admitted writer, including
    /// on failure or interruption. The caller must discard the sink on failure.
    void transfer(InputStream input) throws IOException, InterruptedException {
        try (input) {
            copy(primary, input);
        } catch (Throwable e) {
            fail(e);
        }

        boolean interrupted = false;
        synchronized (this) {
            while (workers != 0) {
                try {
                    wait();
                } catch (InterruptedException e) {
                    interrupted = true;
                    fail(e);
                }
            }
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

    /// Stops the other writers on the next cancellation check.
    private synchronized void fail(Throwable cause) {
        if (failure == null || cause instanceof Error)
            failure = cause;
    }

    /// Fetches a proposed suffix. Until its headers have been accepted, a failed
    /// request leaves the original writer free to finish its entire interval.
    private void runRange(Segment source, Segment suffix) {
        boolean accepted = false;
        try {
            synchronized (this) {
                if (failure != null || execution.isCancelled() || source.position >= suffix.position)
                    return;
            }

            HttpURLConnection connection = NetworkUtils.createHttpConnection(url);
            try {
                connection.setConnectTimeout(connectTimeout);
                connection.setReadTimeout(readTimeout);
                connection.setRequestProperty("Accept-Encoding", "identity");
                connection.setRequestProperty("Range", "bytes=" + suffix.position + "-" + (suffix.end - 1));
                if (tag != null)
                    connection.setRequestProperty("If-Range", tag);

                if (!matches(UrlResponseInfo.of(connection), suffix))
                    return;

                try (InputStream input = connection.getInputStream()) {
                    synchronized (this) {
                        if (failure != null || execution.isCancelled() || source.position >= suffix.position)
                            return;
                        source.end = suffix.position;
                        source.pending = false;
                        segments.add(suffix);
                        accepted = true;
                        if (--pending == 0)
                            controller.expanded(System.nanoTime(), written);
                    }
                    copy(suffix, input);
                }
            } finally {
                connection.disconnect();
            }
        } catch (Throwable e) {
            if (!accepted && (e instanceof IOException || e instanceof NumberFormatException)) {
                LOG.trace("Range request failed for " + NetworkUtils.dropQuery(url), e);
            } else {
                fail(e);
            }
        } finally {
            synchronized (this) {
                if (accepted) {
                    segments.remove(suffix);
                } else {
                    source.pending = false;
                    pending--;
                    controller.stop();
                }
                FetchTask.SCHEDULER.release();
                workers--;
                notifyAll();
            }
        }
    }

    /// Accepts only the exact byte range of the original representation.
    private boolean matches(UrlResponseInfo response, Segment suffix) throws IOException {
        var headers = response.headers();
        return response.responseCode() == HttpURLConnection.HTTP_PARTIAL
                && url.equals(response.url())
                && headers.firstValue("x-bmclapi-hash").isEmpty()
                && ContentEncoding.fromHeaders(headers) == ContentEncoding.IDENTITY
                && headers.firstValueAsLong("content-length").orElse(-1) == suffix.remaining()
                && headers.firstValue("content-range").orElse("").equals(
                        "bytes " + suffix.position + "-" + (suffix.end - 1) + "/" + total)
                && (tag == null || tag.equals(headers.firstValue("etag").orElse(null)));
    }

    /// Reads until the current boundary, which may move while a read is in progress.
    /// Only bytes reserved under the monitor may reach the positional writer.
    private void copy(Segment segment, InputStream input) throws IOException, InterruptedException {
        byte[] buffer = new byte[IOUtils.DEFAULT_BUFFER_SIZE];
        while (true) {
            int requested;
            synchronized (this) {
                if (failure != null || segment.remaining() == 0)
                    return;
                if (execution.isCancelled())
                    throw new InterruptedException();
                requested = (int) Math.min(buffer.length, segment.remaining());
            }

            int n = input.read(buffer, 0, requested);
            if (n < 0)
                throw new IOException("Unexpected end of HTTP range");
            FetchTask.updateDownloadSpeed(n);

            long offset;
            synchronized (this) {
                if (failure != null)
                    return;
                offset = segment.position;
                n = (int) Math.min(n, segment.remaining());
                segment.position += n;
            }
            file.writeAt(offset, buffer, 0, n);
            synchronized (this) {
                written += n;
                progress.update(written, total);
                expand();
            }
        }
    }
}
