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

    /// Number of retries for candidates without an explicit retry count.
    protected static final int DEFAULT_RETRY = 5;

    /// Candidate sources in attempt order.
    protected final DownloadCandidates candidates;
    /// Repository used for cache lookups and publication.
    protected CacheRepository repository = CacheRepository.getInstance();
    /// Execution supplying cancellation to synchronous cache hooks. Cleared on exit
    /// so a retained child task cannot keep its execution tree alive.
    private @Nullable TaskExecutionContext activeExecution;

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
    ///
    /// @param cachedFile the cached file or local candidate
    /// @param contentType the stored Content-Type, or an empty string when unavailable
    /// @throws IOException if the file cannot be used and a download should be attempted
    protected abstract T useCachedResult(Path cachedFile, String contentType) throws IOException;

    /// Checks for cancellation from a synchronous download hook, including when
    /// this task is running as a child. Has no effect outside the task body.
    final void checkCancellation() {
        if (activeExecution != null)
            activeExecution.checkCancellation();
    }

    /// Consumes a cache entry selected by a URL, ETag, or BMCLAPI hash.
    private T useRemoteCachedResult(WebURL url, CacheRepository.CachedResponse cache) throws IOException {
        checkCancellation();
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
    /// @throws IOException if the sink cannot be opened
    protected abstract Context<T> getContext(@Nullable UrlResponseInfo response) throws IOException;

    /// Returns the result of a cache hit or a completed download.
    ///
    /// @throws DownloadException if all candidates fail
    /// @throws InterruptedException if interrupted while waiting for a permit or retry,
    ///         or if cancellation is detected during a transfer or before an attempt
    /// @throws CancellationException if the execution context, a download hook, or a response
    ///         sink signals cancellation, in which case no further attempts are made
    @Override
    public T execute(TaskExecutionContext execution) throws Exception {
        activeExecution = execution;
        try {
            return fetch(execution);
        } finally {
            activeExecution = null;
        }
    }

    /// Tries the local cache before downloading from the candidate sources.
    private T fetch(TaskExecutionContext execution) throws Exception {
        execution.checkCancellation();
        @Nullable Path cached = findCachedFile();
        if (cached != null) {
            try {
                execution.checkCancellation();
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

    /// Returns whether `eTag` is a strong entity-tag as defined by RFC 9110.
    @VisibleForTesting
    @Contract(value = "null -> false", pure = true)
    static boolean isStrongETag(@Nullable String eTag) {
        return UrlResponseInfo.isEntityTag(eTag) && !eTag.startsWith("W/");
    }

    /// Tracks a partial transfer and its range validators.
    private static final class HttpResumeContext {
        /// Byte offsets and total length of a partial response.
        private static final Pattern CONTENT_RANGE_PATTERN = Pattern.compile("bytes ([0-9]+)-([0-9]+)/([0-9]+)");

        /// Tracks only unencoded responses with a known length and a usable range validator.
        static @Nullable HttpResumeContext of(UrlResponseInfo response, long contentLength, ContentEncoding encoding) {
            if (response.responseCode() != HttpURLConnection.HTTP_OK || contentLength <= 0 || encoding != ContentEncoding.IDENTITY)
                return null;

            if (!response.headers().firstValue("accept-ranges").orElse("bytes").equalsIgnoreCase("bytes"))
                return null;

            @Nullable String tag = response.headers().firstValue("etag").filter(StringUtils::isNotBlank).orElse(null);
            @Nullable String ifRange = isStrongETag(tag) ? tag : response.headers().firstValue("last-modified").orElse(null);
            return StringUtils.isBlank(ifRange) ? null : new HttpResumeContext(response, contentLength, tag, ifRange);
        }

        /// Final URL of the partial response.
        private final WebURL url;
        /// Cache entry observed before the partial transfer began.
        private final @Nullable CacheSnapshot cacheSnapshot;
        /// Expected byte count of the complete response.
        private final long contentLength;
        /// The original tag must match even when too weak to use for If-Range.
        private final @Nullable String entityTag;
        /// Strong ETag or, when unavailable, the original Last-Modified date.
        private final String ifRange;

        /// Bytes successfully appended to the current sink.
        long written;

        /// Records the original response URL and its range validators.
        private HttpResumeContext(UrlResponseInfo response, long contentLength, @Nullable String entityTag, String ifRange) {
            this.url = CacheRepository.remoteCacheKey(response.url());
            this.cacheSnapshot = response.cacheSnapshot();
            this.contentLength = contentLength;
            this.entityTag = entityTag;
            this.ifRange = ifRange;
        }

        /// Accepts only the remaining range of the original representation.
        boolean canResume(UrlResponseInfo response) throws IOException {
            if (response.responseCode() != HttpURLConnection.HTTP_PARTIAL)
                return false;
            if (ContentEncoding.fromHeaders(response.headers()) != ContentEncoding.IDENTITY)
                return false;
            if (response.headers().firstValueAsLong("content-length").orElse(-1L) != contentLength - written)
                return false;
            if (entityTag != null && !entityTag.equals(response.headers().firstValue("etag").orElse(null)))
                return false;
            if (!isStrongETag(entityTag) && !ifRange.equals(response.headers().firstValue("last-modified").orElse(null)))
                return false;

            String contentRange = response.headers().firstValue("content-range").orElse("");
            Matcher matcher = CONTENT_RANGE_PATTERN.matcher(contentRange);
            if (!matcher.matches())
                return false;

            try {
                return Long.parseLong(matcher.group(1)) == written
                        && Long.parseLong(matcher.group(2)) == contentLength - 1
                        && Long.parseLong(matcher.group(3)) == contentLength;
            } catch (NumberFormatException e) {
                return false;
            }
        }

        /// Returns whether a range request can continue a partially written response.
        boolean hasPartialContent() {
            return written > 0 && written < contentLength;
        }
    }

    /// Copies the decoded response to the sink, closing the input and reporting cancellation as an interruption.
    private void download(TaskExecutionContext execution, Context<T> context, InputStream inputStream,
                          long contentLength, ContentEncoding contentEncoding) throws IOException, InterruptedException {
        try (var counter = new CounterInputStream(inputStream);
             var input = contentEncoding.wrap(counter)) {
            long lastDownloaded = 0L;
            TaskProgress progress = execution.progress();
            byte[] buffer = new byte[IOUtils.DEFAULT_BUFFER_SIZE];
            while (true) {
                if (execution.isCancelled()) break;

                int len = input.read(buffer);
                if (len == -1 || execution.isCancelled()) break;

                try {
                    context.write(buffer, 0, len);
                } catch (IOException | RuntimeException e) {
                    context.resume = null;
                    throw e;
                }

                if (context.resume != null)
                    context.resume.written += len;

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

    /// Returns a valid content hash advertised by a BMCLAPI response.
    protected static @Nullable String bmclapiHash(UrlResponseInfo response) {
        return response.bmclapiHash();
    }

    /// Looks up a body identified by a conditional response or a BMCLAPI hash, including on redirects.
    private @Nullable CacheRepository.CachedResponse findCachedResponse(UrlResponseInfo response, @Nullable String redirectHash) {
        int code = response.responseCode();
        if (code == HttpURLConnection.HTTP_NOT_MODIFIED) {
            @Nullable var revalidated = repository.getRevalidatedResponse(response, this::checkCancellation);
            if (revalidated != null)
                return revalidated;
        } else if (code != HttpURLConnection.HTTP_OK && !(code >= 300 && code <= 308 && code != 306)) {
            return null;
        }

        @Nullable String hash = bmclapiHash(response);
        if (hash == null || !supportsHashLookup(hash))
            return null;
        if (redirectHash != null && !redirectHash.equalsIgnoreCase(hash))
            return null;
        if (code == HttpURLConnection.HTTP_NOT_MODIFIED && response.cacheSnapshot() != null
                && hash.equalsIgnoreCase(response.cacheSnapshot().hash()))
            return null;
        @Nullable Path file = repository.findCachedFile(CacheRepository.SHA1, hash, this::checkCancellation);
        return file == null ? null : new CacheRepository.CachedResponse(file, response.contentType(), CacheSnapshot.MISS);
    }

    /// Downloads an HTTP candidate, following HTTP(S) redirects and retrying recoverable failures.
    private T downloadHttp(TaskExecutionContext execution, WebURL url, int retry, Duration connectTimeout,
                           Duration readTimeout) throws DownloadException, InterruptedException {
        boolean checkETag = shouldCheckETag();
        @Nullable Context<T> context = null;
        @Nullable ArrayList<Exception> exceptions = null;

        try {
            for (int attempts = 0, attemptsLimit = retry + 1; attempts < attemptsLimit; attempts++) {
                if (execution.isCancelled()) {
                    throw new InterruptedException();
                }

                @Nullable List<WebURL> redirects = null;
                try {
                    boolean started = false;
                    WebURL currentURI = url;
                    @Nullable String redirectHash = null;
                    @Nullable CacheSnapshot retryWithoutValidators = null;
                    @Nullable HttpResumeContext resume = context == null ? null : context.resume;
                    while (true) {
                        execution.checkCancellation();
                        WebURL key = CacheRepository.remoteCacheKey(currentURI);
                        @Nullable CacheSnapshot snapshot = retryWithoutValidators;
                        @Unmodifiable Map<String, String> validators = Map.of();
                        boolean resumeRequested = resume != null && resume.url.equals(key);
                        if (resumeRequested) {
                            snapshot = resume.cacheSnapshot;
                        } else if (checkETag && snapshot == null) {
                            @Nullable var fresh = repository.getCachedResponse(key, this::checkCancellation);
                            snapshot = fresh == null ? repository.snapshot(key) : fresh.snapshot();
                            // A redirect can identify newer content than the target's URL entry.
                            boolean matches = redirectHash == null || redirectHash.equalsIgnoreCase(snapshot.hash());
                            if (matches && fresh != null) {
                                try {
                                    return useRemoteCachedResult(url, fresh);
                                } catch (IOException e) {
                                    // A 304 cannot fix a fresh body rejected by the caller.
                                    LOG.warning("Unable to use cached file for " + NetworkUtils.dropQuery(currentURI), e);
                                }
                            } else if (matches) {
                                validators = snapshot.validators();
                            }
                        }

                        if (!started) {
                            beforeDownload(url);
                            execution.progress().update(0);
                            started = true;
                        }

                        HttpURLConnection connection = NetworkUtils.createHttpConnection(currentURI);
                        boolean consumed = false;
                        try {
                            connection.setConnectTimeout((int) connectTimeout.toMillis());
                            connection.setReadTimeout((int) readTimeout.toMillis());
                            connection.setRequestProperty("accept-encoding", "gzip");
                            if (resumeRequested) {
                                connection.setRequestProperty("range", "bytes=" + resume.written + "-");
                                connection.setRequestProperty("if-range", resume.ifRange);
                            } else {
                                validators.forEach(connection::setRequestProperty);
                            }
                            UrlResponseInfo response = UrlResponseInfo.of(connection, snapshot);
                            int code = response.responseCode();
                            if (code == HttpURLConnection.HTTP_NOT_MODIFIED && validators.isEmpty())
                                throw new ResponseCodeException(url, code);

                            @Nullable var cached = findCachedResponse(response, redirectHash);
                            if (cached != null) {
                                try {
                                    T result = useRemoteCachedResult(url, cached);
                                    // A 200 served by hash still replaces the observed URL's cache policy.
                                    if (code == HttpURLConnection.HTTP_OK && snapshot != null)
                                        tryCache(() -> repository.cacheRemoteFile(response, cached.file(), this::checkCancellation));
                                    return result;
                                } catch (IOException e) {
                                    LOG.warning("Unable to use cached file for " + NetworkUtils.dropQuery(url), e);
                                }
                            }
                            if (code == HttpURLConnection.HTTP_NOT_MODIFIED) {
                                // A rejected 304 may have evicted the entry. Never adopt a concurrent writer's snapshot.
                                retryWithoutValidators = cached == null ? CacheSnapshot.MISS : cached.snapshot();
                                continue;
                            }
                            retryWithoutValidators = null;

                            if (code >= 300 && code <= 308 && code != 306) {
                                if (redirects == null) {
                                    redirects = new ArrayList<>();
                                } else if (redirects.size() >= 20) {
                                    throw new IOException("Too many redirects");
                                }

                                @Nullable String location = connection.getHeaderField("Location");
                                if (StringUtils.isBlank(location))
                                    throw new IOException("Redirected to an empty location");

                                WebURL target = currentURI.resolve(location);
                                redirects.add(target);

                                if (!NetworkUtils.isHttpUri(target))
                                    throw new IOException("Redirected to non-HTTP URL: " + target);

                                if (redirectHash == null)
                                    redirectHash = bmclapiHash(response);
                                currentURI = target;
                                continue;
                            }

                            if (resumeRequested && code != HttpURLConnection.HTTP_OK && (code == 416 || code / 100 == 2)) {
                                if (!resume.canResume(response)) {
                                    // Restart without charging a rejected range against the retry limit.
                                    IOUtils.closeQuietly(context);
                                    context = null;
                                    attemptsLimit++;
                                    break;
                                }
                                LOG.info("Resuming " + resume.url + " from " + resume.written);
                            } else {
                                if (code / 100 == 4)
                                    throw new FileNotFoundException(url.toString());
                                if (code / 100 != 2 || code == HttpURLConnection.HTTP_PARTIAL)
                                    throw new ResponseCodeException(url, code);

                                IOUtils.closeQuietly(context);
                                context = null;
                                context = getContext(response);
                            }

                            long length = response.headers().firstValueAsLong("content-length").orElse(-1L);
                            var encoding = ContentEncoding.fromHeaders(response.headers());
                            if (context.resume == null)
                                context.resume = HttpResumeContext.of(response, length, encoding);
                            download(execution, context, connection.getInputStream(), length, encoding);
                            consumed = true;
                            try (Context<T> completed = context) {
                                context = null;
                                return completed.finish(execution::checkCancellation);
                            }
                        } finally {
                            if (!consumed)
                                closeHttpConnection(connection);
                        }
                    }
                } catch (InterruptedException | CancellationException e) {
                    throw e;
                } catch (FileNotFoundException ex) {
                    LOG.warning("Failed to download " + url + ", not found" + (redirects == null ? "" : ", redirects: " + redirects), ex);
                    throw toDownloadException(url, ex, exceptions); // we will not try this URL again
                } catch (Exception ex) {
                    if (context != null && (context.resume == null || !context.resume.hasPartialContent())) {
                        IOUtils.closeQuietly(context, ex);
                        context = null;
                    }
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
                try (Context<T> context = getContext(null)) {
                    long length = conn.getContentLengthLong();
                    var encoding = ContentEncoding.fromConnection(conn);
                    download(execution, context, conn.getInputStream(), length, encoding);
                    return context.finish(execution::checkCancellation);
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
    /// The downloader calls [#finish(Runnable)] at most once, only after reading the entire body.
    /// It closes the sink on success, failure, or abandonment, including when `finish` throws.
    ///
    /// @param <R> the result produced by a completed response
    protected abstract static class Context<R extends @Nullable Object> implements Closeable {
        /// Range metadata is valid only while the sink accepts writes.
        private @Nullable HttpResumeContext resume;

        /// Appends `len` bytes starting at `offset`. The downloader may reuse the buffer
        /// as soon as this method returns. A write failure prevents resumption of this sink.
        ///
        /// @throws IOException if the bytes cannot be written
        public abstract void write(byte[] buffer, int offset, int len) throws IOException;

        /// Commits the response and returns a result that remains usable after [#close()].
        ///
        /// @throws IOException if validation or publication fails
        public abstract R finish() throws IOException;

        /// Checks for cancellation before committing the response. Sinks with long-running
        /// validation may repeat the check until publication starts.
        ///
        /// @throws CancellationException if the check detects cancellation
        /// @throws IOException if validation or publication fails
        R finish(Runnable checkCancellation) throws IOException {
            checkCancellation.run();
            return finish();
        }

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
