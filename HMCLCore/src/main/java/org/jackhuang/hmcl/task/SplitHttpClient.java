// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.glavo.url.WebURL;
import org.jackhuang.hmcl.util.io.NetworkUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.InputStream;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

/// Sends the original GET and its range requests through cancellable HTTP exchanges.
/// Closing an unfinished body cancels its subscription instead of draining the tail.
/// The client never follows redirects on its own.
@NotNullByDefault
final class SplitHttpClient {
    /// Maximum wait between cancellation checks while the network is idle.
    private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(100);

    /// Last shared connection pool. Each transfer retains its own reference.
    private static @Nullable HttpClient shared;
    /// Proxy selected for the shared pool.
    private static @Nullable Proxy sharedProxy;

    /// Reuses the last pool only while the selected route, timeout, and process-wide
    /// HTTP and TLS handlers match.
    private static synchronized HttpClient pool(Proxy proxy, Duration timeout) throws IOException {
        @Nullable CookieHandler cookies = CookieHandler.getDefault();
        @Nullable Authenticator auth = Authenticator.getDefault();
        SSLContext tls;
        try {
            tls = SSLContext.getDefault();
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("Cannot initialize TLS", e);
        }
        if (shared != null && proxy.equals(sharedProxy)
                && shared.sslContext() == tls
                && shared.cookieHandler().orElse(null) == cookies && shared.authenticator().orElse(null) == auth
                && shared.connectTimeout().orElse(Duration.ZERO).equals(timeout))
            return shared;

        var builder = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .executor(Schedulers.io()).sslContext(tls)
                .proxy(proxy.type() == Proxy.Type.DIRECT ? HttpClient.Builder.NO_PROXY
                        : ProxySelector.of((InetSocketAddress) proxy.address()));
        if (!timeout.isZero())
            builder.connectTimeout(timeout);
        if (cookies != null)
            builder.cookieHandler(cookies);
        if (auth != null)
            builder.authenticator(auth);
        shared = builder.build();
        sharedProxy = proxy;
        return shared;
    }

    /// Returns a client for one HTTP target, or null to retain URLConnection routing
    /// when Java's HTTP client cannot represent the selected proxy or URI.
    static @Nullable SplitHttpClient create(WebURL url, Duration connectTimeout, Duration readTimeout,
                                            TaskExecutionContext execution) throws IOException {
        URI uri;
        try {
            uri = url.toURI();
        } catch (URISyntaxException e) {
            return null;
        }
        if (uri.getHost() == null)
            return null;
        @Nullable ProxySelector selector = ProxySelector.getDefault();
        List<Proxy> proxies = selector == null ? List.of(Proxy.NO_PROXY) : selector.select(uri);
        if (proxies.size() != 1 || proxies.get(0).type() == Proxy.Type.SOCKS)
            return null;
        return new SplitHttpClient(url, uri, pool(proxies.get(0), connectTimeout), readTimeout, execution);
    }

    /// Final target of this request, including the service identity for API headers.
    private final WebURL url;
    /// Request URI shared by all ranges.
    private final URI uri;
    /// Connection pool for this target.
    private final HttpClient client;
    /// Maximum wait for headers or the next body chunk, or zero for no timeout.
    private final long timeout;
    /// Task tree whose cancellation also stops outstanding network waits.
    private final TaskExecutionContext execution;
    /// Set when any accepted range or the original request fails.
    private volatile boolean aborted;

    /// Binds a transfer to a single target, timeout and cancellation source.
    private SplitHttpClient(WebURL url, URI uri, HttpClient client, Duration readTimeout, TaskExecutionContext execution) {
        this.url = url;
        this.uri = uri;
        this.client = client;
        this.timeout = readTimeout.toNanos();
        this.execution = execution;
    }

    /// Causes pending header and body waits to abandon their requests on the next poll.
    void abort() {
        aborted = true;
    }

    /// Returns the maximum wait for another poll, checking cancellation and the idle timeout.
    private long waitNanos(long start) throws IOException {
        execution.checkCancellation();
        if (aborted)
            throw new IOException("Parallel download aborted");
        if (timeout == 0)
            return POLL_NANOS;
        long remaining = timeout - (System.nanoTime() - start);
        if (remaining <= 0)
            throw new SocketTimeoutException("HTTP read timed out");
        return Math.min(remaining, POLL_NANOS);
    }

    /// Waits for response headers. The caller must close the returned body, including
    /// when rejecting a response. An obsolete range is cancelled before consuming its body.
    HttpResponse<InputStream> get(Map<String, String> headers, BooleanSupplier obsolete)
            throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(uri);
        NetworkUtils.configureRequest(url, request);
        headers.forEach(request::header);
        var body = new Body();
        var response = client.sendAsync(request.build(), info -> body);
        long start = System.nanoTime();
        try {
            while (true) {
                if (obsolete.getAsBoolean())
                    throw new IOException("Range already overtaken");
                try {
                    return response.get(waitNanos(start), TimeUnit.NANOSECONDS);
                } catch (TimeoutException ignored) {
                    // Check task cancellation even if no headers have arrived.
                } catch (ExecutionException e) {
                    if (e.getCause() instanceof IOException io)
                        throw io;
                    throw new IOException("HTTP request failed", e.getCause());
                }
            }
        } catch (Throwable failure) {
            response.cancel(true);
            body.close();
            throw failure;
        }
    }

    /// Pulls one batch at a time so both read timeouts and cancellation apply even
    /// on runtimes whose built-in HTTP input stream ignores thread interruption.
    @NotNullByDefault
    private final class Body extends InputStream implements HttpResponse.BodySubscriber<InputStream> {
        /// Distinct from any empty batch delivered by the HTTP client.
        private static final @Unmodifiable List<ByteBuffer> END = List.of(ByteBuffer.allocate(0));
        /// One outstanding batch plus a terminal marker.
        private final BlockingQueue<@Unmodifiable List<ByteBuffer>> batches = new ArrayBlockingQueue<>(2);
        /// Completion of header processing and subscription setup.
        private final CompletableFuture<InputStream> ready = new CompletableFuture<>();
        /// Subscription, assigned before exposing the body to the reader.
        private volatile @Nullable Flow.Subscription subscription;
        /// Terminal transport failure, if any.
        private volatile @Nullable Throwable error;
        /// Whether further deliveries should be cancelled.
        private volatile boolean closed;
        /// Whether the transport has already delivered the whole response.
        private volatile boolean complete;
        /// Buffers left in the current batch.
        private Iterator<ByteBuffer> buffers = List.<ByteBuffer>of().iterator();
        /// Buffer currently being copied into the caller's array.
        private ByteBuffer current = ByteBuffer.allocate(0);
        /// Whether the reader consumed the terminal marker.
        private boolean eof;

        /// Returns a stream once the HTTP client has installed the subscription.
        @Override
        public CompletionStage<InputStream> getBody() {
            return ready;
        }

        /// Starts delivery unless the request was cancelled while waiting for headers.
        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            if (closed) {
                subscription.cancel();
                return;
            }
            ready.complete(this);
        }

        /// Delivers a batch requested by the reader.
        @Override
        public void onNext(@Unmodifiable List<ByteBuffer> item) {
            batches.add(item);
        }

        /// Preserves previously delivered bytes before reporting a transport failure.
        @Override
        public void onError(Throwable throwable) {
            error = throwable;
            ready.completeExceptionally(throwable);
            batches.add(END);
        }

        /// Signals end of input after the last batch.
        @Override
        public void onComplete() {
            complete = true;
            batches.add(END);
        }

        /// Reads one unsigned byte, or -1 at end of input.
        @Override
        public int read() throws IOException {
            byte[] single = new byte[1];
            return read(single, 0, 1) < 0 ? -1 : single[0] & 0xff;
        }

        /// Reads up to one buffer, requesting more data only after consuming the last batch.
        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, bytes.length);
            if (length == 0)
                return 0;
            while (!current.hasRemaining()) {
                if (eof)
                    return -1;
                if (!buffers.hasNext()) {
                    Objects.requireNonNull(subscription).request(1);
                    long start = System.nanoTime();
                    @Nullable @Unmodifiable List<ByteBuffer> batch;
                    try {
                        do {
                            batch = batches.poll(waitNanos(start), TimeUnit.NANOSECONDS);
                        } while (batch == null);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new CancellationException("Interrupted during HTTP read");
                    }
                    if (batch == END) {
                        if (error != null)
                            throw new IOException("HTTP response failed", error);
                        eof = true;
                        return -1;
                    }
                    buffers = batch.iterator();
                    continue;
                }
                current = buffers.next();
            }
            int n = Math.min(length, current.remaining());
            current.get(bytes, offset, n);
            return n;
        }

        /// Cancels any unread remainder without waiting for the server to send it.
        @Override
        public void close() {
            if (closed)
                return;
            closed = true;
            ready.cancel(false);
            @Nullable Flow.Subscription active = subscription;
            if (active != null && !complete)
                active.cancel();
        }
    }
}
