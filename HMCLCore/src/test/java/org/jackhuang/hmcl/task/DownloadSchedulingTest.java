// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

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
        assertEquals(1, controller.target(SECOND - 1, 1, 900, 1, 4));
        assertEquals(1, controller.target(SECOND, 300, 900, 1, 4));
        assertEquals(2, controller.target(2 * SECOND, 400, 900, 1, 4));
    }

    /// A denied reservation does not count as an unsuccessful throughput experiment.
    @Test
    void retriesWhenCapacityWasUnavailable() {
        var controller = new DownloadSplitController(0);
        assertEquals(2, controller.target(SECOND, 100, 10_000, 1, 4));
        assertEquals(2, controller.target(2 * SECOND, 200, 10_000, 1, 4));
    }

    /// Excludes handshakes and allows one low sample while the new connection warms up.
    @Test
    void toleratesSlowStart() {
        var controller = new DownloadSplitController(0);
        assertEquals(2, controller.target(SECOND, 100, 10_000, 1, 8));
        controller.expanded(3 * SECOND, 250, 2);
        assertEquals(2, controller.target(4 * SECOND, 360, 10_000, 2, 8));
        assertEquals(4, controller.target(5 * SECOND, 480, 10_000, 2, 8));
    }

    /// After two low samples the previous level remains available for slow ranges,
    /// but restoring it cannot start another unsuccessful probe.
    @Test
    void retainsVerifiedCapacityAfterFailedProbe() {
        var controller = new DownloadSplitController(0);
        assertEquals(2, controller.target(SECOND, 100, 10_000, 1, 8));
        controller.expanded(SECOND, 100, 2);
        assertEquals(4, controller.target(2 * SECOND, 300, 10_000, 2, 8));
        controller.expanded(2 * SECOND, 300, 4);
        assertEquals(4, controller.target(3 * SECOND, 539, 10_000, 4, 8));
        assertEquals(4, controller.target(4 * SECOND, 778, 10_000, 4, 8));
        assertEquals(4, controller.target(5 * SECOND, 1300, 10_000, 4, 8));
        assertEquals(1, controller.target(6 * SECOND, 1310, 10_000, 1, 8));
        assertEquals(2, controller.target(7 * SECOND, 1320, 10_000, 1, 8));
        controller.expanded(7 * SECOND, 1320, 2);
        assertEquals(2, controller.target(8 * SECOND, 1500, 10_000, 2, 8));
    }

    /// When three fast ranges finish during a probe, discard the mixed sample.
    /// Restore the previous level and allow a new probe even if the tail is slow.
    @Test
    void replenishesSlowTailAfterFastRangesFinish() {
        var controller = new DownloadSplitController(0);
        assertEquals(2, controller.target(SECOND, 100, 10_000, 1, 4));
        controller.expanded(SECOND, 100, 2);
        assertEquals(4, controller.target(2 * SECOND, 300, 10_000, 2, 4));
        controller.expanded(2 * SECOND, 300, 4);
        assertEquals(1, controller.target(3 * SECOND, 320, 10_000, 1, 4));
        assertEquals(2, controller.target(4 * SECOND, 340, 10_000, 1, 4));
        controller.expanded(4 * SECOND, 340, 2);
        assertEquals(4, controller.target(5 * SECOND, 360, 10_000, 2, 4));
    }

    /// Partial expansion scales the required gain to the number of added connections
    /// while genuinely flat throughput still caps further probes at the verified level.
    @Test
    void scalesThresholdForPartialExpansion() {
        var controller = new DownloadSplitController(0);
        assertEquals(2, controller.target(SECOND, 100, 100_000, 1, 16));
        controller.expanded(SECOND, 100, 2);
        assertEquals(4, controller.target(2 * SECOND, 300, 100_000, 2, 16));
        controller.expanded(2 * SECOND, 300, 4);
        assertEquals(8, controller.target(3 * SECOND, 700, 100_000, 4, 16));
        controller.expanded(3 * SECOND, 700, 8);
        assertEquals(16, controller.target(4 * SECOND, 1500, 100_000, 8, 16));

        // Only one spare slot was granted (8 -> 9); +11.25% exceeds the scaled 2.5% requirement.
        controller.expanded(4 * SECOND, 1500, 9);
        assertEquals(16, controller.target(5 * SECOND, 2390, 100_000, 9, 16));

        // Flat throughput across two windows at 10 connections caps the ceiling at verified = 9.
        controller.expanded(5 * SECOND, 2390, 10);
        assertEquals(10, controller.target(6 * SECOND, 3280, 100_000, 10, 16));
        assertEquals(10, controller.target(7 * SECOND, 4170, 100_000, 10, 16));
        assertEquals(1, controller.target(8 * SECOND, 4180, 100_000, 1, 16));
        assertEquals(2, controller.target(9 * SECOND, 4190, 100_000, 1, 16));
        assertEquals(9, controller.target(10 * SECOND, 4200, 100_000, 9, 16));
    }

    /// Even replacement requests are disabled when the server rejects ranges.
    @Test
    void rejectionDisablesReplacements() {
        var controller = new DownloadSplitController(0);
        assertEquals(2, controller.target(SECOND, 100, 10_000, 1, 3));
        controller.expanded(SECOND, 100, 2);
        assertEquals(3, controller.target(2 * SECOND, 300, 10_000, 2, 3));
        controller.stop();
        controller.expanded(2 * SECOND, 300, 3);
        assertEquals(1, controller.target(3 * SECOND, 320, 10_000, 1, 3));
        assertEquals(1, controller.target(4 * SECOND, 340, 10_000, 1, 3));
    }

    /// A cancelled file can leave the queue while a range still holds the only slot.
    @Test
    void cancelsWhileWaitingForCapacity() throws Exception {
        var scheduler = new DownloadScheduler();
        scheduler.setLimit(1);
        assertTrue(scheduler.tryAcquireRange());
        var waiting = new CountDownLatch(1);
        var cancelled = new AtomicBoolean();
        try {
            var acquired = scheduler.executor.submit(() -> {
                scheduler.acquire(() -> {
                    if (cancelled.get())
                        throw new CancellationException();
                    waiting.countDown();
                });
                return true;
            });
            assertTrue(waiting.await(5, TimeUnit.SECONDS));
            cancelled.set(true);
            var failure = assertThrows(ExecutionException.class, () -> acquired.get(5, TimeUnit.SECONDS));
            assertInstanceOf(CancellationException.class, failure.getCause());
            assertFalse(scheduler.tryAcquireRange());
            scheduler.release();
            assertTrue(scheduler.tryAcquireRange());
            scheduler.release();
        } finally {
            scheduler.executor.shutdownNow();
        }
    }

    /// A range cannot take the available slot while an ordinary file checks cancellation.
    @Test
    void retainsFilePriorityDuringCancellationCheck() throws Exception {
        var scheduler = new DownloadScheduler();
        scheduler.setLimit(1);
        try {
            scheduler.acquire(() -> assertFalse(scheduler.tryAcquireRange()));
            assertFalse(scheduler.tryAcquireRange());
            scheduler.release();
            assertTrue(scheduler.tryAcquireRange());
            scheduler.release();
        } finally {
            scheduler.executor.shutdownNow();
        }
    }

    /// A live limit decrease retains outstanding loans. A waiting file gets the
    /// first slot released after the scheduler has returned below the new limit.
    @Test
    void sharesCapacityWithWaitingFiles() throws Exception {
        var scheduler = new DownloadScheduler();
        scheduler.setLimit(2);
        scheduler.acquire(() -> {});
        assertTrue(scheduler.tryAcquireRange());
        assertFalse(scheduler.tryAcquireRange());
        scheduler.setLimit(1);
        scheduler.release();
        assertFalse(scheduler.tryAcquireRange());

        var started = new CountDownLatch(1);
        var acquired = scheduler.executor.submit(() -> {
            started.countDown();
            scheduler.acquire(() -> {});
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
