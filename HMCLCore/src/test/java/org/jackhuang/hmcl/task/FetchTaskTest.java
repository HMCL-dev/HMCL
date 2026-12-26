// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests HTTP validator helpers in [FetchTask].
@NotNullByDefault
public final class FetchTaskTest {
    /// Verifies that only valid RFC 9110 strong entity-tags are accepted.
    @Test
    public void strongETagMustBeQuoted() {
        assertFalse(FetchTask.isStrongETag(null));
        assertFalse(FetchTask.isStrongETag(""));
        assertFalse(FetchTask.isStrongETag("   "));
        assertFalse(FetchTask.isStrongETag("\""));
        assertFalse(FetchTask.isStrongETag("0x8DF131C92002158"));
        assertFalse(FetchTask.isStrongETag("W/\"abc\""));
        assertFalse(FetchTask.isStrongETag("w/\"abc\""));
        assertFalse(FetchTask.isStrongETag("\"a\"\"b\""));
        assertFalse(FetchTask.isStrongETag("\"a b\""));
        assertFalse(FetchTask.isStrongETag("\"a\nb\""));
        assertFalse(FetchTask.isStrongETag("\"a\u007Fb\""));
        assertFalse(FetchTask.isStrongETag("\"a\u0100b\""));
        assertTrue(FetchTask.isStrongETag("\"\""));
        assertTrue(FetchTask.isStrongETag("\"abc\""));
        assertTrue(FetchTask.isStrongETag("\"0x8DF131C92002158\""));
        assertTrue(FetchTask.isStrongETag("\"!~\u0080\u00FF\""));
    }
}
