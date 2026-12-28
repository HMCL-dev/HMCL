// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.config.TlsConfig;
import org.apache.hc.client5.http.impl.auth.SystemDefaultCredentialsProvider;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.impl.routing.DefaultRoutePlanner;
import org.apache.hc.client5.http.ssl.DefaultClientTlsStrategy;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.io.SocketConfig;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.io.Closer;
import org.apache.hc.core5.util.Timeout;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.util.Lang;
import org.jackhuang.hmcl.util.io.NetworkUtils;
import org.jackhuang.hmcl.util.io.UrlResponseInfo;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import javax.net.ssl.SSLContext;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.CookieHandler;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpHeaders;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/// Sends cancellable HTTP requests with separate connection and socket read timeouts.
/// The caller controls redirects, retries, decoding and the lifetime of each response.
@NotNullByDefault
final class SplitHttpClient {
    /// Checks cancellation even while a socket is waiting for the first response byte.
    private static final ScheduledThreadPoolExecutor WATCHDOG =
            new ScheduledThreadPoolExecutor(1, Lang.counterThreadFactory("Download cancellation", true));

    static {
        WATCHDOG.setRemoveOnCancelPolicy(true);
    }

    /// Leaves the origin unresolved so the SOCKS server receives its host name.
    private static final DnsResolver SOCKS_RESOLVER = new DnsResolver() {
        /// Returning `null` makes [DnsResolver#resolve(String, int)] build an unresolved address.
        @Override
        public InetAddress @Nullable [] resolve(String host) {
            return null;
        }

        /// Preserves the requested name without a local lookup.
        @Override
        public String resolveCanonicalHostname(String host) {
            return host;
        }
    };

    /// Settings applied when opening sockets, including the launcher's current TLS context.
    ///
    /// @param tls context used for HTTPS
    /// @param connect maximum time to establish a connection, or zero for no timeout
    /// @param read maximum idle time for a socket read, or zero for no timeout
    /// @param socksProxy SOCKS server for every socket in this pool, or `null` for direct and HTTP routes
    @NotNullByDefault
    private record Settings(SSLContext tls, Timeout connect, Timeout read, @Nullable InetSocketAddress socksProxy) {
    }

    /// Shares compatible connections between active transfers and keeps only
    /// the most recently requested pool available after its last response closes.
    @NotNullByDefault
    private static final class Pool {
        /// All live pools, guarded by the class monitor.
        private static final Map<Settings, Pool> POOLS = new HashMap<>();
        /// Last pool selected for a request, guarded by the class monitor.
        private static @Nullable Pool latest;
        /// Keeps socket cleanup off the cancellation thread, with one worker across all settings.
        private static final ScheduledThreadPoolExecutor EVICTOR =
                new ScheduledThreadPoolExecutor(1, Lang.counterThreadFactory("Download connection eviction", true));

        static {
            EVICTOR.setRemoveOnCancelPolicy(true);
        }

        /// Socket settings used by this pool.
        private final Settings settings;
        /// Bounds the number of retained sockets across all origins.
        private final PoolingHttpClientConnectionManager manager;
        /// HTTP/1.1 client. The download scheduler supplies the concurrency limit.
        private final CloseableHttpClient client;
        /// Periodic cleanup of expired idle connections while this pool is live.
        private final ScheduledFuture<?> eviction;
        /// Number of exchanges using the client, guarded by the class monitor.
        private int users;

        /// Opens a pool whose routes, headers and content encodings are controlled by the caller.
        private Pool(Settings settings) {
            this.settings = settings;
            var builder = PoolingHttpClientConnectionManagerBuilder.create();
            var sockets = SocketConfig.custom().setSoTimeout(settings.read());
            if (settings.socksProxy() != null) {
                sockets.setSocksProxyAddress(settings.socksProxy());
                builder.setDnsResolver(SOCKS_RESOLVER);
            }
            manager = builder
                    .setTlsSocketStrategy(new DefaultClientTlsStrategy(settings.tls()))
                    .setDefaultTlsConfig(TlsConfig.custom().setHandshakeTimeout(settings.read()).build())
                    .setDefaultSocketConfig(sockets.build())
                    .setDefaultConnectionConfig(ConnectionConfig.custom()
                            .setConnectTimeout(settings.connect()).setSocketTimeout(settings.read()).build())
                    .build();
            client = HttpClients.custom()
                    .setConnectionManager(manager)
                    .setRoutePlanner(new DefaultRoutePlanner(null))
                    .setDefaultCredentialsProvider(new SystemDefaultCredentialsProvider())
                    .disableCookieManagement().disableAutomaticRetries()
                    .disableRedirectHandling().disableContentCompression()
                    .build();
            eviction = EVICTOR.scheduleWithFixedDelay(manager::closeExpired, 1, 1, TimeUnit.MINUTES);
        }

        /// Reserves one use of a compatible client until [#release()] is called.
        private static synchronized Pool acquire(Settings settings) {
            Pool pool = POOLS.computeIfAbsent(settings, Pool::new);
            if (latest != null && latest != pool && latest.users == 0)
                latest.retire();
            latest = pool;
            // A lower scheduler limit must not block requests that already own
            // reservations, including siblings on which a transfer is waiting.
            int capacity = Math.max(FetchTask.getDownloadExecutorConcurrency(), pool.users + 1);
            if (pool.manager.getMaxTotal() != capacity || pool.manager.getDefaultMaxPerRoute() != capacity) {
                pool.manager.setMaxTotal(capacity);
                pool.manager.setDefaultMaxPerRoute(capacity);
            }
            pool.users++;
            return pool;
        }

        /// Ends one exchange, closing a retired pool after all its requests have finished.
        private void release() {
            synchronized (Pool.class) {
                if (--users == 0 && latest != this)
                    retire();
            }
        }

        /// Drops an unused pool under the class monitor.
        private void retire() {
            POOLS.remove(settings);
            eviction.cancel(false);
            client.close(CloseMode.IMMEDIATE);
        }
    }

    /// Returns a client for one HTTP target or null to retain URLConnection routing
    /// when a URI or proxy selection cannot be represented by a single route.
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
        if (proxies.size() != 1)
            return null;

        var config = RequestConfig.custom().setProtocolUpgradeEnabled(false);
        @Nullable InetSocketAddress socksProxy = null;
        Proxy proxy = proxies.get(0);
        if (proxy.type() != Proxy.Type.DIRECT) {
            if (!(proxy.address() instanceof InetSocketAddress address))
                return null;
            if (proxy.type() == Proxy.Type.SOCKS)
                socksProxy = address;
            else
                config.setProxy(new HttpHost(address.getHostString(), address.getPort()));
        }
        try {
            var settings = new Settings(SSLContext.getDefault(), Timeout.of(connectTimeout), Timeout.of(readTimeout), socksProxy);
            return new SplitHttpClient(url, uri, settings, config.build(), execution);
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("Cannot initialize TLS", e);
        }
    }

    /// Target used for service-specific headers and response metadata.
    private final WebURL url;
    /// Request URI shared by all ranges.
    private final URI uri;
    /// Connection and socket settings for this transfer.
    private final Settings settings;
    /// Route selected for the original request and its ranges.
    private final RequestConfig config;
    /// Task tree whose cancellation stops outstanding network waits.
    private final TaskExecutionContext execution;
    /// Set when an accepted range or the original transfer fails.
    private volatile boolean aborted;

    /// Binds a transfer to a single target, route and cancellation source.
    private SplitHttpClient(WebURL url, URI uri, Settings settings, RequestConfig config, TaskExecutionContext execution) {
        this.url = url;
        this.uri = uri;
        this.settings = settings;
        this.config = config;
        this.execution = execution;
    }

    /// Causes pending exchanges to close on the next cancellation check.
    void abort() {
        aborted = true;
    }

    /// A response whose body owns the connection until closed.
    ///
    /// @param info response status, final target and headers
    /// @param body undecoded stream, which must be closed even when rejecting the response
    @NotNullByDefault
    record Response(UrlResponseInfo info, InputStream body) {
    }

    /// Copies named fields into a case-insensitive snapshot, preserving duplicate values.
    private static HttpHeaders headers(Header[] fields) {
        var map = new TreeMap<String, List<String>>(String.CASE_INSENSITIVE_ORDER);
        for (Header field : fields)
            map.computeIfAbsent(field.getName(), key -> new ArrayList<>()).add(field.getValue());
        return HttpHeaders.of(map, (name, value) -> true);
    }

    /// Waits for headers, abandoning obsolete range proposals before transferring ownership.
    /// The caller must close the returned body to release its connection and cancellation check.
    /// The shared watchdog may query `obsolete` until the body closes. It must not block.
    Response get(Map<String, String> headers, BooleanSupplier obsolete) throws IOException {
        execution.checkCancellation();
        var request = new HttpGet(uri);
        request.setConfig(config);
        NetworkUtils.configureRequest(url, request::setHeader);
        headers.forEach(request::setHeader);
        @Nullable CookieHandler cookies = CookieHandler.getDefault();
        if (cookies != null)
            cookies.get(uri, headers(request.getHeaders()).map()).forEach((name, values) ->
                    values.forEach(value -> request.addHeader(name, value)));

        if (aborted || obsolete.getAsBoolean())
            throw new IOException("HTTP request no longer needed");
        var exchange = new Exchange(request, obsolete);
        @Nullable ClassicHttpResponse response = null;
        try {
            response = exchange.pool.client.executeOpen(null, request, null);
            exchange.waitingForHeaders = false;
            var info = new UrlResponseInfo(response.getCode(), url, headers(response.getHeaders()));
            if (cookies != null)
                cookies.put(uri, info.headers().map());
            @Nullable HttpEntity entity = response.getEntity();
            InputStream content = entity == null ? InputStream.nullInputStream() : entity.getContent();
            long length = entity == null ? 0 : entity.getContentLength();
            return new Response(info, new Body(content, length, response, exchange));
        } catch (Throwable failure) {
            exchange.discard(response);
            throw failure;
        }
    }

    /// Tracks a pending exchange without applying a total deadline to the header block.
    @NotNullByDefault
    private final class Exchange {
        /// Request whose connection can be closed from the watchdog thread.
        private final HttpGet request;
        /// Client reservation held until the exchange completes or is discarded.
        private final Pool pool;
        /// Periodic check retained only while the response is in use.
        private final ScheduledFuture<?> check;
        /// Only pending range proposals can be overtaken by the original writer.
        private volatile boolean waitingForHeaders = true;

        /// Starts monitoring the owning thread and the task's cooperative cancellation flag.
        private Exchange(HttpGet request, BooleanSupplier obsolete) {
            this.request = request;
            Thread owner = Thread.currentThread();
            pool = Pool.acquire(settings);
            try {
                check = WATCHDOG.scheduleWithFixedDelay(() -> {
                    if (aborted || owner.isInterrupted() || execution.isCancelled()
                            || (obsolete.getAsBoolean() && waitingForHeaders))
                        request.cancel();
                }, 100, 100, TimeUnit.MILLISECONDS);
            } catch (Throwable failure) {
                pool.release();
                throw failure;
            }
        }

        /// Stops watching the closed response and releases its client reservation.
        private void release() {
            check.cancel(false);
            pool.release();
        }

        /// Aborts the socket before closing an incomplete response to avoid draining the tail.
        private void discard(@Nullable ClassicHttpResponse response) {
            try {
                request.cancel();
                Closer.closeQuietly(response);
            } finally {
                release();
            }
        }
    }

    /// Returns a fully consumed connection to the pool and discards an unfinished
    /// one without waiting for a shortened interval's unused tail.
    @NotNullByDefault
    private static final class Body extends FilterInputStream {
        /// Response owning the underlying entity.
        private final ClassicHttpResponse response;
        /// Cancellation check and pool reservation for this response.
        private final Exchange exchange;
        /// Bytes left in a fixed-length response, or a negative value until EOF.
        private long remaining;
        /// Whether this response has already been released.
        private boolean closed;

        /// Wraps an undecoded HTTP entity with its known length or a negative sentinel.
        private Body(InputStream content, long length, ClassicHttpResponse response, Exchange exchange) {
            super(content);
            this.remaining = length;
            this.response = response;
            this.exchange = exchange;
        }

        /// Accounts for one consumed byte or the end of an unbounded response.
        @Override
        public int read() throws IOException {
            int value = in.read();
            remaining = value < 0 ? 0 : remaining - 1;
            return value;
        }

        /// Accounts for bytes consumed by a sequential or positional writer.
        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            int count = in.read(bytes, offset, length);
            remaining = count < 0 ? 0 : remaining - count;
            return count;
        }

        /// Releases this exchange once. Cancelling before close prevents implicit draining.
        @Override
        public void close() throws IOException {
            if (closed)
                return;
            closed = true;
            if (remaining != 0) {
                exchange.discard(response);
                return;
            }
            try {
                response.close();
            } finally {
                exchange.release();
            }
        }
    }
}
