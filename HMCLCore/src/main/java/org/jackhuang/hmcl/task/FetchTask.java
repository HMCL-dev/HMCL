// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.glavo.url.WebURL;
import org.jackhuang.hmcl.download.CacheRepository;
import org.jackhuang.hmcl.download.DownloadCandidate;
import org.jackhuang.hmcl.download.DownloadCandidates;
import org.jackhuang.hmcl.download.DownloadSplitPolicy;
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
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Downloads candidate URLs in order, with retries, HTTP caching, sequential resumption,
/// and optional parallel HTTP ranges for file-backed responses.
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
        return SCHEDULER.executor;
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
    /// @throws InterruptedException if interrupted during a permit wait or retry delay,
    ///         or if a transfer or attempt reports cancellation as an interruption
    /// @throws CancellationException if a cancellation check fails, including while waiting
    ///         for capacity or verifying a staged file, or a download hook signals cancellation
    @Override
    public T execute(TaskExecutionContext execution) throws Exception {
        activeExecution = execution;
        try {
            return fetch(execution);
        } finally {
            activeExecution = null;
        }
    }

    /// Tries the local cache first, then admits the file to the shared download scheduler.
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

        SCHEDULER.acquire(execution::checkCancellation);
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
                        return downloadHttp(execution, url, retry, connectTimeout, readTimeout, candidate.splitPolicy());
                    return downloadNotHttp(execution, url, retry, connectTimeout, readTimeout);
                } catch (DownloadException e) {
                    if (exceptions == null)
                        exceptions = new ArrayList<>();
                    exceptions.add(e);
                }
            }
        } finally {
            SCHEDULER.release();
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

    /// Returns a single field value, or `null` if absent or repeated. A range
    /// must not be validated against just the first of several conflicting fields.
    static @Nullable String singleHeader(UrlResponseInfo response, String name) {
        return response.singleHeader(name);
    }

    /// Returns the unique nonnegative `Content-Length` value, or `-1` if absent.
    ///
    /// @throws IOException if multiple conflicting values or a malformed value are present
    static long parseContentLength(UrlResponseInfo response) throws IOException {
        @Unmodifiable List<String> values = response.headers().allValues("content-length");
        if (values.isEmpty())
            return -1L;

        @Nullable String unique = null;
        for (String raw : values) {
            String trimmed = raw.trim();
            if (unique == null)
                unique = trimmed;
            else if (!unique.equals(trimmed))
                throw new IOException("Conflicting Content-Length headers: " + values);
        }

        try {
            long length = Long.parseLong(Objects.requireNonNull(unique));
            if (length < 0)
                throw new IOException("Invalid Content-Length header: " + unique);
            return length;
        } catch (NumberFormatException e) {
            throw new IOException("Invalid Content-Length header: " + unique, e);
        }
    }

    /// Single inclusive byte range with a known complete length.
    private static final Pattern CONTENT_RANGE_PATTERN = Pattern.compile("bytes ([0-9]+)-([0-9]+)/([0-9]+)",
            Pattern.CASE_INSENSITIVE);

    /// Returns whether a partial response supplies exactly the requested interval
    /// from `start` inclusive to `end` exclusive of a `total`-byte representation.
    /// A supplied entity tag must match. Unsupported encodings and malformed range
    /// metadata reject this response without invalidating the original stream.
    static boolean matchesRange(UrlResponseInfo response, long start, long end, long total, @Nullable String tag) {
        if (response.responseCode() != HttpURLConnection.HTTP_PARTIAL
                || (tag != null && !tag.equals(singleHeader(response, "etag"))))
            return false;

        @Nullable String range = singleHeader(response, "content-range");
        if (range == null)
            return false;
        Matcher matcher = CONTENT_RANGE_PATTERN.matcher(range);
        try {
            return matcher.matches()
                    && Long.parseLong(matcher.group(1)) == start
                    && Long.parseLong(matcher.group(2)) == end - 1
                    && Long.parseLong(matcher.group(3)) == total
                    && parseContentLength(response) == end - start
                    && ContentEncoding.fromHeaders(response.headers()) == ContentEncoding.IDENTITY;
        } catch (IOException | NumberFormatException e) {
            return false;
        }
    }

    /// Describes a sequential prefix that can be retained between HTTP attempts.
    private static final class HttpResumeContext {
        /// Returns the validators for a resumable full response, or null if unavailable.
        static @Nullable HttpResumeContext of(UrlResponseInfo response, long contentLength, ContentEncoding encoding) {
            if (response.responseCode() != HttpURLConnection.HTTP_OK || contentLength <= 0
                    || encoding != ContentEncoding.IDENTITY)
                return null;

            if (response.headers().firstValue("accept-ranges").isPresent()
                    && !"bytes".equalsIgnoreCase(singleHeader(response, "accept-ranges")))
                return null;

            @Nullable String eTag = singleHeader(response, "etag");
            if (eTag == null && response.headers().firstValue("etag").isPresent())
                return null;
            @Nullable String strongETag = isStrongETag(eTag) ? eTag : null;
            @Nullable String entityTag = StringUtils.isNotBlank(eTag) ? eTag : null;
            @Nullable String lastModified = singleHeader(response, "last-modified");
            if (strongETag == null && StringUtils.isBlank(lastModified))
                return null;

            return new HttpResumeContext(response, contentLength, strongETag, entityTag, lastModified);
        }

        /// Final response URL whose partial content is retained for resumption.
        private final WebURL url;
        /// Cache entry observed before the partial response, also used if If-Range yields a full response.
        private final @Nullable CacheSnapshot cacheSnapshot;
        /// Original representation length in bytes.
        private final long contentLength;
        /// Strong entity tag for If-Range, when available.
        private final @Nullable String strongETag;
        /// Non-blank raw ETag header retained to verify continuity across resumed responses.
        private final @Nullable String entityTag;
        /// Fallback validator used in the absence of a strong entity tag.
        private final @Nullable String lastModified;

        /// Length of the contiguous prefix appended to the sink.
        long countUncompressed;

        /// Records the response URL, total byte length, and available validators for resumption.
        private HttpResumeContext(UrlResponseInfo response, long contentLength, @Nullable String strongETag,
                                  @Nullable String entityTag, @Nullable String lastModified) {
            this.url = CacheRepository.remoteCacheKey(response.url());
            this.cacheSnapshot = response.cacheSnapshot();
            this.contentLength = contentLength;
            this.strongETag = strongETag;
            this.entityTag = entityTag;
            this.lastModified = lastModified;
        }

        /// Returns the validator to send with the next range request.
        String ifRange() {
            return strongETag != null ? strongETag : Objects.requireNonNull(lastModified);
        }

        /// Checks that the response supplies the exact missing suffix of this representation.
        boolean canResume(UrlResponseInfo response) {
            return url.equals(CacheRepository.remoteCacheKey(response.url()))
                    && matchesRange(response, countUncompressed, contentLength, contentLength, entityTag)
                    && (strongETag != null || Objects.requireNonNull(lastModified).equals(singleHeader(response, "last-modified")));
        }

        /// Returns whether the sink contains a nonempty, incomplete prefix.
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

                context.append(buffer, len);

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
                           Duration readTimeout, DownloadSplitPolicy policy) throws DownloadException, InterruptedException {
        boolean checkETag = shouldCheckETag();
        @Nullable Context<T> context = null;
        @Nullable HttpResumeContext resumeContext = null;

        @Nullable ArrayList<Exception> exceptions = null;

        try {
            for (int attempts = 0, attemptsLimit = retry + 1; attempts < attemptsLimit; attempts++) {
                if (execution.isCancelled()) {
                    throw new InterruptedException();
                }

                @Nullable List<WebURL> redirects = null;
                DownloadSplitPolicy attemptPolicy = policy;
                try {
                    @Nullable InputStream inputStream;
                    SplitHttpClient client;
                    UrlResponseInfo responseInfo;
                    int responseCode;

                    boolean started = false;
                    WebURL currentURI = url;
                    @Nullable String redirectHash = null;
                    @Nullable CacheSnapshot retryWithoutValidators = null;
                    boolean resumeRequested;
                    do {
                        execution.checkCancellation();
                        // A redirect may point to a different representation on each attempt.
                        WebURL key = CacheRepository.remoteCacheKey(currentURI);
                        resumeRequested = resumeContext != null && resumeContext.hasPartialContent()
                                && resumeContext.url.equals(key);
                        @Nullable CacheSnapshot snapshot = retryWithoutValidators;
                        var headers = new LinkedHashMap<String, String>();
                        @Unmodifiable Map<String, String> validators = Map.of();
                        headers.put("accept-encoding", resumeRequested ? "identity" : "gzip");
                        if (resumeRequested) {
                            snapshot = resumeContext.cacheSnapshot;
                            headers.put("range", "bytes=" + resumeContext.countUncompressed + "-");
                            headers.put("if-range", resumeContext.ifRange());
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

                        headers.putAll(validators);
                        client = new SplitHttpClient(currentURI, connectTimeout, readTimeout, execution);
                        var response = client.get(headers, snapshot, () -> false);
                        inputStream = response.body();
                        boolean keepConnection = false;
                        try {
                            responseInfo = response.info();
                            responseCode = responseInfo.responseCode();
                            if (responseCode == HttpURLConnection.HTTP_NOT_MODIFIED && validators.isEmpty())
                                throw new ResponseCodeException(url, responseCode);
                            if (responseInfo.headers().firstValue("x-bmclapi-hash").isPresent())
                                attemptPolicy = DownloadSplitPolicy.NEVER;

                            @Nullable var cached = findCachedResponse(responseInfo, redirectHash);
                            if (cached != null) {
                                try {
                                    T result = useRemoteCachedResult(url, cached);
                                    // A 200 served by hash still replaces the observed URL's cache policy.
                                    if (responseCode == HttpURLConnection.HTTP_OK && snapshot != null)
                                        tryCache(() -> repository.cacheRemoteFile(response.info(), cached.file(), this::checkCancellation));
                                    return result;
                                } catch (IOException e) {
                                    LOG.warning("Unable to use cached file for " + NetworkUtils.dropQuery(url), e);
                                }
                            }
                            if (responseCode == HttpURLConnection.HTTP_NOT_MODIFIED) {
                                // A rejected 304 may have evicted the entry. Never adopt a concurrent writer's snapshot.
                                retryWithoutValidators = cached == null ? CacheSnapshot.MISS : cached.snapshot();
                                continue;
                            }
                            retryWithoutValidators = null;

                            if (responseCode >= 300 && responseCode <= 308 && responseCode != 306) {
                                if (redirects == null) {
                                    redirects = new ArrayList<>();
                                } else if (redirects.size() >= 20) {
                                    throw new IOException("Too many redirects");
                                }

                                @Nullable String location = responseInfo.headers().firstValue("location").orElse(null);
                                if (StringUtils.isBlank(location))
                                    throw new IOException("Redirected to an empty location");

                                WebURL target = currentURI.resolve(location);
                                redirects.add(target);

                                if (!NetworkUtils.isHttpUri(target))
                                    throw new IOException("Redirected to non-HTTP URL: " + target);

                                attemptPolicy = attemptPolicy.restrict(DownloadSplitPolicy.forUrl(target));
                                if (redirectHash == null)
                                    redirectHash = bmclapiHash(responseInfo);
                                currentURI = target;
                            } else {
                                keepConnection = true;
                                break;
                            }
                        } finally {
                            if (!keepConnection)
                                IOUtils.closeQuietly(inputStream);
                        }
                    } while (true);

                    try {
                        if (resumeRequested && responseCode == 416) {
                            resumeContext = null;
                            IOUtils.closeQuietly(context);
                            context = null;
                            attemptsLimit++;
                            continue;
                        }

                        if (responseCode / 100 == 4) {
                            throw new FileNotFoundException(url.toString());
                        } else if (responseCode / 100 != 2
                                || (responseCode == HttpURLConnection.HTTP_PARTIAL && !resumeRequested)) {
                            throw new ResponseCodeException(url, responseCode);
                        }

                        long contentLength;
                        ContentEncoding contentEncoding;
                        boolean resuming = context != null && resumeRequested && responseCode != HttpURLConnection.HTTP_OK;
                        if (resuming) {
                            if (!resumeContext.canResume(responseInfo)) {
                                // Discard the prefix and request a full response.
                                resumeContext = null;
                                IOUtils.closeQuietly(context);
                                context = null;
                                attemptsLimit++;
                                continue;
                            }
                            LOG.info("Resuming " + resumeContext.url + " from " + resumeContext.countUncompressed);
                            contentLength = resumeContext.contentLength - resumeContext.countUncompressed;
                            contentEncoding = ContentEncoding.IDENTITY;
                        } else {
                            IOUtils.closeQuietly(context);
                            context = null;
                            resumeContext = null;
                            contentLength = parseContentLength(responseInfo);
                            contentEncoding = ContentEncoding.fromHeaders(responseInfo.headers());
                            context = getContext(responseInfo);
                            resumeContext = HttpResumeContext.of(responseInfo, contentLength, contentEncoding);
                        }

                        try {
                            @Nullable HttpSplitDownload split = resuming ? null : HttpSplitDownload.create(
                                    attemptPolicy, context, responseInfo, contentLength, contentEncoding, client, execution);
                            if (split == null) {
                                download(execution, context, resumeContext, inputStream, contentLength, contentEncoding);
                            } else {
                                try {
                                    split.transfer(inputStream);
                                } finally {
                                    if (split.isSplit()) {
                                        // Discard noncontiguous content on failure and retry sequentially.
                                        policy = DownloadSplitPolicy.NEVER;
                                        resumeContext = null;
                                    } else if (resumeContext != null) {
                                        resumeContext.countUncompressed = split.written();
                                    }
                                }
                            }
                            inputStream = null;
                        } catch (IOException | InterruptedException | RuntimeException | Error e) {
                            if (context.broken || resumeContext == null || !resumeContext.hasPartialContent()) {
                                IOUtils.closeQuietly(context, e);
                                context = null;
                                resumeContext = null;
                            }
                            throw e;
                        }
                        try (Context<T> completed = context) {
                            context = null;
                            resumeContext = null;
                            return completed.finish(execution::checkCancellation);
                        }
                    } finally {
                        IOUtils.closeQuietly(inputStream);
                    }
                } catch (InterruptedException | CancellationException e) {
                    throw e;
                } catch (FileNotFoundException ex) {
                    execution.checkCancellation();
                    LOG.warning("Failed to download " + url + ", not found" + (redirects == null ? "" : ", redirects: " + redirects), ex);
                    throw toDownloadException(url, ex, exceptions); // we will not try this URL again
                } catch (Exception ex) {
                    execution.checkCancellation();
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
                    download(execution, context, null, conn.getInputStream(), length, encoding);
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

    /// Schedules periodic reports of bytes received across all downloads.
    private static final Timer timer = new Timer("DownloadSpeedRecorder", true);
    /// Bytes read since the last speed event.
    private static final AtomicLong downloadSpeed = new AtomicLong(0L);
    /// Reports aggregate network throughput approximately once a second.
    public static final EventManager<SpeedEvent> SPEED_EVENT = new EventManager<>();

    static {
        timer.schedule(new TimerTask() {
            /// Publishes and resets the byte count.
            @Override
            public void run() {
                SPEED_EVENT.fireEvent(new SpeedEvent(SPEED_EVENT, downloadSpeed.getAndSet(0)));
            }
        }, 0, 1000);
    }

    /// Adds network bytes to the current sampling interval.
    static void updateDownloadSpeed(long speed) {
        downloadSpeed.addAndGet(speed);
    }

    /// Counts bytes received before content decoding.
    private static final class CounterInputStream extends FilterInputStream {
        /// Number of bytes read through this stream.
        long downloaded;

        /// Wraps a response body, closing it when this stream closes.
        CounterInputStream(InputStream in) {
            super(in);
        }

        /// Counts bytes returned by this read.
        @Override
        public int read() throws IOException {
            int b = in.read();
            if (b >= 0)
                downloaded++;
            return b;
        }

        /// Counts bytes returned by this read.
        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = in.read(b, off, len);
            if (n >= 0)
                downloaded += n;
            return n;
        }
    }

    /// Aggregate download throughput for the last reporting interval.
    public static class SpeedEvent extends Event {
        /// Reported throughput in bytes per second.
        private final long speed;

        /// Creates a report of aggregate throughput in bytes per second.
        public SpeedEvent(Object source, long speed) {
            super(source);

            this.speed = speed;
        }

        /// Returns the reported download speed in bytes per second.
        public long getSpeed() {
            return speed;
        }

        /// Returns a diagnostic description of this report.
        @Override
        public String toString() {
            return new ToStringBuilder(this).append("speed", speed).toString();
        }
    }

    /// Receives the decoded bytes of a response, possibly across multiple requests.
    /// The downloader calls [#finish(Runnable)] at most once, only after receiving all file bytes.
    /// It closes the sink on success, failure, or abandonment, including when `finish` throws.
    ///
    /// @param <R> the result produced by a completed response
    protected abstract static class Context<R extends @Nullable Object> implements Closeable {
        /// Marks a sink that has failed during a write and cannot resume.
        private boolean broken;

        /// Appends one sequential read, invalidating the sink on partial or failed writes.
        final void append(byte[] buffer, int len) throws IOException {
            try {
                write(buffer, 0, len);
            } catch (Throwable e) {
                broken = true;
                throw e;
            }
        }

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

    /// Shared admission control for ordinary files and auxiliary range requests.
    static final DownloadScheduler SCHEDULER = new DownloadScheduler();

    /// Automatic request limit captured at initialization, independent of subsequent manual changes.
    public static int DEFAULT_CONCURRENCY = SCHEDULER.limit();

    /// Sets the shared concurrency limit, clamping it to at least one. A lower
    /// limit does not cancel active downloads.
    @FXThread
    public static void setDownloadExecutorConcurrency(int concurrency) {
        SCHEDULER.setLimit(Math.max(concurrency, 1));
    }

    /// Returns the current limit on concurrent downloads.
    public static int getDownloadExecutorConcurrency() {
        return SCHEDULER.limit();
    }

    /// Whether the application has signalled network initialization.
    private static volatile boolean initialized = false;

    /// Records that application network initialization has completed.
    public static void notifyInitialized() {
        initialized = true;
    }
}
