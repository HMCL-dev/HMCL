// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.main;

import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests for the input validation of [DownloadSettingsPage].
@NotNullByDefault
final class DownloadSettingsPageTest {

    /// Accepts download thread counts within the range of the slider.
    @ParameterizedTest
    @ValueSource(strings = {"1", "64", "256"})
    void acceptsDownloadThreadsWithinSliderRange(String input) {
        assertTrue(DownloadSettingsPage.createDownloadThreadsConverter().asPredicate().test(input));
    }

    /// Rejects download thread counts outside the range of the slider.
    @ParameterizedTest
    @ValueSource(strings = {"-1", "0", "257", "999999999"})
    void rejectsDownloadThreadsOutsideSliderRange(String input) {
        assertFalse(DownloadSettingsPage.createDownloadThreadsConverter().asPredicate().test(input));
    }
}
