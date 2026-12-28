// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util;

import com.google.gson.JsonSyntaxException;
import com.google.gson.annotations.SerializedName;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.util.function.ExceptionalConsumer;
import org.jackhuang.hmcl.util.function.ExceptionalFunction;
import org.jackhuang.hmcl.util.function.ExceptionalSupplier;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.NetworkUtils;
import org.jackhuang.hmcl.util.io.UrlResponseInfo;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.http.HttpRequest;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.DateTimeException;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.jackhuang.hmcl.util.gson.JsonUtils.GSON;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Stores files by checksum and maintains a persistent URL index for HTTP responses.
public class CacheRepository {
    /// Common data directory selected by the caller.
    private volatile @Nullable Path commonDirectory;
    /// Root of the content-addressed store, or null before the first directory selection.
    private volatile @Nullable Path cacheDirectory;
    /// Remote entries keyed by URLs without fragments, guarded by the repository lock.
    private Map<WebURL, ETagItem> index = new LinkedHashMap<>();
    /// Coordinates directory changes and in-memory index access.
    protected final ReadWriteLock lock = new ReentrantReadWriteLock();

    /// Selects the cache under the given directory and loads its remote index.
    /// A missing, locked, or unreadable index leaves the in-memory index empty.
    public void changeDirectory(Path commonDir) {
        lock.writeLock().lock();
        try {
            commonDirectory = commonDir;
            cacheDirectory = commonDir.resolve("cache");
            Path indexFile = cacheDirectory.resolve("etag.json");
            index = new LinkedHashMap<>();
            if (Files.isRegularFile(indexFile)) {
                try (FileChannel channel = FileChannel.open(indexFile, StandardOpenOption.READ);
                     @Nullable FileLock fileLock = channel.tryLock(0, Long.MAX_VALUE, true)) {
                    if (fileLock != null)
                        index = readIndex(channel);
                }
            }
        } catch (IOException | OverlappingFileLockException e) {
            LOG.warning("Unable to read index file", e);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /// Returns the common directory selected by [#changeDirectory(Path)].
    ///
    /// @throws NullPointerException if no common directory has been selected
    public Path getCommonDirectory() {
        return Objects.requireNonNull(commonDirectory, "No common directory selected");
    }

    /// Returns the cache directory under the selected common directory.
    ///
    /// @throws NullPointerException if no common directory has been selected
    public Path getCacheDirectory() {
        return Objects.requireNonNull(cacheDirectory, "No cache directory selected");
    }

    /// Resolves the path of a checksum in the current cache directory.
    protected Path getFile(String algorithm, String hash) {
        return cachePath(getCacheDirectory(), algorithm, hash);
    }

    /// Resolves a checksum against a captured directory, irrespective of later directory changes.
    private static Path cachePath(Path directory, String algorithm, String hash) {
        hash = hash.toLowerCase(Locale.ROOT);
        return directory.resolve(algorithm).resolve(hash.substring(0, 2)).resolve(hash);
    }

    /// Returns whether a readable cache file matches the specified checksum.
    protected boolean fileExists(String algorithm, @Nullable String hash) {
        return findFile(cacheDirectory, algorithm, hash) != null;
    }

    /// Returns the exact path verified in the selected directory, or null on a cache miss.
    private static @Nullable Path findFile(@Nullable Path directory, String algorithm, @Nullable String hash) {
        if (directory == null || hash == null || !DigestUtils.isSha1Digest(hash))
            return null;
        Path file = cachePath(directory, algorithm, hash);
        if (!Files.isRegularFile(file))
            return null;
        try {
            return hash.equalsIgnoreCase(DigestUtils.digestToString(algorithm, file)) ? file : null;
        } catch (IOException e) {
            return null;
        }
    }

    /// Rejects checksum strings that are not SHA-1 digests before constructing a cache path.
    private void checkHash(String hash) throws IOException {
        if (!DigestUtils.isSha1Digest(hash)) {
            throw new IOException("Not SHA-1 checksum: " + hash);
        }
    }

    /// Copies a file into the cache unless a regular file already occupies the checksum path.
    public void tryCacheFile(Path path, String algorithm, String hash) throws IOException {
        checkHash(hash);

        Path cache = getFile(algorithm, hash);
        if (Files.isRegularFile(cache)) return;
        publish(cache, temp -> FileUtils.copyFile(path, temp));
    }

    /// Copies a file to the given checksum path without validating the file's contents.
    public Path cacheFile(Path path, String algorithm, String hash) throws IOException {
        checkHash(hash);

        Path cache = getFile(algorithm, hash);
        publish(cache, temp -> FileUtils.copyFile(path, temp));
        return cache;
    }

    /// Writes a complete file before replacing the cache entry. Readers may already be
    /// consuming the same path through another URL or a direct checksum lookup.
    private static void publish(Path cache, ExceptionalConsumer<Path, IOException> writer) throws IOException {
        Path parent = Files.createDirectories(cache.getParent());
        Path temp = Files.createTempFile(parent, ".hmcl-", ".tmp");
        try {
            writer.accept(temp);
            try {
                Files.move(temp, cache, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, cache, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /// Looks up a matching cached file, optionally restoring one from a verified local file.
    /// If the checksum is null, an existing original is returned without verification or storage.
    public Optional<Path> checkExistentFile(@Nullable Path original, String algorithm, @Nullable String hash) {
        @Nullable Path cached = findFile(cacheDirectory, algorithm, hash);
        if (cached != null)
            return Optional.of(cached);

        if (original != null && Files.exists(original)) {
            if (hash != null) {
                try {
                    String checksum = DigestUtils.digestToString(algorithm, original);
                    if (checksum.equalsIgnoreCase(hash))
                        return Optional.of(restore(original, () -> cacheFile(original, algorithm, hash)));
                } catch (IOException e) {
                    // we cannot check the hashcode.
                }
            } else {
                return Optional.of(original);
            }
        }

        return Optional.empty();
    }

    /// Caches the original and replaces it with a hard link to the cached copy.
    /// If linking fails after deletion, the cached copy remains available.
    protected Path restore(Path original, ExceptionalSupplier<Path, ? extends IOException> cacheSupplier) throws IOException {
        Path cache = cacheSupplier.get();
        Files.delete(original);
        Files.createLink(original, cache);
        return cache;
    }

    /// Returns cached response bytes for the URL, ignoring its fragment.
    /// A transcoded text entry cannot supply the original bytes.
    ///
    /// @param url the remote URL
    /// @param checkExpires whether to reject expired entries
    /// @throws IOException if the entry is missing, invalid, unreadable, or expired when checked
    public Path getCachedRemoteFile(WebURL url, boolean checkExpires) throws IOException {
        return prepareRequest(url).checkedFile(checkExpires);
    }

    /// Captures the current URL mapping for a consumer of the original response bytes.
    public CacheRequest prepareRequest(WebURL url) {
        return prepareRequest(url, BodyType.BYTES);
    }

    /// How the caller consumes a cached HTTP body.
    public enum BodyType {
        /// The response bytes after content decoding.
        BYTES,
        /// The response text decoded using the declared charset and stored as UTF-8.
        TEXT
    }

    /// Captures the current mapping, restricting reuse to bodies compatible with the caller.
    /// An incompatible entry can still be replaced by a successful download.
    public CacheRequest prepareRequest(WebURL url, BodyType type) {
        WebURL key = remoteCacheKey(url);
        lock.readLock().lock();
        try {
            return new CacheRequest(cacheDirectory, key, type, index.get(key));
        } finally {
            lock.readLock().unlock();
        }
    }

    /// A single request's view of the URL index. Only the captured mapping may be
    /// replaced or evicted when the response completes. Files remain relative to the captured
    /// cache directory. A directory change prevents updates to the newly selected index.
    @NotNullByDefault
    public final class CacheRequest {
        /// Content store selected when the request started, or null if no cache was configured.
        private final @Nullable Path directory;
        /// The target URL without its fragment.
        private final WebURL key;
        /// Representation expected by the consumer.
        private final BodyType type;
        /// Mapping used for conditional updates, including entries of a different body type.
        private final @Nullable ETagItem observed;
        /// Entry usable by this consumer, or null on a miss or body type mismatch.
        private final @Nullable ETagItem item;

        /// Binds a request to its normalized URL and original mapping.
        private CacheRequest(@Nullable Path directory, WebURL key, BodyType type, @Nullable ETagItem item) {
            this.directory = directory;
            this.key = key;
            this.type = type;
            this.observed = item;
            this.item = item != null && item.bodyType != null && item.bodyType != type ? null : item;
        }

        /// Checks the snapshot's freshness when requested and verifies its content once.
        private Path checkedFile(boolean checkExpires) throws IOException {
            if (item == null)
                throw new IOException("Cannot find the URL");
            if (checkExpires && !item.isFresh())
                throw new CacheExpiredException(item.expires);
            return verifiedFile(item.hash);
        }

        /// Resolves and checks a SHA-1 in this request's directory.
        private Path verifiedFile(String hash) throws IOException {
            @Nullable Path file = findFile(directory, SHA1, hash);
            if (file == null)
                throw new FileNotFoundException();
            return file;
        }

        /// Returns the verified file for this snapshot, or null if the entry is absent or stale.
        ///
        /// @throws IOException if a fresh entry's file is missing, unreadable, or corrupt
        public @Nullable Path freshFile() throws IOException {
            return item != null && item.isFresh() ? verifiedFile(item.hash) : null;
        }

        /// Returns the conditional header to send, or an empty map if no validator is available.
        public @Unmodifiable Map<String, String> headers() {
            if (item == null || !item.hasValidator())
                return Map.of();
            return item.eTag != null
                    ? Map.of("if-none-match", item.eTag)
                    : Map.of("if-modified-since", Objects.requireNonNull(item.remoteLastModified));
        }

        /// Consumes a cached file for the 304 response to this request. A newer fresh entry
        /// may satisfy the request independently. A conflicting BMCLAPI hash invalidates the
        /// original mapping and may supply a replacement file if no transcoding is needed.
        ///
        /// Only the captured entry can be refreshed or evicted. A rejected validator or
        /// an I/O failure using that entry evicts it. Freshness is updated only after the
        /// consumer succeeds. Index write failures are logged.
        ///
        /// @param info the response to the request sent with [#headers()]
        /// @param consumer validates and consumes the selected file without holding the index lock
        /// @return the consumer's result
        /// @throws IOException if the response is inapplicable, the file is unavailable,
        ///                     or the consumer rejects the file
        public <T extends @Nullable Object> T use(UrlResponseInfo info,
                                                 ExceptionalFunction<Path, T, IOException> consumer) throws IOException {
            if (item == null || !item.hasValidator() || info.responseCode() != HttpURLConnection.HTTP_NOT_MODIFIED
                    || !key.equals(remoteCacheKey(info.url())))
                throw new IOException("Expected a 304 response for the conditional request");

            CacheRequest current = prepareRequest(key, type);
            if (Objects.equals(directory, current.directory) && current.item != null
                    && !item.equals(current.item) && current.item.isFresh())
                return consumer.apply(current.checkedFile(true));

            // A weak validator need not identify the same bytes. Never refresh a conflicting hash.
            @Nullable String hash = info.bmclapiHash();
            if (hash != null && !hash.equalsIgnoreCase(item.hash)) {
                update(null);
                if (item.bodyType == BodyType.TEXT)
                    throw new IOException("Cannot substitute raw bytes for transcoded text");
                return consumer.apply(verifiedFile(hash));
            }

            try {
                @Nullable ETagItem updated = item.revalidated(info);
                T result = consumer.apply(checkedFile(false));
                update(updated);
                return result;
            } catch (IOException e) {
                update(null);
                throw e;
            }
        }

        /// Applies a 200 response's cache policy after the caller has verified and consumed
        /// the cached file identified by the BMCLAPI hash. Other responses are ignored.
        /// Failures reading the cached file's metadata are logged.
        public void recordHashHit(UrlResponseInfo info) {
            @Nullable String hash = info.bmclapiHash();
            if (info.responseCode() != HttpURLConnection.HTTP_OK || hash == null)
                return;
            try {
                cacheData(info, BodyType.BYTES, root -> new CacheResult(hash.toLowerCase(Locale.ROOT), cachePath(root, SHA1, hash)));
            } catch (IOException e) {
                LOG.warning("Failed to index cached file", e);
            }
        }

        /// Copies an eligible downloaded file to the cache and indexes it by response URL.
        /// If the response is ineligible for storage, only the captured entry is evicted.
        ///
        /// @return the cached copy, or null if the response is ineligible or no directory was selected
        /// @throws IllegalArgumentException if the response URL does not match this request
        /// @throws IOException if reading or copying the file fails
        public @Nullable Path cacheRemoteFile(UrlResponseInfo info, Path downloaded) throws IOException {
            return cacheData(info, BodyType.BYTES, root -> {
                String hash = DigestUtils.digestToString(SHA1, downloaded);
                Path cached = cachePath(root, SHA1, hash);
                publish(cached, temp -> FileUtils.copyFile(downloaded, temp));
                return new CacheResult(hash, cached);
            });
        }

        /// Caches the UTF-8 encoding of the response text as in [#cacheBytes(UrlResponseInfo, byte[])].
        /// If the response is ineligible for storage, only the captured entry is evicted.
        ///
        /// @return the cached file, or null if the response is ineligible or no directory was selected
        /// @throws IllegalArgumentException if the response URL does not match this request
        /// @throws IOException if writing the file fails
        public @Nullable Path cacheText(UrlResponseInfo info, String text) throws IOException {
            return cacheBytes(info, text.getBytes(UTF_8), BodyType.TEXT);
        }

        /// Writes eligible response bytes to the cache and indexes them by response URL.
        /// If the response is ineligible for storage, only the captured entry is evicted.
        ///
        /// @return the cached file, or null if the response is ineligible or no directory was selected
        /// @throws IllegalArgumentException if the response URL does not match this request
        /// @throws IOException if writing the file fails
        public @Nullable Path cacheBytes(UrlResponseInfo info, byte[] bytes) throws IOException {
            return cacheBytes(info, bytes, BodyType.BYTES);
        }

        /// Stores the supplied bytes and records whether they represent decoded text.
        private @Nullable Path cacheBytes(UrlResponseInfo info, byte[] bytes, BodyType storedType) throws IOException {
            return cacheData(info, storedType, root -> {
                String hash = DigestUtils.digestToString(SHA1, bytes);
                Path cached = cachePath(root, SHA1, hash);
                publish(cached, temp -> Files.write(temp, bytes));
                return new CacheResult(hash, cached);
            });
        }

        /// Stores eligible responses and their cache fields, evicting the captured entry and returning null when storage is skipped.
        private @Nullable Path cacheData(UrlResponseInfo info, BodyType storedType,
                                         ExceptionalFunction<Path, CacheResult, IOException> cacheSupplier) throws IOException {
            @Nullable String eTag = info.singleValue("etag");
            @Nullable String lastModified = info.singleValue("last-modified");
            if (!key.equals(remoteCacheKey(info.url())))
                throw new IllegalArgumentException("Response URL differs from request URL");
            if (directory == null)
                return null;
            String cacheControl = String.join(",", info.headers().allValues("cache-control"));
            @Nullable String expiresHeader = info.singleValue("expires");
            CachePolicy policy = CachePolicy.parse(info, cacheControl, expiresHeader);
            if (!policy.allowsStorage(eTag, lastModified)) {
                update(null);
                return null;
            }

            CacheResult cacheResult = cacheSupplier.apply(directory);
            ETagItem eTagItem = new ETagItem(key.toString(),
                    eTag,
                    cacheResult.hash,
                    Files.getLastModifiedTime(cacheResult.cachedFile).toMillis(),
                    lastModified,
                    policy.expires(),
                    cacheControl,
                    expiresHeader,
                    varies(info, false),
                    UTF_8.equals(info.charset()) ? null : storedType);
            update(eTagItem);
            return cacheResult.cachedFile;
        }

        /// Commits only if both the local and on-disk entries still match the request.
        /// Index failures must not turn a successfully consumed body into a failed download.
        private void update(@Nullable ETagItem replacement) {
            if (Objects.equals(observed, replacement))
                return;
            lock.writeLock().lock();
            try {
                if (!Objects.equals(directory, cacheDirectory) || !Objects.equals(observed, index.get(key)))
                    return;
                saveETagIndex(this, replacement);
            } catch (IOException | OverlappingFileLockException e) {
                if (replacement == null)
                    index.remove(key, observed);
                LOG.warning("Failed to update remote cache index", e);
            } finally {
                lock.writeLock().unlock();
            }
        }
    }

    /// Evicts the current URL mapping without deleting its content file.
    public void removeRemoteEntry(WebURL url) {
        prepareRequest(url).update(null);
    }

    /// Returns immutable conditional request headers for the URL's cached validator, or an empty map.
    public @NotNull @Unmodifiable Map<String, String> injectConnection(WebURL url) {
        return prepareRequest(url).headers();
    }

    /// Adds a conditional request header for the URL's cached validator.
    public void injectConnection(WebURL url, HttpRequest.Builder requestBuilder) {
        injectConnection(url).forEach(requestBuilder::header);
    }

    /// Caches a downloaded file against the mapping observed at this call.
    /// Returns null if storage is disallowed. See [CacheRequest#cacheRemoteFile].
    public @Nullable Path cacheRemoteFile(UrlResponseInfo info, Path downloaded) throws IOException {
        return prepareRequest(info.url()).cacheRemoteFile(info, downloaded);
    }

    /// Caches UTF-8 text against the mapping observed at this call.
    /// Returns null if storage is disallowed. See [CacheRequest#cacheText].
    public @Nullable Path cacheText(UrlResponseInfo info, String text) throws IOException {
        return prepareRequest(info.url(), BodyType.TEXT).cacheText(info, text);
    }

    /// Caches response bytes against the mapping observed at this call.
    /// Returns null if storage is disallowed. See [CacheRequest#cacheBytes].
    public @Nullable Path cacheBytes(UrlResponseInfo info, byte[] bytes) throws IOException {
        return prepareRequest(info.url()).cacheBytes(info, bytes);
    }

    /// Removes the fragment, preserving the request's query in the cache key.
    private static WebURL remoteCacheKey(WebURL url) {
        return url.getRawFragment() == null ? url : WebURL.newBuilder(url).setRawFragment(null).build();
    }

    /// A URL-only index cannot compare request fields selected by Vary.
    /// An omitted field on a 304 retains the stored restriction.
    private static boolean varies(UrlResponseInfo info, boolean previous) {
        @Unmodifiable List<String> fields = info.headers().allValues("vary");
        return fields.isEmpty() ? previous : fields.stream().anyMatch(StringUtils::isNotBlank);
    }

    /// Content available for indexing after storage or a verified hash hit.
    ///
    /// @param hash SHA-1 of the stored bytes
    /// @param cachedFile path to those bytes
    private record CacheResult(String hash, Path cachedFile) {
    }

    /// Saves the remote index, retaining changes made by other writers since the last load.
    ///
    /// @throws IOException if the index cannot be read or written
    public void saveETagIndex() throws IOException {
        lock.writeLock().lock();
        try {
            saveETagIndex(null, null);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /// Applies a change only to the captured mapping under both the repository and file locks.
    /// A null request saves the latest index without changing any mapping.
    private void saveETagIndex(@Nullable CacheRequest request, @Nullable ETagItem replacement) throws IOException {
        Path indexFile = getCacheDirectory().resolve("etag.json");
        try (FileChannel channel = FileChannel.open(indexFile, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
             @SuppressWarnings("unused") FileLock fileLock = channel.lock()) {
            // Timestamps cannot distinguish concurrent updates on all file systems.
            var entries = request == null && channel.size() == 0 ? index : readIndex(channel);
            if (request != null) {
                if (!Objects.equals(request.observed, entries.get(request.key))) {
                    index = entries;
                    return;
                }
                if (replacement == null)
                    entries.remove(request.key);
                else
                    entries.put(request.key, replacement);
            }

            // Finish serialization before modifying the locked file.
            ByteBuffer data = UTF_8.encode(GSON.toJson(new ETagIndex(entries.values())));
            channel.position(0);
            while (data.hasRemaining())
                channel.write(data);
            channel.truncate(channel.position());
            channel.force(true);
            index = entries;

            if (request != null && request.observed != null && replacement != null
                    && !request.observed.hash.equalsIgnoreCase(replacement.hash)
                    && entries.values().stream().noneMatch(entry -> request.observed.hash.equalsIgnoreCase(entry.hash))) {
                try {
                    Files.deleteIfExists(getFile(SHA1, request.observed.hash));
                } catch (IOException e) {
                    LOG.warning("Cannot delete old cache file", e);
                }
            }
        }
    }

    /// Decodes the locked index, ignoring unusable entries. A malformed document is rebuilt
    /// on the next write. A read failure must propagate so the writer cannot replace unread data.
    private static Map<WebURL, ETagItem> readIndex(FileChannel channel) throws IOException {
        var entries = new LinkedHashMap<WebURL, ETagItem>();
        String json = new String(Channels.newInputStream(channel).readAllBytes(), UTF_8);
        @Nullable ETagIndex disk;
        try {
            disk = GSON.fromJson(json, ETagIndex.class);
        } catch (JsonSyntaxException e) {
            LOG.warning("Ignoring malformed remote cache index", e);
            return entries;
        }
        if (disk != null && disk.eTag != null) {
            for (@Nullable ETagItem item : disk.eTag) {
                if (item == null || StringUtils.isBlank(item.url) || !DigestUtils.isSha1Digest(item.hash))
                    continue;
                @Nullable WebURL url = WebURL.tryParse(item.url);
                if (url != null)
                    entries.put(remoteCacheKey(url), item);
            }
        }
        return entries;
    }

    /// The JSON representation of the remote index.
    ///
    /// @param eTag the stored URL entries, which may be missing or contain nulls in damaged indexes
    private record ETagIndex(@Nullable Collection<@Nullable ETagItem> eTag) {
    }

    /// Parsed HTTP storage and freshness rules for a private cache.
    ///
    /// @param noStore whether the response must be excluded from the URL index
    /// @param hasPositiveMaxAge whether a positive max-age permits storage without a validator, even if already stale
    /// @param expires the exclusive expiration time in epoch milliseconds, or zero to require validation
    @NotNullByDefault
    record CachePolicy(boolean noStore, boolean hasPositiveMaxAge, long expires) {
        /// Recommended upper bound for delta-seconds overflow (RFC 9111 §1.2.2).
        static final long MAX_DELTA_SECONDS = 1L << 31;

        /// Determines storage eligibility independently of time spent downloading the body.
        boolean allowsStorage(@Nullable String tag, @Nullable String modified) {
            return !noStore && (hasPositiveMaxAge || StringUtils.isNotBlank(tag) || StringUtils.isNotBlank(modified));
        }

        /// Parses the effective Cache-Control and Expires headers using the response timing and Age.
        static CachePolicy parse(UrlResponseInfo info, String cacheControl, @Nullable String expiresHeader) {
            boolean noCache = false;
            @Nullable String maxAge = null;
            for (int start = 0, end; start < cacheControl.length(); start = end + 1) {
                end = NetworkUtils.headerElementEnd(cacheControl, start, ',');
                String directive = cacheControl.substring(start, end).trim();
                int separator = directive.indexOf('=');
                String name = separator < 0 ? directive : directive.substring(0, separator).trim();
                switch (name.toLowerCase(Locale.ROOT)) {
                    case "no-store" -> {
                        return new CachePolicy(true, false, 0L);
                    }
                    case "no-cache" -> noCache = true;
                    case "max-age" -> {
                        if (separator < 0) {
                            noCache = true;
                        } else {
                            String value = directive.substring(separator + 1).trim();
                            if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\""))
                                value = value.substring(1, value.length() - 1);
                            if (maxAge == null)
                                maxAge = value;
                            else if (!maxAge.equals(value))
                                noCache = true;
                        }
                    }
                }
            }
            if (noCache)
                return new CachePolicy(false, false, 0L);
            long seconds = maxAge == null ? 0L : parseDeltaSeconds(maxAge);
            if (maxAge != null && seconds <= 0)
                return new CachePolicy(false, false, 0L);
            return new CachePolicy(false, seconds > 0, expirationTime(info, seconds, expiresHeader));
        }

        /// Computes the freshness deadline accounting for apparent age and request latency (RFC 9111 §4.2.3).
        private static long expirationTime(UrlResponseInfo info, long maxAgeSeconds, @Nullable String expiresHeader) {
            if (info.headers().allValues("date").size() > 1)
                return 0L;
            try {
                long requestTime = info.requestTimeMillis();
                long date = info.headers().firstValue("date").map(CachePolicy::parseDate).orElse(requestTime);
                long ageSeconds = info.headers().firstValue("age").map(CachePolicy::parseDeltaSeconds).orElse(0L);
                if (ageSeconds < 0L || ageSeconds >= MAX_DELTA_SECONDS)
                    return 0L;

                long lifetimeMillis;
                if (maxAgeSeconds > 0) {
                    lifetimeMillis = maxAgeSeconds * 1000L;
                } else if (expiresHeader != null) {
                    lifetimeMillis = parseDate(expiresHeader) - date;
                    if (lifetimeMillis <= 0L)
                        return 0L;
                } else {
                    return 0L;
                }

                // Subtracting Age from request time also accounts for the time spent awaiting the response.
                long origin = Math.min(date, requestTime - ageSeconds * 1000L);
                return Math.max(0L, origin + lifetimeMillis);
            } catch (DateTimeException e) {
                return 0L;
            }
        }

        /// Parses a nonnegative ASCII delta-seconds value clamped to [#MAX_DELTA_SECONDS], or `-1` if invalid.
        private static long parseDeltaSeconds(String value) {
            String trimmed = value.trim();
            if (trimmed.isEmpty())
                return -1L;
            long seconds = 0L;
            for (int i = 0; i < trimmed.length(); i++) {
                char c = trimmed.charAt(i);
                if (c < '0' || c > '9')
                    return -1L;
                seconds = Math.min(MAX_DELTA_SECONDS, seconds * 10L + (c - '0'));
            }
            return seconds;
        }

        /// Converts an RFC 1123 date to epoch milliseconds.
        private static long parseDate(String value) {
            return ZonedDateTime.parse(value.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli();
        }
    }

    /// Metadata for a cached representation.
    ///
    /// @param url the normalized URL
    /// @param eTag the entity tag, if supplied
    /// @param hash the SHA-1 of the cached file
    /// @param localLastModified the file modification time in epoch milliseconds
    /// @param remoteLastModified the Last-Modified value, if supplied
    /// @param expires the exclusive freshness deadline in epoch milliseconds, or zero to require validation
    /// @param cacheControl the combined Cache-Control fields, empty if absent or null if unknown
    /// @param expiresHeader the effective Expires field, if known
    /// @param vary whether request fields must be checked before reuse
    /// @param bodyType required consumer type, or null for shared UTF-8 bytes or legacy entries
    private record ETagItem(String url, @Nullable String eTag, String hash, @SerializedName("local") long localLastModified,
                            @SerializedName("remote") @Nullable String remoteLastModified, long expires,
                            @Nullable String cacheControl, @Nullable String expiresHeader, boolean vary, @Nullable BodyType bodyType) {

        /// Discards unusable tags even on legacy entries. Varying responses cannot be fresh
        /// because the URL index does not store the original request fields.
        private ETagItem {
            if (!UrlResponseInfo.isEntityTag(eTag))
                eTag = null;
            if (vary)
                expires = 0L;
        }

        /// Returns whether this entry is still reusable without a conditional request.
        private boolean isFresh() {
            return System.currentTimeMillis() < expires;
        }

        /// A modification date alone cannot distinguish variants with the same timestamp.
        private boolean hasValidator() {
            if (eTag != null)
                return true;
            if (vary || remoteLastModified == null)
                return false;
            try {
                CachePolicy.parseDate(remoteLastModified);
                return true;
            } catch (DateTimeException e) {
                return false;
            }
        }

        /// Merges a 304 with this snapshot. Returns this entry for one-time reuse without
        /// refresh, or null for eviction. A conflicting validator requires a full response.
        private @Nullable ETagItem revalidated(UrlResponseInfo info) throws IOException {
            boolean newVary = varies(info, vary);
            if (newVary && eTag == null)
                throw new IOException("Cannot validate a varying response by modification time alone");
            @Nullable String tag = info.singleValue("etag");
            @Nullable String modified = info.singleValue("last-modified");
            if ((!info.headers().allValues("etag").isEmpty() && !UrlResponseInfo.isEntityTag(tag))
                    || info.headers().allValues("last-modified").size() > 1)
                throw new IOException("Invalid validators in a 304 response");
            boolean refresh = matchesValidator(tag, modified);

            @Unmodifiable List<String> controls = info.headers().allValues("cache-control");
            @Nullable String control = controls.isEmpty() ? cacheControl : String.join(",", controls);
            // Legacy entries lack the original policy, which may have required validation.
            @Nullable String newExpiresHeader = control == null || info.headers().allValues("expires").isEmpty()
                    ? expiresHeader : info.singleValue("expires");
            long newExpires = expires;
            if (control != null) {
                CachePolicy policy = CachePolicy.parse(info, control, newExpiresHeader);
                if (policy.noStore())
                    return null;
                // Avoid rewriting the index solely to zero an already expired timestamp.
                if (policy.expires() != 0L || expires > info.requestTimeMillis())
                    newExpires = policy.expires();
            }
            if (!refresh)
                return this;
            return new ETagItem(url, tag != null ? tag : eTag, hash, localLastModified,
                    modified != null ? modified : remoteLastModified, newExpires, control, newExpiresHeader, newVary, bodyType);
        }

        /// Returns whether a 304 identifies this entry for refresh (RFC 9111 §4.3.4).
        /// A weak comparison can allow reuse even when a new strong tag cannot be adopted.
        ///
        /// @throws IOException if the response contradicts the cached validators
        private boolean matchesValidator(@Nullable String tag, @Nullable String modified) throws IOException {
            boolean strong = UrlResponseInfo.isStrongETag(tag);
            if (strong && tag.equals(eTag))
                return true;
            boolean hasTags = tag != null && eTag != null;
            if (hasTags && !weakETag(tag).equals(weakETag(eTag)))
                throw new IOException("ETag changed in a 304 response");
            if (modified != null && StringUtils.isNotBlank(remoteLastModified) && !modified.equals(remoteLastModified))
                throw new IOException("Last-Modified changed in a 304 response");
            return !strong && (hasTags || (modified != null && modified.equals(remoteLastModified)));
        }

        /// Normalizes an entity tag for weak comparison by trimming and dropping a leading `W/` (RFC 9110 §8.8.3.2).
        private static String weakETag(String eTag) {
            String trimmed = eTag.trim();
            return trimmed.startsWith("W/") ? trimmed.substring(2) : trimmed;
        }
    }

    /// Repository selected by tasks that have no explicit cache configuration.
    private static volatile CacheRepository instance = new CacheRepository();

    /// Returns the current default repository.
    public static CacheRepository getInstance() {
        return instance;
    }

    /// Selects the default repository for subsequently created download tasks.
    public static void setInstance(CacheRepository instance) {
        CacheRepository.instance = instance;
    }

    /// Digest algorithm and directory name used for cached HTTP bodies.
    public static final String SHA1 = "SHA-1";

    /// Indicates that a cached response needs revalidation before reuse.
    public static class CacheExpiredException extends IOException {
        /// Exclusive freshness deadline in epoch milliseconds, or zero to require validation.
        private final long expires;

        /// Creates an exception with the entry's freshness deadline.
        public CacheExpiredException(long expires) {
            this.expires = expires;
        }

        /// Creates an exception with a detail message and the entry's freshness deadline.
        public CacheExpiredException(String message, long expires) {
            super(message);
            this.expires = expires;
        }

        /// Returns the exclusive deadline in epoch milliseconds, or zero to require validation.
        public long getExpires() {
            return expires;
        }
    }
}
