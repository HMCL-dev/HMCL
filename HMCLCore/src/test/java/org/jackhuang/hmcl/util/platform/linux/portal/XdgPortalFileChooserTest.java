// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.platform.linux.portal;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.EOFException;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.jackhuang.hmcl.util.platform.linux.portal.DBusWire.*;
import static org.jackhuang.hmcl.util.platform.linux.portal.XdgPortalFileChooser.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/// Exercises the blocking chooser against a scripted peer on a real Unix domain socket.
@NotNullByDefault
@Timeout(10)
class XdgPortalFileChooserTest {
    /// Test socket directory and initial folder.
    @TempDir
    Path directory;
    /// Filter used to check the nested glob representation.
    private static final Filter FILTER = new Filter("Text", List.of("*.txt", "*.md"));
    /// Chooser owned by this test.
    private final XdgPortalFileChooser chooser = new XdgPortalFileChooser();
    /// Accepted server endpoint.
    private @Nullable SocketChannel peer;
    /// Worker result or failure.
    private FutureTask<Result> result;
    /// Client serial expected by the next method call.
    private int serial;
    /// Outgoing server serial.
    private int outgoing;
    /// Sender of the next reply, determined by the destination of the last call.
    private String replySender = "";
    /// Request path derived from the token unless overridden by the simulated portal.
    private String path = "";

    /// Skips platforms without Unix domain sockets.
    @BeforeEach
    void requireUnixSockets() throws IOException {
        try (ServerSocketChannel ignored = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            assumeTrue(directory.getFileSystem().getSeparator().equals("/"));
        } catch (UnsupportedOperationException ex) {
            assumeTrue(false, "Unix domain sockets unavailable");
        }
    }

    /// Closes both ends even if a protocol assertion failed.
    @AfterEach
    void close() throws IOException {
        chooser.close();
        if (peer != null)
            peer.close();
    }

    /// Starts the client and checks the leading NUL and hex-encoded decimal UID.
    private void start(boolean save, boolean multiple, boolean folder, int timeout) throws IOException {
        Request request = new Request("x11:abc", null, directory, "output.txt", save, multiple, folder,
                List.of(FILTER), FILTER);
        start(request, List.of(), "1000", timeout, "\0AUTH EXTERNAL 31303030\r\n");
    }

    /// Starts the client against optional preceding addresses and verifies the initial auth line.
    private void start(Request request, @Unmodifiable List<UnixDomainSocketAddress> precedingAddresses,
                       @Nullable String uid, int timeout, String expectedAuth) throws IOException {
        try (ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            UnixDomainSocketAddress address = UnixDomainSocketAddress.of(directory.resolve("bus"));
            server.bind(address);
            List<UnixDomainSocketAddress> addresses = new java.util.ArrayList<>(precedingAddresses);
            addresses.add(address);
            result = new FutureTask<>(() -> chooser.show(request, addresses, uid, timeout));
            Thread thread = new Thread(result, "Portal client");
            thread.setDaemon(true);
            thread.start();
            peer = server.accept();
        }
        expect(expectedAuth);
    }

    /// Returns the server endpoint after the client connects.
    private SocketChannel peer() {
        return java.util.Objects.requireNonNull(peer);
    }

    /// Fills the remaining buffer from the peer.
    private void read(ByteBuffer data) throws IOException {
        while (data.hasRemaining()) {
            if (peer().read(data) < 0)
                throw new EOFException();
        }
    }

    /// Checks the exact bytes of an authentication line.
    private void expect(String line) throws IOException {
        ByteBuffer data = ByteBuffer.allocate(line.length());
        read(data);
        assertEquals(line, new String(data.array(), US_ASCII));
    }

    /// Splits frames across writes to exercise partial reads.
    private void send(ByteBuffer data) throws IOException {
        int end = data.limit();
        data.limit(Math.min(7, end));
        while (data.hasRemaining())
            peer().write(data);
        data.limit(end);
        while (data.hasRemaining())
            peer().write(data);
    }

    /// Reads and validates a method call before returning its arguments.
    private Decoder call(String method, String signature) throws IOException {
        ByteBuffer prefix = ByteBuffer.allocate(16);
        read(prefix);
        ByteBuffer frame = ByteBuffer.allocate(frameSize(prefix)).put(prefix.flip());
        read(frame);
        Message message = decode(frame.flip());
        assertEquals(CALL, message.type());
        assertEquals(++serial, message.serial());
        boolean bus = method.equals("Hello") || method.equals("AddMatch");
        replySender = bus ? "org.freedesktop.DBus" : ":1.77";
        assertEquals(bus ? "/org/freedesktop/DBus" : "/org/freedesktop/portal/desktop", message.text(1, "o"));
        assertEquals(bus ? "org.freedesktop.DBus" : "org.freedesktop.portal.Desktop", message.text(6, "s"));
        assertEquals(bus ? "org.freedesktop.DBus" : method.equals("Get")
                ? "org.freedesktop.DBus.Properties" : "org.freedesktop.portal.FileChooser", message.text(2, "s"));
        assertEquals(method, message.text(3, "s"));
        return message.arguments(signature);
    }

    /// Replies to the last method call.
    private void reply(String signature, Consumer<Encoder> body) throws IOException {
        send(encode(RETURN, ++outgoing, fields -> {
            fields.field(5, "u", out -> out.uint(serial));
            fields.field(7, "s", out -> out.string(replySender));
        }, signature, body));
    }

    /// Rejects the last method call as unavailable.
    private void unavailable() throws IOException {
        send(encode(ERROR, ++outgoing, fields -> {
            fields.field(4, "s", out -> out.string("org.freedesktop.DBus.Error.ServiceUnknown"));
            fields.field(5, "u", out -> out.uint(serial));
        }, "", out -> { }));
    }

    /// Exercises the DATA challenge and interleaves unrelated traffic with Hello.
    private void handshake() throws IOException {
        handshake(":1.42");
    }

    /// Exercises the DATA challenge using the supplied unique name and interleaves unrelated traffic.
    private void handshake(String uniqueName) throws IOException {
        send(ByteBuffer.wrap("DATA\r\n".getBytes(US_ASCII)));
        expect("DATA\r\n");
        send(ByteBuffer.wrap("OK 0123456789abcdef0123456789abcdef\r\n".getBytes(US_ASCII)));
        expect("BEGIN\r\n");
        call("Hello", "").end();
        send(encode(SIGNAL, ++outgoing, fields -> fields.field(3, "s", out -> out.string("NameAcquired")),
                "s", out -> out.string(uniqueName)));
        send(encode(RETURN, ++outgoing, fields -> fields.field(5, "u", out -> out.uint(99)), "", out -> { }));
        reply("s", out -> out.string(uniqueName));
        Decoder get = call("Get", "ss");
        assertEquals("org.freedesktop.portal.FileChooser", get.string());
        assertEquals("version", get.string());
        get.end();
    }

    /// Reports the simulated portal version.
    private void version(int version) throws IOException {
        handshake();
        reply("v", out -> {
            out.signature("u");
            out.uint(version);
        });
    }

    /// Validates and acknowledges a signal subscription.
    private void match(String rule) throws IOException {
        assertEquals(rule, call("AddMatch", "s").string());
        reply("", out -> { });
    }

    /// Starts a dialog with the default setup timeout.
    private void open(boolean save, boolean multiple, boolean folder, int version) throws IOException {
        open(save, multiple, folder, version, 3000);
    }

    /// Checks the common options and operation-specific flags for one dialog.
    private void open(boolean save, boolean multiple, boolean folder, int version, int timeout) throws IOException {
        start(save, multiple, folder, timeout);
        version(version);
        match("type='signal',sender='org.freedesktop.DBus',interface='org.freedesktop.DBus',"
                + "member='NameOwnerChanged',arg0='org.freedesktop.portal.Desktop'");
        match("type='signal',sender='org.freedesktop.portal.Desktop',interface='org.freedesktop.portal.Request',member='Response'");
        Decoder body = call(save ? "SaveFile" : "OpenFile", "ssa{sv}");
        assertEquals("x11:abc", body.string());
        assertEquals("", body.string());
        @Unmodifiable Map<String, Variant> options = body.options();
        body.end();
        String token = options.get("handle_token").require("s").string();
        assertTrue(token.matches("[A-Za-z0-9_]+"));
        path = "/org/freedesktop/portal/desktop/request/1_42/" + token;
        assertEquals(1, options.get("modal").require("b").uint());
        if (save) {
            assertEquals("output.txt", options.get("current_name").require("s").string());
            assertFalse(options.containsKey("multiple") || options.containsKey("directory") || options.containsKey("current_file"));
        } else {
            assertFalse(options.containsKey("current_name"));
            assertEquals(multiple ? 1 : 0, options.get("multiple").require("b").uint());
            if (version >= 3)
                assertEquals(folder ? 1 : 0, options.get("directory").require("b").uint());
            else
                assertFalse(options.containsKey("directory"));
        }
        if (folder) {
            assertFalse(options.containsKey("filters") || options.containsKey("current_filter"));
        } else {
            filter(options.get("filters").require("a(sa(us))").array(8));
            filter(options.get("current_filter").require("(sa(us))"));
        }
        if (save || version >= 4) {
            Decoder bytes = options.get("current_folder").require("ay").array(1);
            String expectedFolder = directory.toAbsolutePath().normalize().toString();
            if (!expectedFolder.endsWith("/"))
                expectedFolder += "/";
            for (byte b : expectedFolder.getBytes(XdgPortalFileChooser.PATH_CHARSET))
                assertEquals(Byte.toUnsignedInt(b), bytes.octet());
            assertEquals(0, bytes.octet());
            bytes.end();
        } else {
            assertFalse(options.containsKey("current_folder"));
        }
    }

    /// Checks a filter's description, pattern types and order.
    private static void filter(Decoder value) throws IOException {
        value.align(8);
        assertEquals(FILTER.label(), value.string());
        Decoder patterns = value.array(8);
        for (String glob : FILTER.globPatterns()) {
            patterns.align(8);
            assertEquals(0, patterns.uint());
            assertEquals(glob, patterns.string());
        }
        patterns.end();
        value.end();
    }

    /// Emits a response with a unique sender name and optional URI list.
    private void respond(int status, String... uris) throws IOException {
        respond(":1.77", status, options -> { }, uris);
    }

    /// Emits a response with optional extra results from the given sender.
    private void respond(String sender, int status, Consumer<Encoder> extra, String... uris) throws IOException {
        send(encode(SIGNAL, ++outgoing, fields -> {
            fields.field(1, "o", out -> out.string(path));
            fields.field(2, "s", out -> out.string("org.freedesktop.portal.Request"));
            fields.field(3, "s", out -> out.string("Response"));
            fields.field(7, "s", out -> out.string(sender));
        }, "ua{sv}", body -> {
            body.uint(status);
            body.array(8, options -> {
                if (status == 0) {
                    extra.accept(options);
                    options.flag("writable", true);
                    options.option("uris", "as", out -> out.array(4, array -> {
                        for (String uri : uris)
                            array.string(uri);
                    }));
                }
            });
        }));
    }

    /// Announces a change of the desktop portal's owner without closing the session bus.
    private void ownerChanged(String previous, String current) throws IOException {
        send(encode(SIGNAL, ++outgoing, fields -> {
            fields.field(1, "o", out -> out.string("/org/freedesktop/DBus"));
            fields.field(2, "s", out -> out.string("org.freedesktop.DBus"));
            fields.field(3, "s", out -> out.string("NameOwnerChanged"));
            fields.field(7, "s", out -> out.string("org.freedesktop.DBus"));
        }, "sss", body -> {
            body.string("org.freedesktop.portal.Desktop");
            body.string(previous);
            body.string(current);
        }));
    }

    /// Checks that a failed operation requests fallback instead of indicating cancellation.
    private IOException failure() {
        ExecutionException error = assertThrows(ExecutionException.class, () -> result.get(2, TimeUnit.SECONDS));
        return assertInstanceOf(IOException.class, error.getCause());
    }

    /// Receives an early signal and decodes escaped spaces, Unicode and a literal hash.
    @Test
    void earlyResponse() throws Exception {
        open(false, false, false, 4);
        respond(0, "file:///tmp/%E6%96%87%20%23.txt");
        reply("o", out -> out.string(path));
        assertEquals(new Selected(List.of(Path.of("/tmp/\u6587 #.txt"))), result.get());
    }

    /// Preserves multiple selections in portal order.
    @Test
    void multiple() throws Exception {
        open(false, true, false, 3);
        reply("o", out -> out.string(path));
        respond(0, "file:///tmp/b", "file:///tmp/a");
        assertEquals(new Selected(List.of(Path.of("/tmp/b"), Path.of("/tmp/a"))), result.get());
    }

    /// Accepts an early response on the actual path, ignoring other paths and senders.
    @Test
    void save() throws Exception {
        open(true, false, false, 2);
        respond(1);
        path = "/request/old";
        respond(":1.78", 1, options -> { });
        respond(0, "file:///tmp/output.txt");
        reply("o", out -> out.string(path));
        assertEquals(new Selected(List.of(Path.of("/tmp/output.txt"))), result.get());
    }

    /// Losing or replacing the service terminates the wait even if the bus stays connected.
    @ParameterizedTest
    @ValueSource(strings = {"", ":1.78"})
    void ownerLost(String replacement) throws IOException {
        open(false, false, false, 4);
        reply("o", out -> out.string(path));
        ownerChanged(":1.77", replacement);
        assertTrue(failure().getMessage().contains("lost its bus name"));
    }

    /// A previous owner's departure does not cancel a request accepted by its successor.
    @Test
    void previousOwnerLost() throws Exception {
        open(false, false, false, 4);
        ownerChanged(":1.76", ":1.77");
        reply("o", out -> out.string(path));
        respond(1);
        assertEquals(new Cancelled(), result.get());
    }

    /// Version two omits directory and current_folder options when opening files.
    @Test
    void openVersion2() throws Exception {
        open(false, false, false, 2);
        reply("o", out -> out.string(path));
        respond(0, "file:///tmp/v2.txt");
        assertEquals(new Selected(List.of(Path.of("/tmp/v2.txt"))), result.get());
    }

    /// Accepts a valid D-Bus unique name containing a hyphen.
    @Test
    void hyphenatedUniqueName() throws Exception {
        start(false, false, false, 3000);
        handshake(":1-2.42");
        reply("v", out -> {
            out.signature("u");
            out.uint(4);
        });
        match("type='signal',sender='org.freedesktop.DBus',interface='org.freedesktop.DBus',"
                + "member='NameOwnerChanged',arg0='org.freedesktop.portal.Desktop'");
        match("type='signal',sender='org.freedesktop.portal.Desktop',interface='org.freedesktop.portal.Request',member='Response'");
        Decoder body = call("OpenFile", "ssa{sv}");
        assertEquals("x11:abc", body.string());
        assertEquals("", body.string());
        @Unmodifiable Map<String, Variant> options = body.options();
        body.end();
        path = "/org/freedesktop/portal/desktop/request/1_2_42/" + options.get("handle_token").require("s").string();
        reply("o", out -> out.string(path));
        respond(0, "file:///tmp/hyphen.txt");
        assertEquals(new Selected(List.of(Path.of("/tmp/hyphen.txt"))), result.get());
    }

    /// Ignores a malformed current_filter while preserving selected file paths.
    @Test
    void malformedSelectedFilter() throws Exception {
        open(false, false, false, 4);
        reply("o", out -> out.string(path));
        respond(":1.77", 0, options -> options.option("current_filter", "s", value -> value.string("invalid")),
                "file:///tmp/kept.txt");
        assertEquals(new Selected(List.of(Path.of("/tmp/kept.txt")), null), result.get());
    }

    /// Includes the error body string when reporting a D-Bus error reply.
    @Test
    void errorMessageDetail() throws IOException {
        start(false, false, false, 3000);
        handshake();
        send(encode(ERROR, ++outgoing, fields -> {
            fields.field(4, "s", out -> out.string("org.freedesktop.DBus.Error.Failed"));
            fields.field(5, "u", out -> out.uint(serial));
        }, "s", out -> out.string("Permission denied")));
        String message = failure().getMessage();
        assertTrue(message.contains("org.freedesktop.DBus.Error.Failed"));
        assertTrue(message.contains("Permission denied"));
    }

    /// Extracts the effective UID from status lines and falls back to the real UID.
    @Test
    void parseUidFromStatus() {
        assertEquals("1000", DBusConnection.parseUidFromStatus(List.of("Name:\tjava", "Uid:\t1001\t1000\t1000\t1000")));
        assertEquals("1001", DBusConnection.parseUidFromStatus(List.of("Uid: 1001")));
        assertNull(DBusConnection.parseUidFromStatus(List.of("Uid:\t   ")));
        assertNull(DBusConnection.parseUidFromStatus(List.of("Name:\tjava")));
    }

    /// Preserves glob order and keeps the selected file even if the filter contains a MIME type.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void selectedFilter(boolean includeMimeType) throws Exception {
        open(false, false, false, 4);
        reply("o", out -> out.string(path));
        respond(":1.77", 0, options -> options.option("current_filter", "(sa(us))", value -> {
            value.align(8);
            value.string("Text");
            value.array(8, patterns -> {
                for (String glob : FILTER.globPatterns()) {
                    patterns.align(8);
                    patterns.uint(0);
                    patterns.string(glob);
                }
                if (includeMimeType) {
                    patterns.align(8);
                    patterns.uint(1);
                    patterns.string("text/plain");
                }
            });
        }), "file:///tmp/readme.md");
        assertEquals(new Selected(List.of(Path.of("/tmp/readme.md")), includeMimeType ? null : FILTER), result.get());
    }

    /// Version three supports directory selection but no initial open folder.
    @Test
    void directory() throws Exception {
        open(false, false, true, 3);
        reply("o", out -> out.string(path));
        respond(0, "file:///tmp");
        assertEquals(new Selected(List.of(Path.of("/tmp"))), result.get());
    }

    /// Rejects directory selection before sending AddMatch.
    @Test
    void unsupportedDirectory() throws IOException {
        start(false, false, true, 3000);
        version(2);
        failure();
        assertEquals(-1, peer().read(ByteBuffer.allocate(1)));
    }

    /// Both dismissal codes and an empty success are cancellations.
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void dismissed(int status) throws Exception {
        open(false, false, false, 4);
        reply("o", out -> out.string(path));
        respond(status);
        assertEquals(new Cancelled(), result.get());
    }

    /// Rejects a nonlocal URI.
    @Test
    void invalidUri() throws IOException {
        open(false, false, false, 4);
        reply("o", out -> out.string(path));
        respond(0, "https://example.org/file");
        failure();
    }

    /// A missing service during version probing requests fallback.
    @Test
    void unavailableVersion() throws IOException {
        start(false, false, false, 3000);
        handshake();
        unavailable();
        assertTrue(failure().getMessage().contains("ServiceUnknown"));
    }

    /// An immediate OpenFile error requests fallback.
    @Test
    void unavailableOpen() throws IOException {
        open(false, false, false, 4);
        unavailable();
        assertTrue(failure().getMessage().contains("ServiceUnknown"));
    }

    /// Bounds an unresponsive authentication peer.
    @Test
    void timeout() throws IOException {
        start(false, false, false, 250);
        assertInstanceOf(SocketTimeoutException.class, failure());
    }

    /// Authentication refusal retries empty EXTERNAL once and fails without sending BEGIN.
    @Test
    void rejected() throws IOException {
        start(false, false, false, 3000);
        send(ByteBuffer.wrap("REJECTED EXTERNAL\r\n".getBytes(US_ASCII)));
        expect("AUTH EXTERNAL\r\n");
        send(ByteBuffer.wrap("REJECTED EXTERNAL\r\n".getBytes(US_ASCII)));
        assertTrue(failure().getMessage().contains("REJECTED EXTERNAL"));
        assertEquals(-1, peer().read(ByteBuffer.allocate(1)));
    }

    /// Authentication refusal without EXTERNAL fails immediately without retrying or sending BEGIN.
    @Test
    void rejectedWithoutExternal() throws IOException {
        start(false, false, false, 3000);
        send(ByteBuffer.wrap("REJECTED DBUS_COOKIE_SHA1\r\n".getBytes(US_ASCII)));
        assertTrue(failure().getMessage().contains("DBUS_COOKIE_SHA1"));
        assertEquals(-1, peer().read(ByteBuffer.allocate(1)));
    }

    /// Retries EXTERNAL with an empty authorization identity when the explicit UID is rejected.
    @Test
    void emptyExternalAuthFallback() throws Exception {
        start(false, false, false, 3000);
        send(ByteBuffer.wrap("REJECTED EXTERNAL\r\n".getBytes(US_ASCII)));
        expect("AUTH EXTERNAL\r\n");
        handshake();
        reply("v", out -> {
            out.signature("u");
            out.uint(4);
        });
        match("type='signal',sender='org.freedesktop.DBus',interface='org.freedesktop.DBus',"
                + "member='NameOwnerChanged',arg0='org.freedesktop.portal.Desktop'");
        match("type='signal',sender='org.freedesktop.portal.Desktop',interface='org.freedesktop.portal.Request',member='Response'");
        Decoder body = call("OpenFile", "ssa{sv}");
        assertEquals("x11:abc", body.string());
        assertEquals("", body.string());
        @Unmodifiable Map<String, Variant> options = body.options();
        body.end();
        path = "/org/freedesktop/portal/desktop/request/1_42/" + options.get("handle_token").require("s").string();
        reply("o", out -> out.string(path));
        respond(0, "file:///tmp/container.txt");
        assertEquals(new Selected(List.of(Path.of("/tmp/container.txt"))), result.get());
    }

    /// Omits invalid single-segment SaveFile names instead of letting the portal reject the call.
    @ParameterizedTest
    @ValueSource(strings = {"a/b.zip", ".", "..", "bad\0name.zip"})
    void invalidSaveFileNameIgnored(String fileName) throws Exception {
        Request request = new Request("x11:abc", null, directory, fileName, true, false, false,
                List.of(FILTER), FILTER);
        start(request, List.of(), "1000", 3000, "\0AUTH EXTERNAL 31303030\r\n");
        version(4);
        match("type='signal',sender='org.freedesktop.DBus',interface='org.freedesktop.DBus',"
                + "member='NameOwnerChanged',arg0='org.freedesktop.portal.Desktop'");
        match("type='signal',sender='org.freedesktop.portal.Desktop',interface='org.freedesktop.portal.Request',member='Response'");
        Decoder body = call("SaveFile", "ssa{sv}");
        assertEquals("x11:abc", body.string());
        assertEquals("", body.string());
        @Unmodifiable Map<String, Variant> options = body.options();
        body.end();
        assertFalse(options.containsKey("current_name"));
        path = "/org/freedesktop/portal/desktop/request/1_42/" + options.get("handle_token").require("s").string();
        reply("o", out -> out.string(path));
        respond(0, "file:///tmp/saved.zip");
        assertEquals(new Selected(List.of(Path.of("/tmp/saved.zip"))), result.get());
    }

    /// Uses an empty EXTERNAL authorization identity directly when no UID is available.
    @Test
    void nullUidEmptyExternalAuth() throws Exception {
        Request request = new Request("x11:abc", null, directory, "output.txt", false, false, false,
                List.of(FILTER), FILTER);
        start(request, List.of(), null, 3000, "\0AUTH EXTERNAL\r\n");
        version(4);
        match("type='signal',sender='org.freedesktop.DBus',interface='org.freedesktop.DBus',"
                + "member='NameOwnerChanged',arg0='org.freedesktop.portal.Desktop'");
        match("type='signal',sender='org.freedesktop.portal.Desktop',interface='org.freedesktop.portal.Request',member='Response'");
        Decoder body = call("OpenFile", "ssa{sv}");
        assertEquals("x11:abc", body.string());
        assertEquals("", body.string());
        @Unmodifiable Map<String, Variant> options = body.options();
        body.end();
        path = "/org/freedesktop/portal/desktop/request/1_42/" + options.get("handle_token").require("s").string();
        reply("o", out -> out.string(path));
        respond(0, "file:///tmp/no-uid.txt");
        assertEquals(new Selected(List.of(Path.of("/tmp/no-uid.txt"))), result.get());
    }

    /// Falls back to later candidate addresses when an earlier socket cannot be connected.
    @Test
    void multiAddressFallback() throws Exception {
        Request request = new Request("x11:abc", null, directory, "output.txt", false, false, false,
                List.of(FILTER), FILTER);
        UnixDomainSocketAddress missing = UnixDomainSocketAddress.of(directory.resolve("missing"));
        start(request, List.of(missing), "1000", 3000, "\0AUTH EXTERNAL 31303030\r\n");
        version(4);
        match("type='signal',sender='org.freedesktop.DBus',interface='org.freedesktop.DBus',"
                + "member='NameOwnerChanged',arg0='org.freedesktop.portal.Desktop'");
        match("type='signal',sender='org.freedesktop.portal.Desktop',interface='org.freedesktop.portal.Request',member='Response'");
        Decoder body = call("OpenFile", "ssa{sv}");
        assertEquals("x11:abc", body.string());
        assertEquals("", body.string());
        @Unmodifiable Map<String, Variant> options = body.options();
        body.end();
        path = "/org/freedesktop/portal/desktop/request/1_42/" + options.get("handle_token").require("s").string();
        reply("o", out -> out.string(path));
        respond(0, "file:///tmp/fallback.txt");
        assertEquals(new Selected(List.of(Path.of("/tmp/fallback.txt"))), result.get());
    }

    /// The initial method reply remains subject to the setup deadline.
    @Test
    void missingHandle() throws IOException {
        open(false, false, false, 4, 750);
        assertInstanceOf(SocketTimeoutException.class, failure());
    }

    /// Waiting for user input may take longer than the entire setup budget.
    @Test
    void delayedSelection() throws Exception {
        open(false, false, false, 4, 750);
        reply("o", out -> out.string(path));
        assertThrows(TimeoutException.class, () -> result.get(1, TimeUnit.SECONDS));
        respond(0, "file:///tmp/late.txt");
        assertEquals(new Selected(List.of(Path.of("/tmp/late.txt"))), result.get());
    }

    /// An unexpected disconnect is an error even after the request was accepted.
    @Test
    void disconnect() throws IOException {
        open(false, false, false, 4);
        reply("o", out -> out.string(path));
        peer().close();
        failure();
    }

    /// Closing from another thread interrupts the unbounded wait and disconnects the peer.
    @Test
    void cancel() throws Exception {
        open(false, false, false, 4);
        reply("o", out -> out.string(path));
        assertThrows(TimeoutException.class, () -> result.get(100, TimeUnit.MILLISECONDS));
        chooser.close();
        assertEquals(new Cancelled(), result.get(1, TimeUnit.SECONDS));
        assertEquals(-1, peer().read(ByteBuffer.allocate(1)));
    }
}
