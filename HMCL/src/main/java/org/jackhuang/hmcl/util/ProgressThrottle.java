// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util;

import org.jetbrains.annotations.NotNullByDefault;

import java.util.concurrent.TimeUnit;

/// Limits progress updates for a single task display. Callers must serialize the
/// decision and the submission of each accepted update.
@NotNullByDefault
public final class ProgressThrottle {
    /// Whether any update has been accepted.
    private boolean reported;
    /// Monotonic timestamp of the last accepted update, in nanoseconds.
    private long lastReport;

    /// Creates a throttle ready to accept the first progress report.
    public ProgressThrottle() {
    }

    /// Accepts the first fraction and every completion. Other reports are accepted
    /// only when at least one second has elapsed since the last accepted report.
    /// Rejected reports are discarded.
    ///
    /// @param fraction the task progress in the range [0, 1]
    /// @return true if the caller should submit this update
    public boolean shouldReport(double fraction) {
        return shouldReport(fraction, System.nanoTime());
    }

    /// Applies the same rule using the supplied monotonic timestamp in nanoseconds.
    boolean shouldReport(double fraction, long now) {
        if (reported && fraction != 1.0 && now - lastReport < TimeUnit.SECONDS.toNanos(1))
            return false;

        reported = true;
        lastReport = now;
        return true;
    }
}
