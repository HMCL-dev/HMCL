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
import java.net.http.HttpHeaders;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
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

    /// Number of additional attempts when a candidate does not specify a retry limit.
    protected static final int DEFAULT_RETRY = 5;

    /// Sources tried in order until one succeeds.
    protected final DownloadCandidates candidates;
    /// Cache consulted for this task's local and remote lookups.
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

    /// Tracks the byte prefix and validators of a single incomplete HTTP response.
    private static final class HttpResumeContext {
        /// Decimal byte positions and complete representation length of a single range.
        private static final Pattern CONTENT_RANGE_PATTERN = Pattern.compile("bytes ([0-9]+)-([0-9]+)/([0-9]+)");

        /// Returns the state needed for a later range request, or null if the body cannot be resumed.
        static @Nullable HttpResumeContext of(UrlResponseInfo response, long contentLength, ContentEncoding encoding) {
            if (response.responseCode() != HttpURLConnection.HTTP_OK || contentLength <= 0 || encoding != ContentEncoding.IDENTITY)
                return null;

            if (!response.headers().firstValue("accept-ranges").orElse("bytes").equalsIgnoreCase("bytes"))
                return null;

            if (response.headers().allValues("etag").size() > 1)
                return null;
            @Nullable String eTag = response.singleValue("etag");
            @Nullable String strongETag = UrlResponseInfo.isStrongETag(eTag) ? eTag : null;
            @Nullable String entityTag = StringUtils.isNotBlank(eTag) ? eTag : null;
            @Nullable String lastModified = response.singleValue("last-modified");
            if (strongETag == null && (UrlResponseInfo.isEntityTag(eTag) || !canUseDate(response, lastModified)))
                return null;

            return new HttpResumeContext(response, contentLength, strongETag, entityTag, lastModified);
        }

        /// A date used in If-Range must precede the response date by at least one second
        /// and must identify the selected variant (RFC 9110 §§8.8.2.2, 13.1.5).
        private static boolean canUseDate(UrlResponseInfo response, @Nullable String modified) {
            @Nullable String date = response.singleValue("date");
            if (modified == null || date == null || response.headers().allValues("vary").stream().anyMatch(StringUtils::isNotBlank))
                return false;
            try {
                var format = DateTimeFormatter.RFC_1123_DATE_TIME;
                return format.parse(date, Instant::from).isAfter(format.parse(modified, Instant::from));
            } catch (DateTimeException e) {
                return false;
            }
        }

        /// Metadata for the complete representation, including updates from accepted ranges.
        private UrlResponseInfo fullResponse;
        /// Size of the complete unencoded body in bytes.
        private final long contentLength;
        /// Strong entity tag for If-Range, or null when using a date.
        private final @Nullable String strongETag;
        /// Non-blank raw ETag header retained to verify continuity across resumed responses.
        private final @Nullable String entityTag;
        /// Modification date from the initial response, if present.
        private final @Nullable String lastModified;

        /// Number of bytes written successfully to the current sink.
        long written;

        /// Records the response URL, total byte length, and available validators for resumption.
        private HttpResumeContext(UrlResponseInfo response, long contentLength, @Nullable String strongETag,
                                  @Nullable String entityTag, @Nullable String lastModified) {
            this.fullResponse = response;
            this.contentLength = contentLength;
            this.strongETag = strongETag;
            this.entityTag = entityTag;
            this.lastModified = lastModified;
        }

        /// Returns the validator sent alongside the requested byte range.
        String ifRange() {
            return strongETag != null ? strongETag : Objects.requireNonNull(lastModified);
        }

        /// Checks that the response contains exactly the missing suffix of this representation.
        boolean canResume(UrlResponseInfo response) throws IOException {
            if (response.responseCode() != HttpURLConnection.HTTP_PARTIAL)
                return false;

            var contentEncoding = ContentEncoding.fromHeaders(response.headers());
            if (contentEncoding != ContentEncoding.IDENTITY)
                return false;

            long contentLength = response.headers().firstValueAsLong("content-length").orElse(-1L);
            if (contentLength != this.contentLength - written)
                return false;

            if (entityTag != null && !entityTag.equals(response.singleValue("etag")))
                return false;

            if (strongETag == null && (!Objects.equals(lastModified, response.singleValue("last-modified"))
                    || response.headers().allValues("vary").stream().anyMatch(StringUtils::isNotBlank)))
                return false;

            @Nullable String contentRange = response.singleValue("content-range");
            if (contentRange == null)
                return false;
            Matcher matcher = CONTENT_RANGE_PATTERN.matcher(contentRange);
            if (!matcher.matches())
                return false;

            try {
                return Long.parseLong(matcher.group(1)) == written
                        && Long.parseLong(matcher.group(2)) == this.contentLength - 1
                        && Long.parseLong(matcher.group(3)) == this.contentLength;
            } catch (NumberFormatException e) {
                return false;
            }
        }

        /// Returns whether the sink holds a strict, nonempty prefix of the body.
        boolean hasPartialContent() {
            return written > 0 && written < contentLength;
        }

        /// Even strong entity tags need not be unique across different resources.
        boolean canRequestRange(WebURL target) {
            return CacheRepository.remoteCacheKey(fullResponse.url()).equals(CacheRepository.remoteCacheKey(target))
                    && hasPartialContent();
        }

        /// Updates cache metadata from a validated range. The sink still processes the full
        /// body's original length, encoding, and content type (RFC 9111 §§3.2, 3.4).
        void acceptRange(UrlResponseInfo range) {
            Map<String, List<String>> fields = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            fields.putAll(fullResponse.headers().map());
            // Never relax storage restrictions on bytes already received.
            var controls = new ArrayList<>(fullResponse.headers().allValues("cache-control"));
            controls.addAll(range.headers().allValues("cache-control"));
            if (!controls.isEmpty())
                fields.put("cache-control", controls);
            for (String name : List.of("expires", "date", "age", "vary", "etag", "last-modified")) {
                @Unmodifiable List<String> values = range.headers().allValues(name);
                if (!values.isEmpty())
                    fields.put(name, values);
            }
            fullResponse = new UrlResponseInfo(HttpURLConnection.HTTP_OK, fullResponse.url(),
                    HttpHeaders.of(fields, (name, value) -> true), range.requestTimeMillis(), fullResponse.cacheSnapshot());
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
                if (len == -1) break;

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
                    WebURL currentURI = url;
                    @Nullable CacheSnapshot retryWithoutValidators = null;
                    @Nullable HttpResumeContext resume = context == null ? null : context.resume;
                    while (true) {
                        execution.checkCancellation();
                        boolean resumeRequested = resume != null && resume.canRequestRange(currentURI);
                        CacheRepository.@Nullable CacheRequest request = null;
                        @Nullable CacheSnapshot snapshot = retryWithoutValidators;
                        @Unmodifiable Map<String, String> validators = Map.of();
                        if (resumeRequested) {
                            snapshot = resume.fullResponse.cacheSnapshot();
                        } else if (checkETag && snapshot == null) {
                            // Freshness and validators must come from the same entry on each hop.
                            request = repository.snapshot(currentURI);
                            snapshot = request;
                            try {
                                @Nullable var fresh = request.freshResponse();
                                if (fresh != null)
                                    return useRemoteCachedResult(url, fresh);
                                validators = request.validators();
                            } catch (IOException e) {
                                // A 304 cannot repair a fresh body rejected by the consumer.
                                snapshot = request.forRetry();
                                LOG.warning("Unable to use cached file for " + NetworkUtils.dropQuery(currentURI), e);
                            }
                        }

                        if (redirects == null && retryWithoutValidators == null) {
                            beforeDownload(url);
                            execution.progress().update(0);
                        }
                        HttpURLConnection connection = NetworkUtils.createHttpConnection(currentURI);
                        boolean consumed = false;
                        try {
                            connection.setConnectTimeout((int) connectTimeout.toMillis());
                            connection.setReadTimeout((int) readTimeout.toMillis());
                            connection.setRequestProperty("accept-encoding", "gzip");
                            if (resumeRequested) {
                                connection.setRequestProperty("range", "bytes=" + resume.written + "-");
                                connection.setRequestProperty("if-range", resume.ifRange());
                            } else {
                                validators.forEach(connection::setRequestProperty);
                            }
                            UrlResponseInfo response = UrlResponseInfo.of(connection, snapshot);
                            int code = response.responseCode();
                            boolean redirect = NetworkUtils.isRedirect(code);
                            boolean revalidation = code == HttpURLConnection.HTTP_NOT_MODIFIED && !resumeRequested;
                            @Nullable String hash = response.bmclapiHash();
                            if (revalidation) {
                                if (request == null || validators.isEmpty())
                                    throw new ResponseCodeException(url, code);
                                try {
                                    return request.use(response, cached -> useRemoteCachedResult(url, cached));
                                } catch (IOException e) {
                                    LOG.warning("Unable to revalidate " + NetworkUtils.dropQuery(currentURI), e);
                                }
                                // A weak validator may identify different bytes. Try the supplied hash
                                // before requesting a full response without validators for this URL.
                                retryWithoutValidators = request.forRetry();
                                if (hash == null || hash.equalsIgnoreCase(request.hash()))
                                    continue;
                            }

                            if ((code == HttpURLConnection.HTTP_OK || redirect || revalidation) && hash != null && supportsHashLookup(hash)) {
                                @Nullable Path file = snapshot instanceof CacheRepository.CacheRequest captured
                                        ? captured.findCachedFile(hash) : repository.findCachedFile(CacheRepository.SHA1, hash);
                                if (file != null) {
                                    try {
                                        T result = useRemoteCachedResult(url,
                                                new CacheRepository.CachedResponse(file, response.contentType(), CacheSnapshot.MISS));
                                        if (code == HttpURLConnection.HTTP_OK && snapshot != null)
                                            tryCache(() -> repository.recordHashHit(response, file));
                                        return result;
                                    } catch (IOException e) {
                                        LOG.warning("Unable to use BMCLAPI cache for " + NetworkUtils.dropQuery(currentURI), e);
                                    }
                                }
                            }
                            if (revalidation)
                                continue;
                            retryWithoutValidators = null;

                            if (redirect) {
                                if (redirects == null)
                                    redirects = new ArrayList<>();
                                currentURI = NetworkUtils.resolveRedirect(currentURI, connection.getHeaderField("Location"), redirects.size());
                                redirects.add(currentURI);
                                continue;
                            }

                            if (resumeRequested && code != HttpURLConnection.HTTP_OK
                                    && (code == 416 || code == HttpURLConnection.HTTP_NOT_MODIFIED || code / 100 == 2)) {
                                if (!resume.canResume(response)) {
                                    // Restart without charging a rejected range against the retry limit.
                                    IOUtils.closeQuietly(context);
                                    context = null;
                                    attemptsLimit++;
                                    break;
                                }
                                resume.acceptRange(response);
                                LOG.info("Resuming " + response.url() + " from " + resume.written);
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
                                return completed.finish(completed.resume == null ? response : completed.resume.fullResponse);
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
                    return context.finish(null);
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

    /// Daemon timer that samples the aggregate byte count once per second.
    private static final Timer timer = new Timer("DownloadSpeedRecorder", true);
    /// Bytes reported by active downloads since the preceding sample.
    private static final AtomicLong downloadSpeed = new AtomicLong(0L);
    /// Publishes aggregate download samples from the timer thread.
    public static final EventManager<SpeedEvent> SPEED_EVENT = new EventManager<>();

    static {
        timer.schedule(new TimerTask() {
            /// Publishes the completed interval and starts a new byte count.
            @Override
            public void run() {
                SPEED_EVENT.fireEvent(new SpeedEvent(SPEED_EVENT, downloadSpeed.getAndSet(0)));
            }
        }, 0, 1000);
    }

    /// Adds bytes read before decompression to the current sample.
    private static void updateDownloadSpeed(long bytes) {
        downloadSpeed.addAndGet(bytes);
    }

    /// Counts response body bytes returned by reads from the underlying stream.
    private static final class CounterInputStream extends FilterInputStream {
        /// Bytes returned by successful reads.
        long downloaded;

        /// Wraps a response stream and propagates closure to it.
        CounterInputStream(InputStream in) {
            super(in);
        }

        /// {@inheritDoc}
        @Override
        public int read() throws IOException {
            int b = in.read();
            if (b >= 0)
                downloaded++;
            return b;
        }

        /// {@inheritDoc}
        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = in.read(b, off, len);
            if (n >= 0)
                downloaded += n;
            return n;
        }
    }

    /// Reports the aggregate bytes read in a nominal one-second sampling interval.
    public static class SpeedEvent extends Event {
        /// Bytes reported during the interval.
        private final long speed;

        /// Creates a sample for the specified source and byte count.
        public SpeedEvent(Object source, long speed) {
            super(source);

            this.speed = speed;
        }

        /// Returns the byte count for the interval, used as an estimate of bytes per second.
        public long getSpeed() {
            return speed;
        }

        /// {@inheritDoc}
        @Override
        public String toString() {
            return new ToStringBuilder(this).append("speed", speed).toString();
        }
    }

    /// Receives the decoded bytes of a response, possibly across multiple requests.
    /// The downloader calls [#finish(UrlResponseInfo)] at most once, only after reading the entire body.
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
        /// @param response full HTTP response metadata including cache fields from accepted
        ///                 ranges, or null for other protocols
        /// @throws IOException if validation or publication fails
        public abstract R finish(@Nullable UrlResponseInfo response) throws IOException;

        /// Releases temporary resources without committing the response.
        ///
        /// @implSpec The default implementation does nothing.
        @Override
        public void close() throws IOException {
        }
    }

    /// Initial download limit, also used as the default in download settings.
    public static int DEFAULT_CONCURRENCY = Math.min(Runtime.getRuntime().availableProcessors() * 4, 64);

    /// The configured download limit shared by the settings thread and download batches.
    private static volatile int downloadExecutorConcurrency = DEFAULT_CONCURRENCY;

    /// Dispatches downloads to virtual threads when available, otherwise to a bounded thread pool.
    private static final ExecutorService DOWNLOAD_EXECUTOR;
    /// Limits concurrent downloads on virtual threads, or null when the executor enforces the limit.
    private static final @Nullable Semaphore SEMAPHORE;

    static {
        @Nullable ExecutorService executorService = Schedulers.newVirtualThreadPerTaskExecutor("Download");
        if (executorService != null) {
            DOWNLOAD_EXECUTOR = executorService;
            SEMAPHORE = new Semaphore(DEFAULT_CONCURRENCY);
        } else {
            DOWNLOAD_EXECUTOR = threadPool("Download", true, downloadExecutorConcurrency, 10, TimeUnit.SECONDS);
            SEMAPHORE = null;
        }
    }

    /// Sets the shared download limit, clamping it to at least one. Reducing the limit
    /// does not interrupt running transfers and may take effect after they complete.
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

    /// Whether initialization has been reported by the application.
    private static volatile boolean initialized = false;

    /// Records the application's initialization notification.
    public static void notifyInitialized() {
        initialized = true;
    }

}
