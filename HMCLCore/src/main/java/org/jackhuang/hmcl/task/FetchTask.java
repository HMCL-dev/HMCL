// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.glavo.url.WebURL;
import org.jackhuang.hmcl.download.DownloadCandidate;
import org.jackhuang.hmcl.download.DownloadCandidates;
import org.jackhuang.hmcl.event.Event;
import org.jackhuang.hmcl.event.EventManager;
import org.jackhuang.hmcl.util.*;
import org.jackhuang.hmcl.util.io.*;
import org.jetbrains.annotations.*;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.URLConnection;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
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

    /// Invoked before each download attempt, after any cache lookup.
    ///
    /// @param url the candidate URL before redirects
    /// @throws IOException if the attempt cannot be prepared
    protected void beforeDownload(WebURL url) throws IOException {
    }

    /// Reads or installs a cached response and returns the task result.
    protected abstract T useCachedResult(Path cachedFile) throws IOException;

    /// Checks a file selected by HTTP metadata against the task's integrity requirements
    /// before [#useCachedResult(Path)] can publish it. The default accepts any file.
    ///
    /// @throws IOException if the cached file must be rejected in favor of a download
    protected void verifyRemoteCache(Path cachedFile) throws IOException {
    }

    /// Validates and consumes a cache entry selected by a URL, ETag, or BMCLAPI hash.
    private T useRemoteCachedResult(WebURL url, Path cache) throws IOException {
        verifyRemoteCache(cache);
        T result = useCachedResult(cache);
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

    /// Returns the cached representation consumed by [#useCachedResult(Path)].
    protected CacheRepository.BodyType cachedBodyType() {
        return CacheRepository.BodyType.BYTES;
    }

    /// Opens a sink for a new response. A resumed response continues writing to the same sink.
    ///
    /// @param response HTTP response metadata, or `null` for other protocols
    /// @param cacheRequest the snapshot for this response, or null if URL caching is disabled
    /// @throws IOException if the sink cannot be opened
    protected abstract Context<T> getContext(@Nullable UrlResponseInfo response,
                                             CacheRepository.@Nullable CacheRequest cacheRequest) throws IOException;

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
                return useCachedResult(cached);
            } catch (IOException e) {
                LOG.warning("Failed to use cached file " + cached, e);
            }
        }
        boolean checkETag = shouldCheckETag();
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
                        return downloadHttp(execution, url, retry, connectTimeout, readTimeout, checkETag);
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
        long countUncompressed;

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
            if (response.responseCode() != HttpURLConnection.HTTP_PARTIAL || !fullResponse.url().equals(response.url()))
                return false;

            var contentEncoding = ContentEncoding.fromHeaders(response.headers());
            if (contentEncoding != ContentEncoding.IDENTITY)
                return false;

            long contentLength = response.headers().firstValueAsLong("content-length").orElse(-1L);
            if (this.contentLength != contentLength + this.countUncompressed)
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

        /// Even strong entity tags need not be unique across different resources.
        boolean canRequestRange(WebURL target) {
            return fullResponse.url().equals(target) && countUncompressed > 0 && countUncompressed < contentLength;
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
                    HttpHeaders.of(fields, (name, value) -> true), range.requestTimeMillis());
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
                           Duration readTimeout, boolean checkETag) throws DownloadException, InterruptedException {
        CacheRepository.BodyType bodyType = cachedBodyType();
        boolean allowCache = checkETag;
        @Nullable Context<T> context = null;
        @Nullable HttpResumeContext resumeContext = null;

        @Nullable ArrayList<Exception> exceptions = null;

        try {
            for (int attempts = 0, attemptsLimit = retry + 1; attempts < attemptsLimit; attempts++) {
                if (execution.isCancelled()) {
                    throw new InterruptedException();
                }

                @Nullable List<WebURL> redirects = null;
                try {
                    @Nullable HttpURLConnection connection;
                    UrlResponseInfo responseInfo;
                    int responseCode;

                    WebURL currentURI = url;

                    CacheRepository.@Nullable CacheRequest cacheRequest;
                    boolean resumeRequested;
                    boolean useETag;
                    do {
                        execution.checkCancellation();
                        // Check freshness and select validators from the same snapshot on each hop.
                        cacheRequest = checkETag ? repository.prepareRequest(currentURI, bodyType) : null;
                        resumeRequested = resumeContext != null && resumeContext.canRequestRange(currentURI);
                        useETag = allowCache && !resumeRequested;
                        if (cacheRequest != null && useETag) {
                            try {
                                @Nullable Path cached = cacheRequest.freshFile();
                                if (cached != null)
                                    return useRemoteCachedResult(url, cached);
                            } catch (IOException e) {
                                // A 304 cannot repair a rejected file. Fetch a body for this URL only.
                                useETag = false;
                            }
                        }
                        if (redirects == null) {
                            beforeDownload(url);
                            execution.progress().update(0);
                        }
                        connection = NetworkUtils.createHttpConnection(currentURI);
                        connection.setConnectTimeout((int) connectTimeout.toMillis());
                        connection.setReadTimeout((int) readTimeout.toMillis());
                        boolean keepConnection = false;
                        try {
                            connection.setRequestProperty("accept-encoding", "gzip");
                            if (resumeRequested) {
                                connection.setRequestProperty("range", "bytes=" + resumeContext.countUncompressed + "-");
                                connection.setRequestProperty("if-range", resumeContext.ifRange());
                            } else if (cacheRequest != null && useETag) {
                                cacheRequest.headers().forEach(connection::setRequestProperty);
                            }
                            responseInfo = UrlResponseInfo.of(connection);
                            responseCode = responseInfo.responseCode();

                            boolean redirect = NetworkUtils.isRedirect(responseCode);
                            @Nullable String bmclapiHash = responseInfo.bmclapiHash();
                            if ((responseCode == HttpURLConnection.HTTP_OK || redirect) && bmclapiHash != null
                                    && (bodyType == CacheRepository.BodyType.BYTES || responseInfo.charset().equals(StandardCharsets.UTF_8))) {
                                Optional<Path> cache = repository.checkExistentFile(null, CacheRepository.SHA1, bmclapiHash);
                                if (cache.isPresent()) {
                                    try {
                                        T result = useRemoteCachedResult(url, cache.get());
                                        if (cacheRequest != null)
                                            cacheRequest.recordHashHit(responseInfo);
                                        return result;
                                    } catch (IOException e) {
                                        // The current response may still contain the requested file or a redirect.
                                        LOG.warning("Unable to use BMCLAPI cache for " + NetworkUtils.dropQuery(url), e);
                                    }
                                }
                            }

                            if (redirect) {
                                if (redirects == null)
                                    redirects = new ArrayList<>();
                                currentURI = NetworkUtils.resolveRedirect(currentURI, connection.getHeaderField("Location"), redirects.size());
                                redirects.add(currentURI);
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
                        if (resumeRequested && (responseCode == 416 || responseCode == HttpURLConnection.HTTP_NOT_MODIFIED)) {
                            resumeContext = null;
                            IOUtils.closeQuietly(context);
                            context = null;
                            attemptsLimit++;
                            continue;
                        }

                        if (useETag && responseCode == HttpURLConnection.HTTP_NOT_MODIFIED) {
                            try {
                                if (cacheRequest == null)
                                    throw new IOException("Unexpected 304 response to an unconditional request");
                                return cacheRequest.use(responseInfo, cache -> useRemoteCachedResult(url, cache));
                            } catch (IOException e) {
                                LOG.warning("Unable to use cached file, redownload " + NetworkUtils.dropQuery(url), e);
                                allowCache = false;
                                // A 304 has no body. Retry once without validators.
                                attemptsLimit++;
                                continue;
                            }
                        } else if (responseCode / 100 == 4) {
                            throw new FileNotFoundException(url.toString());
                        } else if (responseCode / 100 != 2 || (responseCode == HttpURLConnection.HTTP_PARTIAL && !resumeRequested)) {
                            throw new ResponseCodeException(url, responseCode);
                        }

                        long contentLength = responseInfo.headers().firstValueAsLong("content-length").orElse(-1L);
                        var contentEncoding = ContentEncoding.fromHeaders(responseInfo.headers());

                        if (context != null && resumeRequested && responseCode != HttpURLConnection.HTTP_OK) {
                            if (resumeContext.canResume(responseInfo)) {
                                resumeContext.acceptRange(responseInfo);
                                responseInfo = resumeContext.fullResponse;
                                LOG.info("Resuming " + responseInfo.url() + " from " + resumeContext.countUncompressed);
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
                            context = getContext(responseInfo, cacheRequest);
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
                            return completed.finish(responseInfo);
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
                try (Context<T> context = getContext(null, null)) {
                    download(execution, context,
                            null, conn.getInputStream(),
                            conn.getContentLengthLong(),
                            ContentEncoding.fromConnection(conn));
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
        /// Marks a sink that has failed during a write and cannot resume.
        private boolean broken;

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
