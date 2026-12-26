// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.platform.linux.portal;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

import static java.nio.charset.StandardCharsets.UTF_8;

/// Encodes and reads the subset of D-Bus used by the file chooser.
@NotNullByDefault
final class DBusWire {
    /// Method invocation.
    static final int CALL = 1;
    /// Successful method reply.
    static final int RETURN = 2;
    /// Failed method reply.
    static final int ERROR = 3;
    /// Asynchronous notification.
    static final int SIGNAL = 4;
    /// Local allocation limit for incoming frames, including the header.
    private static final int MAX_FRAME = 16 * 1024 * 1024;

    /// Prevents instantiation.
    private DBusWire() {
    }

    /// Returns the size of a frame from its first 16 bytes, setting the buffer byte order.
    /// The buffer position is unchanged.
    static int frameSize(ByteBuffer prefix) throws IOException {
        prefix.order(switch (prefix.get(0)) {
            case 'l' -> ByteOrder.LITTLE_ENDIAN;
            case 'B' -> ByteOrder.BIG_ENDIAN;
            default -> throw new IOException("Invalid D-Bus byte order");
        });
        long header = 16 + Integer.toUnsignedLong(prefix.getInt(12));
        long size = ((header + 7) & ~7L) + Integer.toUnsignedLong(prefix.getInt(4));
        if (prefix.get(3) != 1 || prefix.getInt(8) == 0 || size > MAX_FRAME)
            throw new IOException("Invalid or oversized D-Bus frame");
        return (int) size;
    }

    /// Builds one little-endian frame. The header callback writes fields after the body signature.
    static ByteBuffer encode(int type, int serial, Consumer<Encoder> headers, String signature, Consumer<Encoder> body) {
        if (serial == 0)
            throw new IllegalArgumentException("Zero D-Bus serial");
        Encoder out = new Encoder();
        out.write('l');
        out.write(type);
        out.write(0);
        out.write(1);
        out.uint(0);
        out.uint(serial);
        out.array(8, fields -> {
            if (!signature.isEmpty())
                fields.field(8, "g", value -> value.signature(signature));
            headers.accept(fields);
        });
        out.align(8);
        int start = out.size();
        body.accept(out);
        out.patch(4, out.size() - start);
        return ByteBuffer.wrap(out.toByteArray());
    }

    /// Reads a complete frame starting at offset zero. The returned readers share its storage.
    static Message decode(ByteBuffer frame) throws IOException {
        if (frame.remaining() < 16 || frameSize(frame) != frame.remaining())
            throw new IOException("Invalid D-Bus message size");
        int type = frame.get(1);
        int serial = frame.getInt(8);
        Decoder in = new Decoder(frame.position(12));
        Decoder fields = in.array(8);
        Map<Integer, Variant> headers = new HashMap<>();
        while (fields.hasRemaining()) {
            fields.align(8);
            int code = fields.octet();
            if (headers.put(code, fields.variant()) != null)
                throw new IOException("Duplicate D-Bus header");
        }
        in.align(8);
        return new Message(type, serial, Map.copyOf(headers), in);
    }

    /// A received frame with single-pass readers.
    ///
    /// @param type message type code
    /// @param serial sender's serial number
    /// @param headers fields indexed by their wire codes
    /// @param body reader positioned at the first argument
    @NotNullByDefault
    record Message(int type, int serial, @Unmodifiable Map<Integer, Variant> headers, Decoder body) {
        /// Reads a text field once, returning the empty string for an absent field.
        String text(int code, String signature) throws IOException {
            @Nullable Variant field = headers.get(code);
            if (field == null)
                return "";
            Decoder value = field.require(signature);
            return signature.equals("g") ? value.signature() : value.string();
        }

        /// Returns the body reader after checking its declared signature.
        Decoder arguments(String expected) throws IOException {
            if (!expected.equals(text(8, "g")))
                throw new IOException("Unexpected D-Bus body signature, expected " + expected);
            return body;
        }
    }

    /// A variant whose contents can be ignored without decoding its elements.
    ///
    /// @param signature signature of the contained value
    /// @param value bounded reader sharing the enclosing frame
    @NotNullByDefault
    record Variant(String signature, Decoder value) {
        /// Returns the reader if the signature matches, otherwise throws an I/O error.
        Decoder require(String expected) throws IOException {
            if (!signature.equals(expected))
                throw new IOException("Expected " + expected + ", received " + signature);
            return value;
        }
    }

    /// Writes values with alignment relative to the start of the message.
    @NotNullByDefault
    static final class Encoder extends ByteArrayOutputStream {
        /// Pads to the next multiple of the given power of two.
        void align(int boundary) {
            while ((count & (boundary - 1)) != 0)
                write(0);
        }

        /// Replaces a reserved 32-bit length.
        private void patch(int offset, int length) {
            ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN).putInt(offset, length);
        }

        /// Writes a UINT32 using all bits of the argument.
        void uint(int value) {
            align(4);
            write(value);
            write(value >>> 8);
            write(value >>> 16);
            write(value >>> 24);
        }

        /// Writes a STRING or OBJECT_PATH.
        void string(String value) {
            if (value.indexOf('\0') >= 0)
                throw new IllegalArgumentException("Embedded NUL in D-Bus string");
            byte @Unmodifiable [] bytes = value.getBytes(UTF_8);
            uint(bytes.length);
            writeBytes(bytes);
            write(0);
        }

        /// Writes a trusted ASCII type signature.
        void signature(String signature) {
            write(signature.length());
            writeBytes(signature.getBytes(UTF_8));
            write(0);
        }

        /// Writes an array, excluding alignment before the first element from its byte length.
        void array(int alignment, Consumer<Encoder> elements) {
            uint(0);
            int offset = count - 4;
            align(alignment);
            int start = count;
            elements.accept(this);
            patch(offset, count - start);
        }

        /// Appends an aligned header field.
        void field(int code, String signature, Consumer<Encoder> value) {
            align(8);
            write(code);
            signature(signature);
            value.accept(this);
        }

        /// Appends one string-to-variant dictionary entry.
        void option(String name, String signature, Consumer<Encoder> value) {
            align(8);
            string(name);
            signature(signature);
            value.accept(this);
        }

        /// Appends a boolean dictionary entry.
        void flag(String name, boolean value) {
            option(name, "b", out -> out.uint(value ? 1 : 0));
        }
    }

    /// Reads values within a frame or container, retaining absolute offsets for alignment.
    @NotNullByDefault
    static final class Decoder {
        /// Cursor and bounds of this reader.
        private final ByteBuffer buffer;

        /// Takes ownership of the buffer's position.
        Decoder(ByteBuffer buffer) {
            this.buffer = buffer;
        }

        /// Returns whether any bytes remain.
        boolean hasRemaining() {
            return buffer.hasRemaining();
        }

        /// Rejects trailing data after the last expected value.
        void end() throws IOException {
            if (hasRemaining())
                throw new IOException("Trailing D-Bus data");
        }

        /// Advances by the specified byte count and returns the previous offset.
        private int take(int length) throws IOException {
            if (length < 0 || length > buffer.remaining())
                throw new IOException("Truncated D-Bus value");
            int start = buffer.position();
            buffer.position(start + length);
            return start;
        }

        /// Skips padding to the next multiple of the given power of two.
        void align(int boundary) throws IOException {
            take(-buffer.position() & (boundary - 1));
        }

        /// Reads an unsigned byte.
        int octet() throws IOException {
            return Byte.toUnsignedInt(buffer.get(take(1)));
        }

        /// Reads a UINT32, preserving its bit pattern.
        int uint() throws IOException {
            align(4);
            return buffer.getInt(take(4));
        }

        /// Reads a UTF-8 string or object path.
        String string() throws IOException {
            return text(uint());
        }

        /// Reads a length-prefixed signature.
        String signature() throws IOException {
            return text(octet());
        }

        /// Reads the specified number of UTF-8 bytes and checks the terminator.
        private String text(int length) throws IOException {
            int start = take(length);
            String text = UTF_8.newDecoder().decode(buffer.slice(start, length)).toString();
            if (octet() != 0 || text.indexOf('\0') >= 0)
                throw new IOException("Invalid D-Bus string");
            return text;
        }

        /// Returns a reader over the consumed interval starting at the given offset.
        private Decoder view(int start) {
            return new Decoder(buffer.duplicate().order(buffer.order()).limit(buffer.position()).position(start));
        }

        /// Advances past an array, including initial padding even for an empty array.
        Decoder array(int alignment) throws IOException {
            int length = uint();
            align(alignment);
            return view(take(length));
        }

        /// Reads a dictionary, leaving the values available for selective decoding.
        @Unmodifiable Map<String, Variant> options() throws IOException {
            Map<String, Variant> result = new HashMap<>();
            Decoder entries = array(8);
            while (entries.hasRemaining()) {
                entries.align(8);
                if (result.put(entries.string(), entries.variant()) != null)
                    throw new IOException("Duplicate D-Bus dictionary key");
            }
            return Map.copyOf(result);
        }

        /// Reads the variant signature and bounds the contained value.
        Variant variant() throws IOException {
            String signature = signature();
            int start = buffer.position();
            if (skip(signature, 0, 0, true) != signature.length())
                throw new IOException("Invalid D-Bus variant signature");
            return new Variant(signature, view(start));
        }

        /// Returns a wire type's alignment in bytes.
        private static int alignment(char type) throws IOException {
            return switch (type) {
                case 'y', 'g', 'v' -> 1;
                case 'n', 'q' -> 2;
                case 'b', 'i', 'u', 'h', 's', 'o', 'a' -> 4;
                case 'x', 't', 'd', '(', '{' -> 8;
                default -> throw new IOException("Invalid D-Bus type");
            };
        }

        /// Advances over one complete type and optionally its payload. Arrays can be
        /// skipped by byte length, but their element signature still has to be parsed.
        private int skip(String types, int index, int depth, boolean consume) throws IOException {
            if (depth > 64 || index >= types.length())
                throw new IOException("Invalid D-Bus signature");
            char type = types.charAt(index++);
            int boundary = alignment(type);
            if (consume)
                align(boundary);
            if (type == 'a') {
                int end = skip(types, index, depth + 1, false);
                if (consume)
                    array(alignment(types.charAt(index)));
                return end;
            }
            if (type == '(' || type == '{') {
                char terminator = type == '(' ? ')' : '}';
                do {
                    index = skip(types, index, depth + 1, consume);
                } while (index < types.length() && types.charAt(index) != terminator);
                if (index >= types.length())
                    throw new IOException("Unterminated D-Bus struct");
                return index + 1;
            }
            if (consume) {
                switch (type) {
                    case 'v' -> {
                        String nested = signature();
                        if (skip(nested, 0, depth + 1, true) != nested.length())
                            throw new IOException("Invalid nested variant");
                    }
                    case 'g', 's', 'o' -> {
                        take(type == 'g' ? octet() : uint());
                        if (octet() != 0)
                            throw new IOException("Missing D-Bus terminator");
                    }
                    default -> take(boundary);
                }
            }
            return index;
        }
    }
}
