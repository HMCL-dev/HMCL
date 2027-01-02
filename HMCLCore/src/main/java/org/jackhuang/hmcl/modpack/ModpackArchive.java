// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.modpack;

import org.jackhuang.hmcl.util.function.ExceptionalBiConsumer;
import org.jackhuang.hmcl.util.io.Zipper;
import org.jetbrains.annotations.NotNullByDefault;

import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/// Writes modpack archives to temporary files beside their destinations.
@NotNullByDefault
public final class ModpackArchive {
    /// Prevents instantiation.
    private ModpackArchive() {
    }

    /// Replaces the destination after the writer returns, the ZIP closes, and cancellation is checked.
    /// If the file system does not support an atomic move, a non-atomic replacement is attempted.
    /// A failure before the move leaves the destination intact. If cleanup of the temporary file
    /// also fails, its exception is suppressed on the original failure.
    ///
    /// @param cancelled returns whether cancellation has been requested
    /// @param target the destination archive in an existing directory
    /// @param writer writes entries to the supplied ZIP without closing it. The predicate identifies
    ///               the temporary and destination paths by normalized absolute path. The writer
    ///               must exclude both paths when traversing the input tree.
    /// @throws CancellationException if cancellation is detected after closing the ZIP
    /// @throws Exception if creating, writing, closing, or moving the archive fails
    public static void write(BooleanSupplier cancelled, Path target,
                             ExceptionalBiConsumer<Zipper, Predicate<Path>, ?> writer) throws Exception {
        Path destination = target.toAbsolutePath().normalize();
        Path staged = Files.createTempFile(destination.getParent(), ".hmcl-export-", ".tmp");
        try {
            try (Zipper zip = new Zipper(staged)) {
                writer.accept(zip, path -> {
                    Path input = path.toAbsolutePath().normalize();
                    return input.equals(staged) || input.equals(destination);
                });
            }
            if (cancelled.getAsBoolean())
                throw new CancellationException();
            try {
                Files.move(staged, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(staged, destination, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Throwable failure) {
            try {
                Files.deleteIfExists(staged);
            } catch (Exception cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }
}
