// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.platform.linux.portal;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.net.URLDecoder;
import java.net.UnixDomainSocketAddress;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;

import static java.nio.charset.StandardCharsets.UTF_8;

/// Resolves session bus addresses supported by Java Unix domain sockets.
@NotNullByDefault
final class DBusAddress {
    /// Prevents instantiation.
    private DBusAddress() {
    }

    /// Returns the first usable filesystem address, or null if none is available.
    /// Only an absent or empty address permits probing the runtime directory.
    static @Nullable UnixDomainSocketAddress resolve(@Nullable String address, @Nullable String runtimeDirectory) {
        if (address == null || address.isEmpty()) {
            if (runtimeDirectory != null && !runtimeDirectory.isEmpty()) {
                try {
                    Path dir = Path.of(runtimeDirectory);
                    if (dir.isAbsolute()) {
                        Path bus = dir.resolve("bus");
                        if (Files.exists(bus))
                            return UnixDomainSocketAddress.of(bus);
                    }
                } catch (InvalidPathException ignored) {
                    return null;
                }
            }
            return null;
        }

        for (String entry : address.split(";")) {
            if (!entry.startsWith("unix:"))
                continue;
            for (String option : entry.substring(5).split(",")) {
                if (option.startsWith("path=") && option.length() > 5) {
                    try {
                        // D-Bus leaves literal plus signs unchanged.
                        return UnixDomainSocketAddress.of(URLDecoder.decode(option.substring(5).replace("+", "%2B"), UTF_8));
                    } catch (IllegalArgumentException ignored) {
                        break;
                    }
                }
            }
        }
        return null;
    }
}
