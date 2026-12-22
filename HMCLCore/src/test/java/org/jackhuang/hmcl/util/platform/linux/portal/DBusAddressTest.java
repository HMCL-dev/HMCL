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

import static org.junit.jupiter.api.Assertions.*;

/// Checks filesystem address selection independently of the host session.
@NotNullByDefault
class DBusAddressTest {
    /// Skips unsupported transports and preserves escaped delimiters within paths.
    @Test
    void filesystemPaths() {
        var bus = UnixDomainSocketAddress.of("/run/user/1000/bus");
        assertEquals(bus, DBusAddress.resolve("unix:path=/run/user/1000/bus", null));
        assertEquals(bus, DBusAddress.resolve("tcp:host=test;unix:abstract=test;unix:path=/run/user/1000/bus,guid=123", null));
        assertEquals(UnixDomainSocketAddress.of("/tmp/my bus,1+"),
                DBusAddress.resolve("unix:guid=123,path=/tmp/my%20bus%2C1+;unix:path=/tmp/other", null));
        assertNull(DBusAddress.resolve("unix:path=%xx", null));
        assertNull(DBusAddress.resolve("unix:path=", null));
    }

    /// Probes the runtime directory only if no address was supplied and ignores relative paths.
    @Test
    void runtimeFallback(@TempDir Path directory) throws IOException {
        assertNull(DBusAddress.resolve("", directory.toString()));
        Path bus = Files.createFile(directory.resolve("bus"));
        assertEquals(UnixDomainSocketAddress.of(bus), DBusAddress.resolve(null, directory.toString()));
        assertEquals(UnixDomainSocketAddress.of(bus), DBusAddress.resolve("", directory.toString()));
        assertNull(DBusAddress.resolve("unix:abstract=bus", directory.toString()));
        assertNull(DBusAddress.resolve(null, "."));
        Path cwd = Path.of("").toAbsolutePath().normalize();
        if (java.util.Objects.equals(cwd.getRoot(), directory.getRoot())) {
            Path relative = cwd.relativize(directory.toAbsolutePath().normalize());
            assertFalse(relative.isAbsolute());
            assertNull(DBusAddress.resolve(null, relative.toString()));
        }
    }
}
