// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util;

import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/// Checks display throttling with explicit timestamps instead of wall-clock delays.
@NotNullByDefault
final class ProgressThrottleTest {
    /// Rejected updates do not postpone the next eligible report.
    @Test
    void acceptsFirstReportAndOneSecondBoundary() {
        ProgressThrottle throttle = new ProgressThrottle();
        long second = TimeUnit.SECONDS.toNanos(1);
        assertTrue(throttle.shouldReport(0, 0));
        assertFalse(throttle.shouldReport(0.25, second - 1));
        assertTrue(throttle.shouldReport(0.5, second));
        assertFalse(throttle.shouldReport(0.75, second));
    }

    /// Every completion bypasses the interval and starts a new one for retries.
    @Test
    void acceptsCompletionImmediately() {
        ProgressThrottle throttle = new ProgressThrottle();
        long second = TimeUnit.SECONDS.toNanos(1);
        assertTrue(throttle.shouldReport(0.5, 0));
        assertTrue(throttle.shouldReport(1, 1));
        assertTrue(throttle.shouldReport(1, 2));
        assertFalse(throttle.shouldReport(0, second + 1));
        assertTrue(throttle.shouldReport(0.25, second + 2));
    }
}
