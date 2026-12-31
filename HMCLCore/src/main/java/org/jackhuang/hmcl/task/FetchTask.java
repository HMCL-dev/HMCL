// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.glavo.url.WebURL;
import org.jackhuang.hmcl.download.CacheRepository;
import org.jackhuang.hmcl.download.DownloadCandidate;
import org.jackhuang.hmcl.download.DownloadCandidates;
import org.jackhuang.hmcl.event.Event;
import org.jackhuang.hmcl.event.EventManager;
import org.jackhuang.hmcl.util.*;
import org.jackhuang.hmcl.util.function.ExceptionalRunnable;
import org.jackhuang.hmcl.util.io.*;
import org.jackhuang.hmcl.util.io.UrlResponseInfo.CacheSnapshot;
import org.jetbrains.annotations.*;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.URLConnection;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.jackhuang.hmcl.util.Lang.*;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Downloads candidate URLs in order, with retries, HTTP caching, and supported range resumption.
@NotNullByDefault
public abstract class FetchTask<T extends @Nullable Object> extends Task<T> {

    protected static final int DEFAULT_RETRY = 5;

    protected final DownloadCandidates candidates;
    protected CacheRepository repository = CacheRepository.getInstance();

    /// Creates a download task that tries the supplied candidates in order.
    public FetchTask(DownloadCandidates candidates) {
        this.candidates = candidates;
    }

    /// Returns the shared executor for downloads.
    @Override
    protected Executor getExecutor() {
        return DOWNLOAD_EXECUTOR;
    }

    /// Selects the repository used for cache lookups and writes.
    public void setCacheRepository(CacheRepository repository) {
        this.repository = repository;
    }

    /// Logs optional cache write failures without discarding a completed download. Interruptions propagate.
    protected static void tryCache(ExceptionalRunnable<IOException> write) {
        try {
            write.run();
        } catch (IOException e) {
            if (Thread.currentThread().isInterrupted()) {
                var cancelled = new CancellationException("Interrupted while caching download");
                cancelled.initCause(e);
                throw cancelled;
            }
            LOG.warning("Failed to cache downloaded response", e);
        }
    }

    /// Invoked before each download attempt, after any cache lookup.
    ///
    /// @param url the candidate URL before redirects
    /// @throws IOException if the attempt cannot be prepared
    protected void beforeDownload(WebURL url) throws IOException {
    }

    /// Reads or installs a cached response and returns the task result.
    protected abstract T useCachedResult(Path cachedFile, String contentType) throws IOException;

    /// Consumes a cache entry selected by a URL, ETag, or BMCLAPI hash.
    private T useRemoteCachedResult(WebURL url, CacheRepository.CachedResponse cache) throws IOException {
        T result = useCachedResult(cache.file(), cache.contentType());
        LOG.info("Using cached file for " + NetworkUtils.dropQuery(url));
        return result;
    }

    /// Returns a cached file usable before the first request, or null on a cache miss.
    protected @Nullable Path findCachedFile() {
        return null;
    }

    /// Returns whether to consult HTTP cache metadata for this download.
    protected boolean shouldCheckETag() {
        return true;
    }

    /// Whether the task can use a body identified only by its hash, even on a redirect.
    protected boolean supportsHashLookup(String sha1) {
        return true;
    }

    /// Opens a sink for a new response. A resumed response continues writing to the same sink.
    ///
    /// @param response HTTP response metadata, or `null` for other protocols
    /// @param checkETag whether to use HTTP cache metadata
    /// @param bmclapiHash the BMCLAPI hash header, or `null` if absent
    /// @throws IOException if the sink cannot be opened
    protected abstract Context<T> getContext(@Nullable UrlResponseInfo response, boolean checkETag,
                                             @Nullable String bmclapiHash) throws IOException;

    /// Returns the result of a cache hit or a completed download.
    ///
    /// @throws DownloadException if all candidates fail
    /// @throws InterruptedException if interrupted while waiting for a permit or retry,
    ///         or if cancellation is detected during a transfer or before an attempt
    /// @throws CancellationException if the execution context, a download hook, or a response
    ///         sink signals cancellation, in which case no further attempts are made
    @Override
    public T execute(TaskExecutionContext execution) throws Exception {
        @Nullable Path cached = findCachedFile();
        if (cached != null) {
            try {
                return useCachedResult(cached, "");
            } catch (IOException e) {
                LOG.warning("Failed to use cached file " + cached, e);
            }
        }
        @Nullable ArrayList<DownloadException> exceptions = null;

        if (SEMAPHORE != null)
            SEMAPHORE.acquire();
        try {
            execution.checkCancellation();
            for (DownloadCandidate candidate : candidates.getCandidates()) {
                @Nullable WebURL url = candidate.url();
                if (url == null) {
                    if (exceptions == null)
                        exceptions = new ArrayList<>();
                    exceptions.add(new DownloadException(candidate.rawUrl(), new MalformedURLException("Invalid URL: " + candidate)));
                    continue;
                }

                int retry = candidate.retry() >= 0 ? candidate.retry() : DEFAULT_RETRY;
                Duration connectTimeout = Objects.requireNonNullElse(candidate.connectTimeout(), NetworkUtils.TIMEOUT);
                Duration readTimeout = Objects.requireNonNullElse(candidate.readTimeout(), NetworkUtils.TIMEOUT);

                try {
                    if (NetworkUtils.isHttpUri(url))
                        return downloadHttp(execution, url, retry, connectTimeout, readTimeout);
                    return downloadNotHttp(execution, url, retry, connectTimeout, readTimeout);
                } catch (DownloadException e) {
                    if (exceptions == null)
                        exceptions = new ArrayList<>();
                    exceptions.add(e);
                }
            }
        } finally {
            if (SEMAPHORE != null)
                SEMAPHORE.release();
        }

        if (exceptions == null) throw new IOException("No download candidates");
        DownloadException last = exceptions.remove(exceptions.size() - 1);
        for (DownloadException exception : exceptions) {
            last.addSuppressed(exception);
        }
        throw last;
    }


    /// Matches an RFC 9110 strong entity-tag (`DQUOTE *etagc DQUOTE`).
    private static final Pattern STRONG_ETAG_PATTERN = Pattern.compile("\"[\\x21\\x23-\\x7E\\x80-\\xFF]*\"");

    /// Returns whether `eTag` is a strong entity-tag as defined by RFC 9110.
    @VisibleForTesting
    @Contract(value = "null -> false", pure = true)
    static boolean isStrongETag(@Nullable String eTag) {
        return eTag != null && STRONG_ETAG_PATTERN.matcher(eTag).matches();
    }

    /// Tracks a partial transfer and its range validators.
    private static final class HttpResumeContext {
        private static final Pattern CONTENT_RANGE_PATTERN = Pattern.compile("bytes ([0-9]+)-([0-9]+)/([0-9]+)");

        static @Nullable FetchTask.HttpResumeContext of(UrlResponseInfo response) throws IOException {
            if (response.responseCode() != HttpURLConnection.HTTP_OK)
                return null;

            var acceptRanges = response.headers().firstValue("accept-ranges");
            if (acceptRanges.isPresent() && !acceptRanges.get().equalsIgnoreCase("bytes"))
                return null;

            var contentEncoding = ContentEncoding.fromHeaders(response.headers());
            if (contentEncoding != ContentEncoding.IDENTITY)
                return null;

            long contentLength = response.headers().firstValueAsLong("content-length").orElse(-1L);
            if (contentLength < 0)
                return null;

            @Nullable String eTag = response.headers().firstValue("etag").orElse(null);
            @Nullable String strongETag = isStrongETag(eTag) ? eTag : null;
            @Nullable String entityTag = StringUtils.isNotBlank(eTag) ? eTag : null;
            @Nullable String lastModified = response.headers().firstValue("last-modified").orElse(null);
            if (strongETag == null && StringUtils.isBlank(lastModified))
                return null;

            return new HttpResumeContext(response, contentLength, strongETag, entityTag, lastModified);
        }

        /// Final URL of the partial response.
        private final WebURL url;
        /// Cache entry observed before the partial transfer began.
        private final @Nullable CacheSnapshot cacheSnapshot;
        private final long contentLength;
        private final @Nullable String strongETag;
        /// Non-blank raw ETag header retained to verify continuity across resumed responses.
        private final @Nullable String entityTag;
        private final @Nullable String lastModified;

        long countUncompressed;

        /// Records the original response URL and its range validators.
        private HttpResumeContext(UrlResponseInfo response, long contentLength, @Nullable String strongETag,
                                  @Nullable String entityTag, @Nullable String lastModified) {
            this.url = CacheRepository.remoteCacheKey(response.url());
            this.cacheSnapshot = response.cacheSnapshot();
            this.contentLength = contentLength;
            this.strongETag = strongETag;
            this.entityTag = entityTag;
            this.lastModified = lastModified;
        }

        String ifRange() {
            return strongETag != null ? strongETag : Objects.requireNonNull(lastModified);
        }

        boolean canResume(int statusCode, UrlResponseInfo response) throws IOException {
            if (statusCode != HttpURLConnection.HTTP_PARTIAL)
                return false;

            var contentEncoding = ContentEncoding.fromHeaders(response.headers());
            if (contentEncoding != ContentEncoding.IDENTITY)
                return false;

            long contentLength = response.headers().firstValueAsLong("content-length").orElse(-1L);
            if (this.contentLength != contentLength + this.countUncompressed)
                return false;

            if (entityTag != null) {
                @Nullable String eTag = response.headers().firstValue("etag").orElse(null);
                if (!entityTag.equals(eTag))
                    return false;
            }

            if (strongETag == null) {
                String lastModified = response.headers().firstValue("last-modified").orElse("");
                if (!Objects.requireNonNull(this.lastModified).equals(lastModified))
                    return false;
            }

            String contentRange = response.headers().firstValue("content-range").orElse("");
            Matcher matcher = CONTENT_RANGE_PATTERN.matcher(contentRange);
            if (!matcher.matches())
                return false;

            try {
                long start = Long.parseLong(matcher.group(1));
                long end = Long.parseLong(matcher.group(2));
                long total = Long.parseLong(matcher.group(3));

                if (start != countUncompressed || end < start || total != this.contentLength)
                    return false;

                return end - start + 1 == contentLength;
            } catch (NumberFormatException e) {
                return false;
            }
        }

        boolean hasPartialContent() {
            return countUncompressed > 0 && countUncompressed < contentLength;
        }
    }

    /// Copies the decoded response to the sink, closing the input and reporting cancellation as an interruption.
    private void download(TaskExecutionContext execution, Context<T> context,
                          @Nullable FetchTask.HttpResumeContext resume, InputStream inputStream,
                          long contentLength,
                          ContentEncoding contentEncoding) throws IOException, InterruptedException {
        try (var counter = new CounterInputStream(inputStream);
             var input = contentEncoding.wrap(counter)) {
            long lastDownloaded = 0L;
            TaskProgress progress = execution.progress();
            byte[] buffer = new byte[IOUtils.DEFAULT_BUFFER_SIZE];
            while (true) {
                if (execution.isCancelled()) break;

                int len = input.read(buffer);
                if (len == -1) break;

                try {
                    context.write(buffer, 0, len);
                } catch (Throwable e) {
                    context.broken = true;
                    throw e;
                }

                if (resume != null)
                    resume.countUncompressed += len;

                if (contentLength >= 0)
                    progress.update(counter.downloaded, contentLength);

                updateDownloadSpeed(counter.downloaded - lastDownloaded);
                lastDownloaded = counter.downloaded;
            }

            if (execution.isCancelled())
                throw new InterruptedException();

            updateDownloadSpeed(counter.downloaded - lastDownloaded);

            if (contentLength >= 0 && counter.downloaded != contentLength)
                throw new IOException("Unexpected file size: " + counter.downloaded + ", expected: " + contentLength);
        }
    }

    /// Downloads an HTTP candidate, following HTTP(S) redirects and retrying recoverable failures.
    private T downloadHttp(TaskExecutionContext execution, WebURL url, int retry, Duration connectTimeout,
                           Duration readTimeout) throws DownloadException, InterruptedException {
        boolean checkETag = shouldCheckETag();
        boolean allowConditional = checkETag;
        if (checkETag) {
            // Handle cache
            try {
                var cache = repository.getCachedResponse(url, true);
                // Once a fresh entry is rejected, a 304 cannot make its contents usable.
                allowConditional = false;
                return useRemoteCachedResult(url, cache);
            } catch (IOException ignored) {
            }
        }

        @Nullable Context<T> context = null;
        @Nullable HttpResumeContext resumeContext = null;
        @Nullable UrlResponseInfo retryAfter304 = null;

        @Nullable ArrayList<Exception> exceptions = null;

        try {
            for (int attempts = 0, attemptsLimit = retry + 1; attempts < attemptsLimit; attempts++) {
                if (execution.isCancelled()) {
                    throw new InterruptedException();
                }

                @Nullable UrlResponseInfo fallback = retryAfter304;
                retryAfter304 = null;
                boolean useETag = allowConditional && fallback == null;
                @Nullable List<WebURL> redirects = null;
                try {
                    beforeDownload(url);
                    execution.progress().update(0);

                    @Nullable HttpURLConnection connection;
                    UrlResponseInfo responseInfo;
                    @Nullable String bmclapiHash;
                    int responseCode;

                    WebURL currentURI = url;
                    boolean resumeRequested;

                    do {
                        connection = NetworkUtils.createHttpConnection(currentURI);
                        connection.setConnectTimeout((int) connectTimeout.toMillis());
                        connection.setReadTimeout((int) readTimeout.toMillis());
                        boolean keepConnection = false;
                        try {
                            connection.setRequestProperty("accept-encoding", "gzip");
                            WebURL key = CacheRepository.remoteCacheKey(currentURI);
                            @Nullable CacheSnapshot snapshot = null;
                            // Only a range request or a 304 fallback continues an earlier request for this URL.
                            resumeRequested = resumeContext != null && resumeContext.hasPartialContent() && resumeContext.url.equals(key);
                            if (resumeRequested) {
                                snapshot = resumeContext.cacheSnapshot;
                                connection.setRequestProperty("range", "bytes=" + resumeContext.countUncompressed + "-");
                                connection.setRequestProperty("if-range", resumeContext.ifRange());
                            } else if (fallback != null && CacheRepository.remoteCacheKey(fallback.url()).equals(key)) {
                                snapshot = fallback.cacheSnapshot();
                            } else if (checkETag) {
                                snapshot = repository.snapshot(key);
                                if (useETag)
                                    snapshot.validators().forEach(connection::setRequestProperty);
                            }
                            responseCode = connection.getResponseCode();
                            responseInfo = UrlResponseInfo.of(connection, snapshot);

                            bmclapiHash = responseInfo.headers().firstValue("x-bmclapi-hash").orElse(null);
                            if (responseCode != HttpURLConnection.HTTP_NOT_MODIFIED && DigestUtils.isSha1Digest(bmclapiHash)
                                    && supportsHashLookup(bmclapiHash)) {
                                @Nullable Path cache = repository.findCachedFile(CacheRepository.SHA1, bmclapiHash);
                                if (cache != null) {
                                    try {
                                        return useRemoteCachedResult(url, new CacheRepository.CachedResponse(cache, responseInfo.contentType()));
                                    } catch (IOException e) {
                                        // The current response may still contain the requested file or a redirect.
                                        LOG.warning("Unable to use BMCLAPI cache for " + NetworkUtils.dropQuery(url), e);
                                    }
                                }
                            }

                            if (responseCode >= 300 && responseCode <= 308 && responseCode != 306 && responseCode != 304) {
                                if (redirects == null) {
                                    redirects = new ArrayList<>();
                                } else if (redirects.size() >= 20) {
                                    throw new IOException("Too much redirects");
                                }

                                @Nullable String location = connection.getHeaderField("Location");
                                if (StringUtils.isBlank(location))
                                    throw new IOException("Redirected to an empty location");

                                WebURL target = currentURI.resolve(location);
                                redirects.add(target);

                                if (!NetworkUtils.isHttpUri(target))
                                    throw new IOException("Redirected to non-HTTP URL: " + target);

                                currentURI = target;
                            } else {
                                keepConnection = true;
                                break;
                            }
                        } finally {
                            if (!keepConnection && connection != null) {
                                closeHttpConnection(connection);
                                connection = null;
                            }
                        }
                    } while (true);

                    @Nullable InputStream inputStream = null;
                    boolean responseBodyConsumed = false;
                    try {
                        if (resumeRequested && responseCode == 416) {
                            resumeContext = null;
                            IOUtils.closeQuietly(context);
                            context = null;
                            attemptsLimit++;
                            continue;
                        }

                        if (useETag && !resumeRequested && responseCode == HttpURLConnection.HTTP_NOT_MODIFIED) {
                            @Nullable var cache = repository.getRevalidatedResponse(responseInfo);
                            if (cache != null) {
                                try {
                                    return useRemoteCachedResult(url, cache);
                                } catch (IOException e) {
                                    LOG.warning("Unable to use cached file for " + NetworkUtils.dropQuery(url), e);
                                }
                            }
                            // A different entry may now own this URL. Retry without invalidating it.
                            retryAfter304 = responseInfo;
                            attemptsLimit++;
                            continue;
                        } else if (responseCode / 100 == 4) {
                            throw new FileNotFoundException(url.toString());
                        } else if (responseCode / 100 != 2) {
                            throw new ResponseCodeException(url, responseCode);
                        }

                        long contentLength = responseInfo.headers().firstValueAsLong("content-length").orElse(-1L);
                        var contentEncoding = ContentEncoding.fromHeaders(responseInfo.headers());

                        if (context != null && resumeRequested && responseCode != HttpURLConnection.HTTP_OK) {
                            if (resumeContext.canResume(responseCode, responseInfo)) {
                                // Resume download
                                LOG.info("Resuming " + resumeContext.url + " from " + resumeContext.countUncompressed);
                            } else {
                                // Failed to resume download, so we will retry from the beginning
                                resumeContext = null;
                                IOUtils.closeQuietly(context);
                                context = null;
                                attemptsLimit++;
                                continue;
                            }
                        } else {
                            IOUtils.closeQuietly(context);
                            context = null;
                            resumeContext = null;
                            context = getContext(responseInfo, checkETag, bmclapiHash);
                            resumeContext = HttpResumeContext.of(responseInfo);
                        }

                        try {
                            inputStream = connection.getInputStream();
                            download(execution, context,
                                    resumeContext, inputStream,
                                    contentLength,
                                    contentEncoding);
                            inputStream = null;
                            responseBodyConsumed = true;
                        } catch (IOException | InterruptedException | RuntimeException | Error e) {
                            if (context.broken) {
                                IOUtils.closeQuietly(context, e);
                                context = null;
                                resumeContext = null;
                            }
                            throw e;
                        }
                        try (Context<T> completed = context) {
                            context = null;
                            resumeContext = null;
                            return completed.finish();
                        }
                    } finally {
                        IOUtils.closeQuietly(inputStream);
                        if (connection != null && !responseBodyConsumed)
                            closeHttpConnection(connection);
                    }
                } catch (InterruptedException | CancellationException e) {
                    throw e;
                } catch (FileNotFoundException ex) {
                    LOG.warning("Failed to download " + url + ", not found" + (redirects == null ? "" : ", redirects: " + redirects), ex);
                    throw toDownloadException(url, ex, exceptions); // we will not try this URL again
                } catch (Exception ex) {
                    if (exceptions == null)
                        exceptions = new ArrayList<>();

                    exceptions.add(ex);

                    LOG.warning("Failed to download " + url + ", repeat times: " + attempts + (redirects == null ? "" : ", redirects: " + redirects), ex);

                    if (attempts < attemptsLimit - 1) {
                        // Wait for a while before retrying
                        Thread.sleep(200);
                    }
                }
            }
        } finally {
            if (context != null) {
                try {
                    context.close();
                } catch (IOException e) {
                    LOG.warning("Failed to close context for " + NetworkUtils.dropQuery(url), e);
                }
            }
        }

        throw toDownloadException(url, null, exceptions);
    }

    /// Disconnects an HTTP URL connection whose response body will not be consumed.
    private static void closeHttpConnection(HttpURLConnection connection) {
        IOUtils.closeQuietly(connection.getErrorStream());
        connection.disconnect();
    }

    /// Downloads a non-HTTP candidate through its installed URL handler, retrying I/O failures.
    private T downloadNotHttp(TaskExecutionContext execution, WebURL url, int retry, Duration connectTimeout,
                              Duration readTimeout) throws DownloadException, InterruptedException {
        @Nullable ArrayList<Exception> exceptions = null;
        for (int attempts = 0, attemptsLimit = retry + 1; attempts < attemptsLimit; attempts++) {
            if (execution.isCancelled()) {
                throw new InterruptedException();
            }

            try {
                beforeDownload(url);
                execution.progress().update(0);

                URLConnection conn = NetworkUtils.createConnection(url);
                conn.setConnectTimeout((int) connectTimeout.toMillis());
                conn.setReadTimeout((int) readTimeout.toMillis());
                try (Context<T> context = getContext(null, false, null)) {
                    download(execution, context,
                            null, conn.getInputStream(),
                            conn.getContentLengthLong(),
                            ContentEncoding.fromConnection(conn));
                    return context.finish();
                }
            } catch (InterruptedException | CancellationException e) {
                throw e;
            } catch (FileNotFoundException ex) {
                LOG.warning("Failed to download " + url + ", not found", ex);

                throw toDownloadException(url, ex, exceptions); // we will not try this URL again
            } catch (Exception ex) {
                if (exceptions == null)
                    exceptions = new ArrayList<>();

                exceptions.add(ex);
                LOG.warning("Failed to download " + url + ", repeat times: " + attempts, ex);
            }
        }

        throw toDownloadException(url, null, exceptions);
    }

    /// Wraps the final failure and attaches preceding failures as suppressed exceptions.
    private static DownloadException toDownloadException(WebURL url, @Nullable Exception last, @Nullable ArrayList<Exception> exceptions) {
        if (exceptions == null || exceptions.isEmpty()) {
            return new DownloadException(url, last != null
                    ? last
                    : new IOException("No exceptions"));
        } else {
            if (last == null)
                last = exceptions.remove(exceptions.size() - 1);

            for (Exception e : exceptions) {
                last.addSuppressed(e);
            }
            return new DownloadException(url, last);
        }
    }

    private static final Timer timer = new Timer("DownloadSpeedRecorder", true);
    private static final AtomicLong downloadSpeed = new AtomicLong(0L);
    public static final EventManager<SpeedEvent> SPEED_EVENT = new EventManager<>();

    static {
        timer.schedule(new TimerTask() {
            @Override
            public void run() {
                SPEED_EVENT.fireEvent(new SpeedEvent(SPEED_EVENT, downloadSpeed.getAndSet(0)));
            }
        }, 0, 1000);
    }

    private static void updateDownloadSpeed(long speed) {
        downloadSpeed.addAndGet(speed);
    }

    private static final class CounterInputStream extends FilterInputStream {
        long downloaded;

        CounterInputStream(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            int b = in.read();
            if (b >= 0)
                downloaded++;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = in.read(b, off, len);
            if (n >= 0)
                downloaded += n;
            return n;
        }
    }

    public static class SpeedEvent extends Event {
        private final long speed;

        public SpeedEvent(Object source, long speed) {
            super(source);

            this.speed = speed;
        }

        /**
         * Download speed in byte/sec.
         *
         * @return download speed
         */
        public long getSpeed() {
            return speed;
        }

        @Override
        public String toString() {
            return new ToStringBuilder(this).append("speed", speed).toString();
        }
    }

    /// Receives the decoded bytes of a response, possibly across multiple requests.
    /// The downloader calls [#finish()] at most once, only after reading the entire body.
    /// It closes the sink on success, failure, or abandonment, including when `finish` throws.
    ///
    /// @param <R> the result produced by a completed response
    protected abstract static class Context<R extends @Nullable Object> implements Closeable {
        /// Marks a sink that has failed during a write and cannot resume.
        private boolean broken;

        /// Appends `len` bytes starting at `offset`. The downloader may reuse the buffer
        /// as soon as this method returns. A write failure prevents resumption of this sink.
        ///
        /// @throws IOException if the bytes cannot be written
        public abstract void write(byte[] buffer, int offset, int len) throws IOException;

        /// Commits the response and returns a result that remains usable after [#close()].
        ///
        /// @throws IOException if validation or publication fails
        public abstract R finish() throws IOException;

        /// Releases temporary resources without committing the response.
        ///
        /// @implSpec The default implementation does nothing.
        @Override
        public void close() throws IOException {
        }
    }

    public static int DEFAULT_CONCURRENCY = Math.min(Runtime.getRuntime().availableProcessors() * 4, 64);

    /// The configured download limit shared by the settings thread and download batches.
    private static volatile int downloadExecutorConcurrency = DEFAULT_CONCURRENCY;

    // For Java 21 or later, DOWNLOAD_EXECUTOR dispatches tasks to virtual threads, and concurrency is controlled by SEMAPHORE.
    // For versions earlier than Java 21, DOWNLOAD_EXECUTOR is a ThreadPoolExecutor, SEMAPHORE is null, and concurrency is controlled by the thread pool size.

    private static final ExecutorService DOWNLOAD_EXECUTOR;
    private static final @Nullable Semaphore SEMAPHORE;

    static {
        ExecutorService executorService = Schedulers.newVirtualThreadPerTaskExecutor("Download");
        if (executorService != null) {
            DOWNLOAD_EXECUTOR = executorService;
            SEMAPHORE = new Semaphore(DEFAULT_CONCURRENCY);
        } else {
            DOWNLOAD_EXECUTOR = threadPool("Download", true, downloadExecutorConcurrency, 10, TimeUnit.SECONDS);
            SEMAPHORE = null;
        }
    }

    @FXThread
    public static void setDownloadExecutorConcurrency(int concurrency) {
        concurrency = Math.max(concurrency, 1);

        int prevDownloadExecutorConcurrency = downloadExecutorConcurrency;
        int change = concurrency - prevDownloadExecutorConcurrency;
        if (change == 0)
            return;

        downloadExecutorConcurrency = concurrency;
        if (SEMAPHORE != null) {
            if (change > 0) {
                SEMAPHORE.release(change);
            } else {
                int permits = -change;
                if (!SEMAPHORE.tryAcquire(permits)) {
                    Schedulers.io().execute(() -> {
                        try {
                            for (int i = 0; i < permits; i++) {
                                SEMAPHORE.acquire();
                            }
                        } catch (InterruptedException e) {
                            throw new AssertionError("Unreachable", e);
                        }
                    });
                }
            }
        } else {
            var downloadExecutor = (ThreadPoolExecutor) DOWNLOAD_EXECUTOR;

            if (downloadExecutor.getMaximumPoolSize() <= concurrency) {
                downloadExecutor.setMaximumPoolSize(concurrency);
                downloadExecutor.setCorePoolSize(concurrency);
            } else {
                downloadExecutor.setCorePoolSize(concurrency);
                downloadExecutor.setMaximumPoolSize(concurrency);
            }
        }
    }

    /// Returns the current limit on concurrent downloads.
    public static int getDownloadExecutorConcurrency() {
        return downloadExecutorConcurrency;
    }

    private static volatile boolean initialized = false;

    public static void notifyInitialized() {
        initialized = true;
    }

}
