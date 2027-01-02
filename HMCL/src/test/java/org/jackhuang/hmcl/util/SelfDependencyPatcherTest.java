// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util;

import org.jackhuang.hmcl.util.SelfDependencyPatcher.DependencyDescriptor;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Unmodifiable;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Objects;

import static org.jackhuang.hmcl.util.SelfDependencyPatcher.DependencyDescriptor.readDependencies;
import static org.junit.jupiter.api.Assertions.*;

/// Checks when the launcher falls back to PureFX in the bundled dependency manifest.
@NotNullByDefault
final class SelfDependencyPatcherTest {
    /// An unlisted platform can use PureFX starting at its minimum Java version.
    @Test
    void fallsBackOnlyOnCompatibleJavaVersions() {
        assertNull(readDependencies("unknown", 24));
        @Unmodifiable List<DependencyDescriptor> pureFX = Objects.requireNonNull(readDependencies("purefx", 25));
        assertEquals(pureFX, readDependencies("unknown", 25));
        assertEquals(pureFX, readDependencies("unknown", 26));
    }

    /// A compatible platform entry takes precedence even when PureFX has a higher version key.
    @Test
    void prefersPlatformModules() {
        @Unmodifiable List<DependencyDescriptor> platform = Objects.requireNonNull(readDependencies("linux-arm32", 17));
        assertEquals(platform, readDependencies("linux-arm32", 25));
    }
}
