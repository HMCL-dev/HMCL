// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.jackhuang.hmcl.util.Lang;
import org.jackhuang.hmcl.util.platform.Bits;
import org.jackhuang.hmcl.util.platform.SystemInfo;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/// Bounds the combined number of file downloads and auxiliary HTTP requests.
/// File downloads may wait for capacity. Range requests can only borrow unused slots.
@NotNullByDefault
final class DownloadScheduler {
    /// Executor for ordinary downloads. Auxiliary work runs on [Schedulers#io()]
    /// so it cannot be queued behind the files waiting for it.
    final ExecutorService executor;

    /// Maximum number of simultaneous reservations.
    private volatile int limit;
    /// Shared by both executors so that waiting file tasks take precedence over ranges.
    private final Permits permits;
    /// Files waiting for capacity, including those temporarily outside the semaphore
    /// queue while checking cancellation after a timeout.
    private final AtomicInteger waitingFiles = new AtomicInteger();

    /// Reduces the available count without blocking the settings thread or creating
    /// another task to wait for the surplus permits.
    @NotNullByDefault
    private static final class Permits extends Semaphore {
        /// Creates a fair semaphore with one permit per download slot.
        private Permits(int limit) {
            super(limit, true);
        }

        /// Adjusts capacity by a signed delta. A negative balance is repaid as requests finish.
        private void adjust(int delta) {
            if (delta > 0)
                release(delta);
            else
                reducePermits(-delta);
        }
    }

    /// Returns four slots per available processor, capped at 256 for 64-bit virtual
    /// thread executors and 64 otherwise. The processor count must be positive.
    static int automaticLimit(int processors, Bits bits, boolean virtualThreads) {
        int cap = virtualThreads && bits == Bits.BIT_64 ? 256 : 64;
        return Math.min(processors, cap / 4) * 4;
    }

    /// Creates a scheduler with the automatic limit for its executor and runtime.
    DownloadScheduler() {
        @Nullable ExecutorService virtual = Schedulers.newVirtualThreadPerTaskExecutor("Download");
        limit = automaticLimit(Runtime.getRuntime().availableProcessors(), SystemInfo.CURRENT_ARCH.getBits(), virtual != null);
        permits = new Permits(limit);
        executor = virtual != null ? virtual : Lang.threadPool("Download", true, limit, 10, TimeUnit.SECONDS);
    }

    /// Returns the configured concurrency, including slots temporarily on loan to range requests.
    int limit() {
        return limit;
    }

    /// Sets a positive limit without revoking existing reservations. After a decrease,
    /// no new slots are granted until the active count drops below the new limit.
    synchronized void setLimit(int limit) {
        if (limit == this.limit)
            return;

        if (executor instanceof ThreadPoolExecutor pool) {
            if (limit > pool.getMaximumPoolSize()) {
                pool.setMaximumPoolSize(limit);
                pool.setCorePoolSize(limit);
            } else {
                pool.setCorePoolSize(limit);
                pool.setMaximumPoolSize(limit);
            }
        }

        permits.adjust(limit - this.limit);
        this.limit = limit;
    }

    /// Reserves a slot for an ordinary file, checking for cooperative cancellation
    /// before waiting and after each timeout. If the check throws, no slot is held.
    ///
    /// @throws InterruptedException if interrupted while acquiring a slot
    void acquire(Runnable checkCancellation) throws InterruptedException {
        waitingFiles.incrementAndGet();
        try {
            do {
                checkCancellation.run();
            } while (!permits.tryAcquire(100, TimeUnit.MILLISECONDS));
        } finally {
            waitingFiles.decrementAndGet();
        }
    }

    /// Immediately reserves one spare slot, unless files are waiting for the
    /// scheduler or the platform thread pool. A successful reservation must be released.
    boolean tryAcquireRange() {
        if (waitingFiles.get() != 0)
            return false;
        if (executor instanceof ThreadPoolExecutor pool && !pool.getQueue().isEmpty())
            return false;

        // Unlike the no-argument tryAcquire, a zero timeout respects the fair queue.
        try {
            return permits.tryAcquire(0, TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /// Returns one reservation to the shared pool.
    void release() {
        permits.release();
    }
}
