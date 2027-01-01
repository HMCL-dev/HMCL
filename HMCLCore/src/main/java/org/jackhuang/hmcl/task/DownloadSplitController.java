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
    /// Minimum marginal throughput gain per added connection (0.2 requires 1.2x when doubling).
    private static final double MIN_EFFICIENCY = 0.2;

    /// Start of the current sampling interval.
    private long start;
    /// Total bytes written at the start of the interval.
    private long initialBytes;
    /// Number of unfinished ranges at the start of the interval.
    private int sampleActive = 1;
    /// Throughput in bytes per second measured in the latest full interval.
    private double speed;
    /// Throughput before the latest probe, or zero when no comparison is pending.
    private double baseline;
    /// Active range count when [#baseline] was captured.
    private int baselineActive = 1;
    /// Whether the first full sample after a probe fell short of the required gain.
    private boolean missedGain;
    /// Highest parallelism that has demonstrated sufficient throughput gain.
    private int verified = 1;
    /// Optional bound imposed by an unsuccessful probe or a rejected request.
    private int ceiling = Integer.MAX_VALUE;

    /// Starts the first sample before reading the original response body.
    DownloadSplitController(long now) {
        start = now;
    }

    /// Returns the desired number of unfinished ranges, including the original if
    /// still active. Returns `active` when no additional request is warranted.
    /// The caller supplies the cumulative bytes written and total file length in
    /// bytes, and calls this method only when no range handshakes are pending.
    ///
    /// Each round can at most double parallelism. Replacing completed requests up to
    /// the verified level does not require a new gain. Two consecutive insufficient
    /// samples at a higher level suspend further probes without cancelling any work.
    int target(long now, long written, long total, int active, int maxConnections) {
        if (active == 0 || active >= ceiling)
            return active;

        if (active != sampleActive) {
            // A fast range finished. Measure the remaining work at its own speed.
            restart(now, written, active);
            return active;
        }

        long elapsed = now - start;
        if (elapsed < WINDOW)
            return active;

        speed = (written - initialBytes) * 1_000_000_000.0 / elapsed;
        initialBytes = written;
        start = now;
        if (baseline > 0) {
            double requiredGain = 1.0 + MIN_EFFICIENCY * (active - baselineActive) / baselineActive;
            if (speed < baseline * requiredGain) {
                if (missedGain)
                    ceiling = verified;
                missedGain = true;
                return active;
            }
            verified = active;
            baseline = 0;
        }

        if (speed <= 0 || total - written < MIN_REMAINING_SECONDS * speed || active >= maxConnections)
            return active;

        int limit = active < verified ? Math.min(verified, maxConnections) : maxConnections;
        return active + Math.min(active, limit - active);
    }

    /// Starts a full sample when the last handshake of a round with at least one
    /// accepted request resolves. A denied reservation does not start a probe.
    void expanded(long now, long written, int active) {
        if (ceiling == 1)
            return;
        baseline = speed;
        baselineActive = sampleActive;
        restart(now, written, active);
    }

    /// Discards mixed samples and keeps a pending comparison only while the
    /// active range count still exceeds both the verified and baseline levels.
    private void restart(long now, long written, int active) {
        if (active <= verified || active <= baselineActive)
            baseline = 0;
        missedGain = false;
        sampleActive = active;
        start = now;
        initialBytes = written;
    }

    /// Disables both probes and replacements without stopping existing requests.
    void stop() {
        ceiling = 1;
    }
}
