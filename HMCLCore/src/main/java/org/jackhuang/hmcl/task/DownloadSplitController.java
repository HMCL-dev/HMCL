// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.jetbrains.annotations.NotNullByDefault;

import java.util.concurrent.TimeUnit;

/// Evaluates whether another round of HTTP range requests is worthwhile.
/// Samples count distinct file bytes written, including the sequential prefix.
/// The owner serializes calls and supplies a monotonic clock in nanoseconds.
@NotNullByDefault
final class DownloadSplitController {
    /// Minimum interval between throughput samples.
    private static final long WINDOW = TimeUnit.SECONDS.toNanos(1);
    /// Estimated seconds of work needed to justify another request.
    private static final int MIN_REMAINING_SECONDS = 5;
    /// Minimum ratio of new throughput to throughput before adding requests.
    private static final double REQUIRED_GAIN = 1.2;

    /// Start of the current sampling interval.
    private long start;
    /// Total bytes written at the start of the interval.
    private long initialBytes;
    /// Throughput in bytes per second measured in the latest full interval.
    private double speed;
    /// Throughput before the last increase, or zero when no comparison is pending.
    private double baseline;
    /// Whether growth has stopped for this attempt.
    private boolean stopped;

    /// Starts the first sample before reading the original response body.
    DownloadSplitController(long now) {
        start = now;
    }

    /// Returns true at most once per window, when the estimated time left is sufficient
    /// and the last expansion, if any, increased aggregate throughput by at least 20%.
    /// A skipped expansion due to unavailable slots does not require a subsequent gain.
    boolean shouldExpand(long now, long written, long total) {
        long elapsed = now - start;
        if (stopped || elapsed < WINDOW)
            return false;

        speed = (written - initialBytes) * 1_000_000_000.0 / elapsed;
        initialBytes = written;
        start = now;
        if (speed < baseline * REQUIRED_GAIN) {
            stop();
            return false;
        }
        baseline = 0;
        return speed > 0 && total - written >= MIN_REMAINING_SECONDS * speed;
    }

    /// Starts measuring the gain after the new requests have received their headers.
    void expanded(long now, long written) {
        baseline = speed;
        start = now;
        initialBytes = written;
    }

    /// Prevents further expansion without stopping existing requests.
    void stop() {
        stopped = true;
    }
}
