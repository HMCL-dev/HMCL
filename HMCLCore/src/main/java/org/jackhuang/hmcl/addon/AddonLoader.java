// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon;

import org.jackhuang.hmcl.util.StringUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

/// A loader name reported by an addon repository and its recognized type.
///
/// @param name the original loader name
/// @param type the associated type, or `null` if the name is unrecognized
@NotNullByDefault
public record AddonLoader(String name, @Nullable AddonLoaderType type) {

    /// Tests whether a repository tag is a possible loader name.
    /// Accepts nonblank strings of ASCII letters, spaces, hyphens and underscores,
    /// excluding `client` and `server` regardless of case. A match need not be a known loader.
    ///
    /// @param str the tag to test, or `null` for no tag
    /// @return `false` for a missing or rejected tag, otherwise `true`
    public static boolean mightBeLoader(@Nullable String str) {
        if (str == null || str.isBlank()
                || !StringUtils.isASCII(str)
                || "client".equalsIgnoreCase(str) || "server".equalsIgnoreCase(str))
            return false;
        int l = str.length();
        for (int i = 0; i < l; i++) {
            char c = str.charAt(i);
            if (c != '-' && c != ' ' && c != '_' && !StringUtils.isAlphabetic(c)) return false;
        }
        return true;
    }

    /// Resolves a repository name with [AddonLoaderType#of(String)] while preserving its spelling.
    ///
    /// @return a loader with the supplied name and a `null` type if the name is unknown
    public static AddonLoader of(String name) {
        return new AddonLoader(name, AddonLoaderType.of(name));
    }
}
