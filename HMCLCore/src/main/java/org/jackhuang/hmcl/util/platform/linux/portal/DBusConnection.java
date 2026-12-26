// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.platform.linux.portal;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.jackhuang.hmcl.util.platform.linux.portal.DBusWire.*;

/// A single-threaded session bus connection. Another thread may close it to cancel I/O.
@NotNullByDefault
final class DBusConnection implements AutoCloseable {
    /// Bus daemon destination and interface.
    static final String BUS = "org.freedesktop.DBus";
    /// Maximum number of signals retained while awaiting method replies.
    private static final int MAX_PENDING_SIGNALS = 16;
    /// Transport for this request.
    private final SocketChannel socket;
    /// Waits for nonblocking I/O or cancellation.
    private final Selector selector;
    /// Absolute setup deadline in nanoseconds, valid while [#hasDeadline] is true.
    private long deadline;
    /// Whether [#deadline] bounds the current operation.
    private boolean hasDeadline;
    /// Serial of the last call, initially zero.
    private int serial;
    /// Signals in arrival order, including responses received before the request handle.
    private final Deque<Message> pendingSignals = new ArrayDeque<>();

    /// Allocates an unconnected socket bounded by the given `System.nanoTime()` setup deadline.
    private DBusConnection(long deadlineNanos) throws IOException {
        deadline = deadlineNanos;
        hasDeadline = true;
        socket = SocketChannel.open(StandardProtocolFamily.UNIX);
        try {
            socket.configureBlocking(false);
            selector = Selector.open();
        } catch (Throwable ex) {
            socket.close();
            throw ex;
        }
    }

    /// Creates an unconnected connection sharing the given `System.nanoTime()` setup deadline.
    static DBusConnection withDeadline(long deadlineNanos) throws IOException {
        return new DBusConnection(deadlineNanos);
    }

    /// Returns the decimal Linux UID used for EXTERNAL authentication, or null if `/proc/self` is unreadable.
    static @Nullable String tryUid() {
        try {
            return Integer.toUnsignedString((int) Files.getAttribute(Path.of("/proc/self"), "unix:uid"));
        } catch (IOException | UnsupportedOperationException ex) {
            try {
                return parseUidFromStatus(Files.readAllLines(Path.of("/proc/self/status")));
            } catch (IOException ignore) {
                return null;
            }
        }
    }

    /// Extracts the effective UID from `/proc/self/status` lines, falling back to the real UID.
    static @Nullable String parseUidFromStatus(Iterable<String> lines) {
        for (String line : lines) {
            if (line.startsWith("Uid:")) {
                String @Unmodifiable [] fields = line.substring(4).trim().split("\\s+");
                if (fields.length >= 2 && !fields[1].isEmpty())
                    return fields[1];
                if (fields.length >= 1 && !fields[0].isEmpty())
                    return fields[0];
                return null;
            }
        }
        return null;
    }

    /// Connects, authenticates and registers with the session bus.
    void connect(UnixDomainSocketAddress address, @Nullable String uid) throws IOException {
        if (!socket.connect(address)) {
            while (!socket.finishConnect())
                await(SelectionKey.OP_CONNECT);
        }
        String response;
        if (uid != null && !uid.isEmpty()) {
            response = authenticateExternal("\0AUTH EXTERNAL " + HexFormat.of().formatHex(uid.getBytes(US_ASCII)) + "\r\n");
            if (allowsExternal(response))
                response = authenticateExternal("AUTH EXTERNAL\r\n");
        } else {
            response = authenticateExternal("\0AUTH EXTERNAL\r\n");
        }
        if (!response.startsWith("OK "))
            throw new IOException("D-Bus EXTERNAL authentication failed: " + response);
        send("BEGIN\r\n");
        Decoder reply = busCall("Hello", "", out -> { }).arguments("s");
        String name = reply.string();
        reply.end();
        if (!name.matches(":[A-Za-z0-9_-]+(?:\\.[A-Za-z0-9_-]+)+"))
            throw new IOException("Invalid D-Bus unique name");
    }

    /// Sends one EXTERNAL authentication command and answers an optional DATA challenge.
    private String authenticateExternal(String command) throws IOException {
        send(command);
        String response = line();
        if (response.equals("DATA") || response.startsWith("DATA ")) {
            send("DATA\r\n");
            response = line();
        }
        return response;
    }

    /// Returns whether a rejection permits retrying EXTERNAL with an empty authorization identity.
    private static boolean allowsExternal(String response) {
        if (response.equals("REJECTED"))
            return true;
        if (!response.startsWith("REJECTED "))
            return false;
        for (String mechanism : response.substring(9).trim().split("\\s+")) {
            if (mechanism.equals("EXTERNAL"))
                return true;
        }
        return false;
    }

    /// Sends a complete ASCII authentication line.
    private void send(String line) throws IOException {
        transfer(ByteBuffer.wrap(line.getBytes(US_ASCII)), true);
    }

    /// Reads through CRLF without consuming any bytes of the next message.
    private String line() throws IOException {
        StringBuilder text = new StringBuilder();
        ByteBuffer one = ByteBuffer.allocate(1);
        while (text.length() < 4096) {
            transfer(one.clear(), false);
            char c = (char) (one.get(0) & 0xff);
            if (c == '\n' && !text.isEmpty() && text.charAt(text.length() - 1) == '\r')
                return text.substring(0, text.length() - 1);
            text.append(c);
        }
        throw new IOException("D-Bus authentication line too long");
    }

    /// Calls the bus daemon on its standard object path.
    Message busCall(String member, String signature, Consumer<Encoder> body) throws IOException {
        return call(BUS, "/org/freedesktop/DBus", BUS, member, signature, body);
    }

    /// Sends a method call and queues intervening signals for [#waitForSignal()].
    /// A matching error reply or a full signal queue ends the call with an I/O error.
    Message call(String destination, String path, String iface, String member,
                 String signature, Consumer<Encoder> body) throws IOException {
        ByteBuffer frame = encode(CALL, ++serial, headers -> {
            headers.field(1, "o", out -> out.string(path));
            headers.field(2, "s", out -> out.string(iface));
            headers.field(3, "s", out -> out.string(member));
            headers.field(6, "s", out -> out.string(destination));
        }, signature, body);
        transfer(frame, true);
        while (true) {
            Message reply = read();
            if (reply.type() == SIGNAL) {
                if (pendingSignals.size() >= MAX_PENDING_SIGNALS)
                    throw new IOException("Too many pending D-Bus signals");
                pendingSignals.addLast(reply);
                continue;
            }
            if (reply.type() != RETURN && reply.type() != ERROR)
                continue;
            @Nullable Variant number = reply.headers().get(5);
            if (number == null || number.require("u").uint() != serial)
                continue;
            if (reply.type() == ERROR)
                throw new IOException(formatError(member, reply));
            return reply;
        }
    }

    /// Builds an error description from the error name header and optional string body.
    private static String formatError(String member, Message reply) throws IOException {
        String errorName = reply.text(4, "s");
        String signature = reply.text(8, "g");
        if (signature.startsWith("s")) {
            try {
                String detail = reply.body().string();
                if (!detail.isEmpty())
                    return member + " failed with " + errorName + ": " + detail;
            } catch (IOException ignore) {
                // Keep the error name when the optional detail string cannot be decoded.
            }
        }
        return member + " failed with " + errorName;
    }

    /// Removes the setup deadline and returns the oldest queued signal, waiting if necessary.
    Message waitForSignal() throws IOException {
        hasDeadline = false;
        if (!pendingSignals.isEmpty())
            return pendingSignals.removeFirst();
        Message message;
        do {
            message = read();
        } while (message.type() != SIGNAL);
        return message;
    }

    /// Reads exactly one frame, including any padding before an empty body.
    private Message read() throws IOException {
        ByteBuffer prefix = ByteBuffer.allocate(16);
        transfer(prefix, false);
        ByteBuffer frame = ByteBuffer.allocate(frameSize(prefix));
        frame.put(prefix.flip());
        transfer(frame, false);
        return decode(frame.flip());
    }

    /// Fills or drains the buffer, checking the deadline even on a continuously busy socket.
    private void transfer(ByteBuffer data, boolean write) throws IOException {
        while (data.hasRemaining()) {
            remainingMillis();
            int count = write ? socket.write(data) : socket.read(data);
            if (count < 0)
                throw new EOFException("D-Bus connection closed");
            if (count == 0)
                await(write ? SelectionKey.OP_WRITE : SelectionKey.OP_READ);
        }
    }

    /// Returns a positive selector timeout, or zero to wait indefinitely.
    private long remainingMillis() throws IOException {
        if (Thread.currentThread().isInterrupted())
            throw new InterruptedIOException("D-Bus operation interrupted");
        if (!hasDeadline)
            return 0;
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0)
            throw new SocketTimeoutException("D-Bus setup timed out");
        return Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining));
    }

    /// Waits for readiness, a wakeup, or the setup deadline.
    private void await(int operation) throws IOException {
        socket.register(selector, operation);
        selector.select(remainingMillis());
        selector.selectedKeys().clear();
    }

    /// Disconnects the client and wakes any selector wait. Repeated calls are harmless.
    @Override
    public void close() throws IOException {
        selector.wakeup();
        try (selector) {
            socket.close();
        }
    }
}
