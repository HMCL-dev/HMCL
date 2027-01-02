// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.io;

import org.jackhuang.hmcl.download.ArtifactMalformedException;
import org.jackhuang.hmcl.util.DigestUtils;

import java.io.IOException;
import java.nio.file.Path;

/// Reports a mismatch between an expected checksum and the computed digest.
public final class ChecksumMismatchException extends ArtifactMalformedException {

    /// Name of the digest algorithm used for verification.
    private final String algorithm;
    /// Checksum supplied for comparison.
    private final String expectedChecksum;
    /// Digest computed from the file contents.
    private final String actualChecksum;

    /// Creates an exception identifying the algorithm and both checksums.
    public ChecksumMismatchException(String algorithm, String expectedChecksum, String actualChecksum) {
        super("Incorrect checksum (" + algorithm + "), expected: " + expectedChecksum + ", actual: " + actualChecksum);
        this.algorithm = algorithm;
        this.expectedChecksum = expectedChecksum;
        this.actualChecksum = actualChecksum;
    }

    /// Returns the digest algorithm used for verification.
    public String getAlgorithm() {
        return algorithm;
    }

    /// Returns the expected checksum as supplied by the caller.
    public String getExpectedChecksum() {
        return expectedChecksum;
    }

    /// Returns the checksum computed from the file.
    public String getActualChecksum() {
        return actualChecksum;
    }

    /// Verifies a file against a hexadecimal checksum without regard to case.
    ///
    /// @throws IllegalArgumentException if the digest algorithm is unavailable
    /// @throws ChecksumMismatchException if the computed checksum differs from the expected one
    /// @throws IOException if the file cannot be read
    public static void verifyChecksum(Path file, String algorithm, String expectedChecksum) throws IOException {
        verifyChecksum(file, algorithm, expectedChecksum, () -> {});
    }

    /// Verifies a hexadecimal checksum without regard to case, checking for
    /// cancellation between reads of the file.
    ///
    /// @throws IllegalArgumentException if the digest algorithm is unavailable
    /// @throws java.util.concurrent.CancellationException if the check signals cancellation
    /// @throws ChecksumMismatchException if the computed checksum differs from the expected one
    /// @throws IOException if the file cannot be read
    public static void verifyChecksum(Path file, String algorithm, String expectedChecksum,
                                      Runnable checkCancellation) throws IOException {
        String checksum = DigestUtils.digestToString(algorithm, file, checkCancellation);
        if (!checksum.equalsIgnoreCase(expectedChecksum))
            throw new ChecksumMismatchException(algorithm, expectedChecksum, checksum);
    }
}
