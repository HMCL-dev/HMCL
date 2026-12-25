// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.jackhuang.hmcl.util.io.UrlResponseInfo;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests HTTP validator helpers used by [FetchTask].
@NotNullByDefault
public final class FetchTaskTest {
    /// Verifies that only valid RFC 9110 strong entity-tags are accepted.
    @Test
    public void strongETagMustBeQuoted() {
        assertFalse(UrlResponseInfo.isStrongETag(null));
        assertFalse(UrlResponseInfo.isStrongETag(""));
        assertFalse(UrlResponseInfo.isStrongETag("   "));
        assertFalse(UrlResponseInfo.isStrongETag("\""));
        assertFalse(UrlResponseInfo.isStrongETag("0x8DF131C92002158"));
        assertFalse(UrlResponseInfo.isStrongETag("W/\"abc\""));
        assertFalse(UrlResponseInfo.isStrongETag("w/\"abc\""));
        assertFalse(UrlResponseInfo.isStrongETag("\"a\"\"b\""));
        assertFalse(UrlResponseInfo.isStrongETag("\"a b\""));
        assertFalse(UrlResponseInfo.isStrongETag("\"a\nb\""));
        assertFalse(UrlResponseInfo.isStrongETag("\"a\u007Fb\""));
        assertFalse(UrlResponseInfo.isStrongETag("\"a\u0100b\""));
        assertTrue(UrlResponseInfo.isStrongETag("\"\""));
        assertTrue(UrlResponseInfo.isStrongETag("\"abc\""));
        assertTrue(UrlResponseInfo.isStrongETag("\"0x8DF131C92002158\""));
        assertTrue(UrlResponseInfo.isStrongETag("\"!~\u0080\u00FF\""));
    }
}
