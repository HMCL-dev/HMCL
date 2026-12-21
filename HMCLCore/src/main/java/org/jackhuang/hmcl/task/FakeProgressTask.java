// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BooleanSupplier;

/// Runs the source task, then reports estimated progress until the completion condition is met.
@NotNullByDefault
final class FakeProgressTask<T extends @Nullable Object> extends Task<T> {
    /// Upper bound of the estimate while waiting for completion.
    private static final double MAX_ESTIMATED_PROGRESS = 0.98D;

    /// Task whose result is returned when the wait finishes.
    private final Task<T> source;

    /// Signals when to report full progress and return.
    private final BooleanSupplier done;

    /// Larger values make the progress estimate rise more slowly.
    private final double scale;

    /// Wraps the source with a progress estimate for the subsequent wait.
    FakeProgressTask(Task<T> source, BooleanSupplier done, double scale) {
        if (!(scale > 0.0D && Double.isFinite(scale)))
            throw new IllegalArgumentException("Invalid fake progress scale: " + scale);
        this.source = Objects.requireNonNull(source);
        this.done = Objects.requireNonNull(done);
        this.scale = scale;
    }

    /// Runs the source before waiting for the completion signal.
    @Override
    public @Unmodifiable List<Task<?>> getDependents() {
        return List.of(source);
    }

    /// Reports completion and forwards the source result once the wait ends.
    @Override
    public void execute() throws InterruptedException {
        if (!done.getAsBoolean()) {
            updateProgress(0.0D);
            long start = System.nanoTime();
            while (!done.getAsBoolean()) {
                if (isCancelled()) throw new CancellationException();
                double elapsedSeconds = (System.nanoTime() - start) / 1_000_000_000.0;
                double scaledTime = elapsedSeconds * MAX_ESTIMATED_PROGRESS;
                updateProgress(MAX_ESTIMATED_PROGRESS * scaledTime / (scale + scaledTime));
                ProgressDelay.await();
            }
        }
        updateProgress(1.0D);
        setResult(source.getResult());
    }

    /// One interruptible interval between progress updates.
    @NotNullByDefault
    private static final class ProgressDelay implements ForkJoinPool.ManagedBlocker {
        /// Whether this interval has elapsed.
        private boolean elapsed;

        /// Allows a fork/join worker to be compensated while waiting for the next update.
        static void await() throws InterruptedException {
            var delay = new ProgressDelay();
            try {
                ForkJoinPool.managedBlock(delay);
            } catch (RejectedExecutionException ignored) {
                // A pool at its thread limit can still poll an external completion signal.
                delay.block();
            }
        }

        /// {@inheritDoc}
        @Override
        public boolean isReleasable() {
            return elapsed;
        }

        /// {@inheritDoc}
        @Override
        public boolean block() throws InterruptedException {
            Thread.sleep(1000);
            elapsed = true;
            return true;
        }
    }
}
