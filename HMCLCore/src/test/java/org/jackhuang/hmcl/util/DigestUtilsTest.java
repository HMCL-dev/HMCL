// SPDX-FileCopyrightText: Copyright (C) 2027 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util;

import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.CancellationException;

import static org.junit.jupiter.api.Assertions.assertThrows;

/// Verifies cancellation during file digest computation.
@NotNullByDefault
class DigestUtilsTest {
    /// A pending cancellation takes precedence over a failure to open the file.
    @Test
    void cancelsBeforeOpeningFile(@TempDir Path directory) {
        Path missing = directory.resolve("missing");
        assertThrows(CancellationException.class, () -> DigestUtils.digestToString("SHA-512", missing, () -> {
            throw new CancellationException();
        }));
    }
}
