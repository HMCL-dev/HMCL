// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.platform.linux.portal;

import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.UnixDomainSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/// Checks filesystem address selection independently of the host session.
@NotNullByDefault
class DBusAddressTest {
    /// Skips unsupported or malformed transports and preserves all valid filesystem paths in order.
    @Test
    void filesystemPaths() {
        var bus = UnixDomainSocketAddress.of("/run/user/1000/bus");
        assertEquals(List.of(bus), DBusAddress.resolve("unix:path=/run/user/1000/bus", null));
        assertEquals(List.of(bus),
                DBusAddress.resolve("tcp:host=test;unix:abstract=test;unix:path=/run/user/1000/bus,guid=123", null));
        assertEquals(List.of(UnixDomainSocketAddress.of("/tmp/my bus,1+"), UnixDomainSocketAddress.of("/tmp/other")),
                DBusAddress.resolve("unix:guid=123,path=/tmp/my%20bus%2C1+;unix:path=/tmp/other", null));
        assertEquals(List.of(bus), DBusAddress.resolve("unix:path=%xx;unix:path=/run/user/1000/bus", null));
        assertEquals(List.of(), DBusAddress.resolve("unix:path=%xx", null));
        assertEquals(List.of(), DBusAddress.resolve("unix:path=", null));
    }

    /// Probes the runtime directory only if no address was supplied and ignores relative paths.
    @Test
    void runtimeFallback(@TempDir Path directory) throws IOException {
        assertEquals(List.of(), DBusAddress.resolve("", directory.toString()));
        Path bus = Files.createFile(directory.resolve("bus"));
        assertEquals(List.of(UnixDomainSocketAddress.of(bus)), DBusAddress.resolve(null, directory.toString()));
        assertEquals(List.of(UnixDomainSocketAddress.of(bus)), DBusAddress.resolve("", directory.toString()));
        assertEquals(List.of(), DBusAddress.resolve("unix:abstract=bus", directory.toString()));
        assertEquals(List.of(), DBusAddress.resolve(null, "."));
        Path cwd = Path.of("").toAbsolutePath().normalize();
        if (java.util.Objects.equals(cwd.getRoot(), directory.getRoot())) {
            Path relative = cwd.relativize(directory.toAbsolutePath().normalize());
            assertFalse(relative.isAbsolute());
            assertEquals(List.of(), DBusAddress.resolve(null, relative.toString()));
        }
    }
}
