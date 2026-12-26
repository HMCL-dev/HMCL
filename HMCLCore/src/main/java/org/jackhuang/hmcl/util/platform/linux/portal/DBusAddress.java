// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.platform.linux.portal;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.net.URLDecoder;
import java.net.UnixDomainSocketAddress;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;

/// Resolves session bus addresses supported by Java Unix domain sockets.
@NotNullByDefault
final class DBusAddress {
    /// Prevents instantiation.
    private DBusAddress() {
    }

    /// Returns all usable filesystem addresses in declaration order.
    /// Only an absent or empty address permits probing the runtime directory.
    static @Unmodifiable List<UnixDomainSocketAddress> resolve(@Nullable String address, @Nullable String runtimeDirectory) {
        if (address == null || address.isEmpty()) {
            if (runtimeDirectory != null && !runtimeDirectory.isEmpty()) {
                try {
                    Path dir = Path.of(runtimeDirectory);
                    if (dir.isAbsolute()) {
                        Path bus = dir.resolve("bus");
                        if (Files.exists(bus))
                            return List.of(UnixDomainSocketAddress.of(bus));
                    }
                } catch (InvalidPathException ignored) {
                    return List.of();
                }
            }
            return List.of();
        }

        List<UnixDomainSocketAddress> candidates = new ArrayList<>();
        for (String entry : address.split(";")) {
            if (!entry.startsWith("unix:"))
                continue;
            for (String option : entry.substring(5).split(",")) {
                if (option.startsWith("path=") && option.length() > 5) {
                    try {
                        // D-Bus leaves literal plus signs unchanged.
                        candidates.add(UnixDomainSocketAddress.of(URLDecoder.decode(option.substring(5).replace("+", "%2B"), UTF_8)));
                    } catch (IllegalArgumentException ignored) {
                        // Skip entries with malformed path encodings and keep checking later addresses.
                    }
                    break;
                }
            }
        }
        return List.copyOf(candidates);
    }
}
