// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.platform.linux.portal;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Unmodifiable;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HexFormat;
import java.util.Map;

import static org.jackhuang.hmcl.util.platform.linux.portal.DBusWire.*;
import static org.junit.jupiter.api.Assertions.*;

/// Verifies wire layout against fixed byte sequences and mixed portal values.
@NotNullByDefault
class DBusWireTest {
    /// Reads little- and big-endian messages including padding after the signature field.
    @Test
    void byteOrder() throws IOException {
        HexFormat hex = HexFormat.of();
        for (String frame : new String[]{
                "6c020001040000000100000007000000080167000175000078563412",
                "42020001000000040000000100000007080167000175000012345678"
        }) {
            Message message = decode(ByteBuffer.wrap(hex.parseHex(frame)));
            assertEquals(1, message.serial());
            assertEquals(0x12345678, message.arguments("u").uint());
        }
        ByteBuffer empty = encode(RETURN, 1, fields -> fields.field(7, "s", out -> out.string(":1.1")), "", out -> { });
        assertEquals(32, empty.remaining());
        decode(empty).arguments("").end();
    }

    /// Includes padding before an empty array and excludes it from both array lengths.
    @Test
    void filterArrays() throws IOException {
        Encoder out = new Encoder();
        out.array(8, empty -> { });
        out.array(8, filters -> {
            filters.align(8);
            filters.string("A");
            filters.array(8, patterns -> {
                patterns.align(8);
                patterns.uint(0);
                patterns.string("*");
            });
        });
        assertEquals("0000000000000000" + "1a00000000000000" + "0100000041000000"
                + "0a00000000000000" + "00000000010000002a00", HexFormat.of().formatHex(out.toByteArray()));
        Decoder in = new Decoder(ByteBuffer.wrap(out.toByteArray()).order(ByteOrder.LITTLE_ENDIAN));
        in.array(8).end();
        Decoder filters = in.array(8);
        assertEquals("A", filters.string());
        Decoder patterns = filters.array(8);
        assertEquals(0, patterns.uint());
        assertEquals("*", patterns.string());
        patterns.end();
        filters.end();
        in.end();
    }

    /// Ignores complex extra fields before decoding subsequent dictionary entries.
    @Test
    void variants() throws IOException {
        ByteBuffer frame = encode(SIGNAL, 1, fields -> fields.field(42, "i", out -> out.uint(-1)), "a{sv}",
                body -> body.array(8, options -> {
                    options.option("extra", "(ixtda(us))", out -> {
                        out.align(8);
                        out.uint(-1);
                        out.align(8);
                        out.writeBytes(new byte[24]);
                        out.array(8, array -> {
                            array.uint(1);
                            array.string("text/plain");
                        });
                    });
                    options.option("name", "s", out -> out.string("test"));
                    options.flag("modal", true);
                    options.option("number", "u", out -> out.uint(42));
                    options.option("bytes", "ay", out -> out.array(1, bytes -> bytes.writeBytes(new byte[]{65, 0})));
                    options.option("current_filter", "(sa(us))", out -> {
                        out.align(8);
                        out.string("All");
                        out.array(8, empty -> { });
                    });
                    options.option("uris", "as", out -> out.array(4, values -> values.string("file:///tmp")));
                }));
        @Unmodifiable Map<String, Variant> values = decode(frame).arguments("a{sv}").options();
        assertEquals("test", values.get("name").require("s").string());
        assertEquals(1, values.get("modal").require("b").uint());
        assertEquals(42, values.get("number").require("u").uint());
        Decoder bytes = values.get("bytes").require("ay").array(1);
        assertEquals(65, bytes.octet());
        assertEquals(0, bytes.octet());
        bytes.end();
        Decoder filter = values.get("current_filter").require("(sa(us))");
        filter.align(8);
        assertEquals("All", filter.string());
        filter.array(8).end();
        filter.end();
        assertEquals("file:///tmp", values.get("uris").require("as").array(4).string());
    }

    /// Rejects sizes that overflow signed integers and invalid variant signatures.
    @Test
    void invalidFrames() {
        ByteBuffer frame = encode(RETURN, 1, fields -> { }, "v", out -> out.signature("a("));
        assertThrows(IOException.class, () -> decode(frame).arguments("v").variant());
        frame.rewind().putInt(4, -1);
        assertThrows(IOException.class, () -> frameSize(frame));
        assertThrows(IllegalArgumentException.class, () -> encode(CALL, 0, fields -> { }, "", out -> { }));
    }
}
