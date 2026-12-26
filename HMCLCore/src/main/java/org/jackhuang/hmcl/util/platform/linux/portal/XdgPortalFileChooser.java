// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.platform.linux.portal;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.CancelledKeyException;
import java.nio.channels.ClosedSelectorException;
import java.nio.charset.Charset;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;
import static org.jackhuang.hmcl.util.platform.linux.portal.DBusConnection.BUS;
import static org.jackhuang.hmcl.util.platform.linux.portal.DBusWire.*;

/// Shows one desktop portal file chooser over a private session bus connection.
/// Call [#show(Request)] on a worker thread. Another thread may call [#close()] to cancel.
@NotNullByDefault
public final class XdgPortalFileChooser implements AutoCloseable {
    /// A named set of alternative filename patterns.
    ///
    /// @param label description displayed to the user
    /// @param globPatterns snapshot of the glob patterns
    @NotNullByDefault
    public record Filter(String label, @Unmodifiable List<String> globPatterns) {
        /// Copies the patterns in display order.
        public Filter {
            globPatterns = List.copyOf(globPatterns);
        }

        /// Writes one portal filter with glob pattern type zero.
        private void encode(Encoder out) {
            out.align(8);
            out.string(label);
            out.array(8, patterns -> {
                for (String glob : globPatterns) {
                    patterns.align(8);
                    patterns.uint(0);
                    patterns.string(glob);
                }
            });
        }

        /// Reads a glob-only filter, returning null if omitted, malformed, or using another pattern type.
        private static @Nullable Filter decode(@Nullable Variant value) {
            if (value == null)
                return null;
            if (!"(sa(us))".equals(value.signature())) {
                LOG.warning("Ignoring portal current_filter with unexpected signature: " + value.signature());
                return null;
            }
            try {
                Decoder in = value.require("(sa(us))");
                in.align(8);
                String label = in.string();
                Decoder patterns = in.array(8);
                in.end();
                List<String> globs = new ArrayList<>();
                while (patterns.hasRemaining()) {
                    patterns.align(8);
                    if (patterns.uint() != 0)
                        return null;
                    globs.add(patterns.string());
                }
                return new Filter(label, globs);
            } catch (IOException ex) {
                LOG.warning("Failed to decode portal current_filter", ex);
                return null;
            }
        }
    }

    /// Immutable dialog settings.
    ///
    /// @param parentWindow portal window identifier, or the empty string for no parent
    /// @param title dialog title, or null for an empty title
    /// @param initialDirectory suggested directory, or null to omit it. Ignored if missing or unsupported
    /// @param initialFileName suggested save name, or null to omit it. Non-single-segment names (empty, `.`, `..`,
    ///                        or containing `/` or NUL) and open dialogs omit it
    /// @param save whether to request a save destination
    /// @param multiple whether to allow multiple selections when opening
    /// @param directory whether to open a directory instead of files
    /// @param filters snapshot of the available filters, ignored for directories
    /// @param selectedFilter initial filter, ignored if null or absent from the list
    @NotNullByDefault
    public record Request(String parentWindow, @Nullable String title, @Nullable Path initialDirectory,
                          @Nullable String initialFileName, boolean save, boolean multiple, boolean directory,
                          @Unmodifiable List<Filter> filters, @Nullable Filter selectedFilter) {
        /// Copies the filters and rejects saving multiple files or a directory.
        public Request {
            filters = List.copyOf(filters);
            if (save && (multiple || directory))
                throw new IllegalArgumentException("SaveFile requires a single file");
        }

        /// Writes the options supported by the requested operation and interface version.
        private void options(Encoder out, String token, int version) {
            out.option("handle_token", "s", value -> value.string(token));
            out.flag("modal", true);
            if (!directory && !filters.isEmpty()) {
                out.option("filters", "a(sa(us))", value -> value.array(8, array -> filters.forEach(f -> f.encode(array))));
                if (selectedFilter != null && filters.contains(selectedFilter))
                    out.option("current_filter", "(sa(us))", selectedFilter::encode);
            }
            if (save) {
                if (initialFileName != null && isValidFileName(initialFileName))
                    out.option("current_name", "s", value -> value.string(initialFileName));
            } else {
                out.flag("multiple", multiple);
                if (version >= 3)
                    out.flag("directory", directory);
            }
            if ((save || version >= 4) && initialDirectory != null && Files.isDirectory(initialDirectory)) {
                String normalized = initialDirectory.toAbsolutePath().normalize().toString();
                // Append a trailing slash to avoid xdg-desktop-portal 1.21+ truncating the final segment (#1899).
                String folder = normalized.endsWith("/") ? normalized : normalized + "/";
                out.option("current_folder", "ay", value -> value.array(1, bytes -> {
                    bytes.writeBytes(folder.getBytes(PATH_CHARSET));
                    bytes.write(0);
                }));
            }
        }

        /// Returns whether `name` is a single path segment acceptable for portal `current_name`.
        private static boolean isValidFileName(String name) {
            return !name.isEmpty() && !name.equals(".") && !name.equals("..")
                    && name.indexOf('/') < 0 && name.indexOf('\0') < 0;
        }
    }

    /// A completed interaction, including cancellation.
    @NotNullByDefault
    public sealed interface Result permits Selected, Cancelled {
    }

    /// A successful selection.
    ///
    /// @param paths nonempty snapshot of the selected paths in portal order
    /// @param selectedFilter the glob filter reported by the portal, or null if absent or unsupported
    @NotNullByDefault
    public record Selected(@Unmodifiable List<Path> paths, @Nullable Filter selectedFilter) implements Result {
        /// Creates a selection without a reported filter.
        public Selected(List<Path> paths) {
            this(paths, null);
        }

        /// Copies the selection and rejects an empty list.
        public Selected {
            paths = List.copyOf(paths);
            if (paths.isEmpty())
                throw new IllegalArgumentException("Empty selection");
        }
    }

    /// A dismissed dialog, an empty selection, or a locally cancelled request.
    @NotNullByDefault
    public record Cancelled() implements Result {
    }

    /// Well-known portal service name used for calls and bus match rules.
    private static final String DESKTOP = "org.freedesktop.portal.Desktop";
    /// Object exposing the portal interfaces.
    private static final String OBJECT = "/org/freedesktop/portal/desktop";
    /// File chooser interface name.
    private static final String CHOOSER = "org.freedesktop.portal.FileChooser";
    /// Interface emitting the final response.
    private static final String REQUEST = "org.freedesktop.portal.Request";
    /// Charset used to encode POSIX filesystem paths, independent of `hmcl.native.encoding`.
    static final Charset PATH_CHARSET = detectPathCharset();

    /// Resolves the JVM filename encoding, upgrading US-ASCII to UTF-8 and falling back to UTF-8.
    private static Charset detectPathCharset() {
        @Nullable String encoding = System.getProperty("sun.jnu.encoding");
        if (encoding != null && !encoding.isEmpty()) {
            try {
                Charset charset = Charset.forName(encoding);
                return charset == StandardCharsets.US_ASCII ? StandardCharsets.UTF_8 : charset;
            } catch (IllegalCharsetNameException | UnsupportedCharsetException ignore) {
                // Fall back to UTF-8 when the JVM path encoding property cannot be resolved.
            }
        }
        return StandardCharsets.UTF_8;
    }

    /// Active connection, published under this object's monitor for cancellation.
    private @Nullable DBusConnection connection;
    /// Whether [#show(Request)] has already started on this chooser.
    private boolean used;
    /// Set by close, including when cancellation precedes setup.
    private volatile boolean closed;

    /// Creates a chooser without connecting to the bus.
    public XdgPortalFileChooser() {
    }

    /// Shows the chooser and waits without a user interaction timeout. The connection
    /// is released on return or failure. A closed chooser returns [Cancelled].
    ///
    /// @param request dialog settings
    /// @return the selection or cancellation
    /// @throws IOException if the portal is unavailable, loses its bus name before responding,
    ///                     setup times out, or communication fails
    /// @throws IllegalStateException if a call already started on this chooser
    public Result show(Request request) throws IOException {
        if (closed)
            return new Cancelled();
        @Unmodifiable List<UnixDomainSocketAddress> addresses = DBusAddress.resolve(
                System.getenv("DBUS_SESSION_BUS_ADDRESS"), System.getenv("XDG_RUNTIME_DIR"));
        if (addresses.isEmpty())
            throw new IOException("No session bus socket available");
        return show(request, addresses, DBusConnection.tryUid(), 3000);
    }

    /// Uses an explicit bus, optional decimal UID and setup timeout in milliseconds.
    Result show(Request request, UnixDomainSocketAddress address, @Nullable String uid, int timeoutMillis) throws IOException {
        return show(request, List.of(address), uid, timeoutMillis);
    }

    /// Tries candidate buses in order under one shared setup deadline until one connects,
    /// then performs the portal dialog exchange on that connection.
    Result show(Request request, @Unmodifiable List<UnixDomainSocketAddress> addresses, @Nullable String uid,
                int timeoutMillis) throws IOException {
        if (addresses.isEmpty())
            throw new IOException("No session bus socket available");
        synchronized (this) {
            if (closed)
                return new Cancelled();
            if (used)
                throw new IllegalStateException("Chooser already used");
            used = true;
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        @Nullable IOException lastConnectFailure = null;
        for (UnixDomainSocketAddress address : addresses) {
            if (deadline - System.nanoTime() <= 0) {
                SocketTimeoutException timeout = new SocketTimeoutException("D-Bus setup timed out");
                if (lastConnectFailure != null)
                    timeout.addSuppressed(lastConnectFailure);
                throw timeout;
            }
            DBusConnection bus;
            synchronized (this) {
                if (closed)
                    return new Cancelled();
                bus = DBusConnection.withDeadline(deadline);
                connection = bus;
            }
            boolean connected = false;
            try (bus) {
                bus.connect(address, uid);
                connected = true;
                return choose(bus, request);
            } catch (IOException | ClosedSelectorException | CancelledKeyException | IllegalArgumentException ex) {
                if (closed)
                    return new Cancelled();
                if (!connected && ex instanceof IOException io
                        && !(io instanceof SocketTimeoutException) && !(io instanceof InterruptedIOException)) {
                    if (lastConnectFailure != null)
                        io.addSuppressed(lastConnectFailure);
                    lastConnectFailure = io;
                    continue;
                }
                if (ex instanceof IOException io) {
                    if (lastConnectFailure != null)
                        io.addSuppressed(lastConnectFailure);
                    throw io;
                }
                IOException wrapped = new IOException("Portal request failed", ex);
                if (lastConnectFailure != null)
                    wrapped.addSuppressed(lastConnectFailure);
                throw wrapped;
            }
        }
        throw java.util.Objects.requireNonNull(lastConnectFailure);
    }

    /// Checks capabilities, subscribes before opening and waits for the matching response.
    private static Result choose(DBusConnection bus, Request request) throws IOException {
        Decoder property = bus.call(DESKTOP, OBJECT, "org.freedesktop.DBus.Properties", "Get", "ss", out -> {
            out.string(CHOOSER);
            out.string("version");
        }).arguments("v");
        int version = property.variant().require("u").uint();
        property.end();
        if (version < 1 || (request.directory && version < 3))
            throw new IOException("Unsupported FileChooser version " + version);

        subscribe(bus, "type='signal',sender='" + BUS + "',interface='" + BUS
                + "',member='NameOwnerChanged',arg0='" + DESKTOP + "'");
        // Older portals may emit Response on an unpredictable path before returning the handle.
        subscribe(bus, "type='signal',sender='" + DESKTOP + "',interface='" + REQUEST + "',member='Response'");

        String token = "hmcl_" + Long.toUnsignedString(ThreadLocalRandom.current().nextLong(), 36);
        Message reply = bus.call(DESKTOP, OBJECT, CHOOSER, request.save ? "SaveFile" : "OpenFile", "ssa{sv}", out -> {
            out.string(request.parentWindow);
            out.string(request.title == null ? "" : request.title);
            out.array(8, options -> request.options(options, token, version));
        });
        String owner = reply.text(7, "s");
        if (!owner.startsWith(":"))
            throw new IOException("Missing unique portal sender");
        Decoder handle = reply.arguments("o");
        String path = handle.string();
        handle.end();
        if (!path.matches("/[A-Za-z0-9_/]+") || path.endsWith("/") || path.contains("//"))
            throw new IOException("Invalid portal request path");
        return awaitResponse(bus, owner, path);
    }

    /// Registers a signal match for the lifetime of this private connection.
    private static void subscribe(DBusConnection bus, String rule) throws IOException {
        bus.busCall("AddMatch", "s", out -> out.string(rule)).arguments("").end();
    }

    /// Waits for the request's response or loss of the service that returned the handle.
    private static Result awaitResponse(DBusConnection bus, String owner, String path) throws IOException {
        while (true) {
            Message signal = bus.waitForSignal();
            String sender = signal.text(7, "s");
            if (owner.equals(sender) && REQUEST.equals(signal.text(2, "s"))
                    && "Response".equals(signal.text(3, "s")) && path.equals(signal.text(1, "o")))
                return result(signal.arguments("ua{sv}"));

            if (BUS.equals(sender) && BUS.equals(signal.text(2, "s")) && "NameOwnerChanged".equals(signal.text(3, "s"))) {
                Decoder change = signal.arguments("sss");
                if (DESKTOP.equals(change.string()) && owner.equals(change.string()))
                    throw new IOException("Portal service lost its bus name");
            }
        }
    }

    /// Converts local file URIs in order. Dismissal never requests a second dialog.
    private static Result result(Decoder body) throws IOException {
        int status = body.uint();
        if (status == 1 || status == 2) {
            if (status == 2)
                LOG.warning("Portal file chooser ended without a selection (response=2)");
            return new Cancelled();
        }
        if (status != 0)
            throw new IOException("Unexpected portal response code " + status);
        @Unmodifiable Map<String, Variant> options = body.options();
        body.end();
        @Nullable Variant uris = options.get("uris");
        if (uris == null)
            throw new IOException("Missing portal URI list");
        Decoder values = uris.require("as").array(4);
        List<Path> paths = new ArrayList<>();
        while (values.hasRemaining()) {
            URI uri = URI.create(values.string());
            if (!"file".equalsIgnoreCase(uri.getScheme()))
                throw new IOException("Expected a local file URI");
            paths.add(Path.of(uri));
        }
        return paths.isEmpty() ? new Cancelled() : new Selected(paths, Filter.decode(options.get("current_filter")));
    }

    /// Cancels outstanding I/O and prevents subsequent connections. May be called repeatedly.
    @Override
    public synchronized void close() {
        if (closed)
            return;
        closed = true;
        if (connection != null) {
            try {
                connection.close();
            } catch (IOException ex) {
                LOG.warning("Failed to close portal connection", ex);
            }
        }
    }
}
