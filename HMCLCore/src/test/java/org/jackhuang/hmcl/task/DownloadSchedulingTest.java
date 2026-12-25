// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.jackhuang.hmcl.util.platform.Bits;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/// Exercises the thresholds and reservation rules without relying on network speed.
@NotNullByDefault
final class DownloadSchedulingTest {
    /// One full sampling interval, in nanoseconds.
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);

    /// Skips short transfers and reconsiders a transfer that slows down.
    @Test
    void estimatesRemainingTime() {
        var controller = new DownloadSplitController(0);
        assertFalse(controller.shouldExpand(SECOND - 1, 1, 900));
        assertFalse(controller.shouldExpand(SECOND, 300, 900));
        assertTrue(controller.shouldExpand(2 * SECOND, 400, 900));
    }

    /// A denied reservation does not count as an unsuccessful throughput experiment.
    @Test
    void retriesWhenCapacityWasUnavailable() {
        var controller = new DownloadSplitController(0);
        assertTrue(controller.shouldExpand(SECOND, 100, 10_000));
        assertTrue(controller.shouldExpand(2 * SECOND, 200, 10_000));
    }

    /// Excludes request setup and compares each full window with the pre-expansion rate.
    @Test
    void requiresSustainedThroughputGain() {
        var controller = new DownloadSplitController(0);
        assertTrue(controller.shouldExpand(SECOND, 100, 10_000));
        controller.expanded(3 * SECOND, 250);
        assertTrue(controller.shouldExpand(4 * SECOND, 370, 10_000));
        controller.expanded(4 * SECOND, 370);
        assertFalse(controller.shouldExpand(5 * SECOND, 513, 10_000));
        assertFalse(controller.shouldExpand(6 * SECOND, 1000, 10_000));
    }

    /// A live limit decrease retains outstanding loans. A waiting file gets the
    /// first slot released after the scheduler has returned below the new limit.
    @Test
    void sharesCapacityWithWaitingFiles() throws Exception {
        var scheduler = new DownloadScheduler();
        scheduler.setLimit(2);
        scheduler.acquire();
        assertTrue(scheduler.tryAcquireRange());
        assertFalse(scheduler.tryAcquireRange());
        scheduler.setLimit(1);
        scheduler.release();
        assertFalse(scheduler.tryAcquireRange());

        var started = new CountDownLatch(1);
        var acquired = scheduler.executor.submit(() -> {
            started.countDown();
            scheduler.acquire();
            return true;
        });
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertFalse(acquired.isDone());
            scheduler.release();
            assertTrue(acquired.get(5, TimeUnit.SECONDS));
            assertFalse(scheduler.tryAcquireRange());
            scheduler.setLimit(2);
            assertTrue(scheduler.tryAcquireRange());
            scheduler.release();
            scheduler.release();
        } finally {
            scheduler.executor.shutdownNow();
        }
    }
}
