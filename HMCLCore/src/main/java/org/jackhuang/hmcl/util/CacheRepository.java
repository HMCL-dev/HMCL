// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util;

import com.google.gson.JsonSyntaxException;
import com.google.gson.annotations.SerializedName;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.util.function.ExceptionalSupplier;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.UrlResponseInfo;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.http.HttpRequest;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.DateTimeException;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiFunction;
import java.util.function.Predicate;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.jackhuang.hmcl.util.gson.JsonUtils.GSON;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

public class CacheRepository {
    private Path commonDirectory;
    private Path cacheDirectory;
    private Path indexFile;
    /// Timestamp of the last index snapshot, or null if unavailable.
    private @Nullable FileTime indexFileLastModified;
    /// Remote entries keyed by URLs without fragments; initialized by [#changeDirectory(Path)].
    private @Nullable LinkedHashMap<WebURL, ETagItem> index;
    protected final ReadWriteLock lock = new ReentrantReadWriteLock();

    /// Selects the cache under the given directory and loads its remote index.
    /// A missing or unreadable index leaves the in-memory index empty.
    public void changeDirectory(Path commonDir) {
        commonDirectory = commonDir;
        cacheDirectory = commonDir.resolve("cache");
        indexFile = cacheDirectory.resolve("etag.json");

        lock.writeLock().lock();
        try {
            if (Files.isRegularFile(indexFile)) {
                try (FileChannel channel = FileChannel.open(indexFile, StandardOpenOption.READ);
                     @SuppressWarnings("unused") @Nullable FileLock lock = channel.tryLock(0, Long.MAX_VALUE, true)) {
                    @Nullable FileTime lastModified = Lang.ignoringException(() -> Files.getLastModifiedTime(indexFile));
                    @Nullable ETagIndex raw = readIndex(channel);
                    index = raw != null ? joinETagIndexes(raw.eTag) : new LinkedHashMap<>();
                    indexFileLastModified = lastModified;
                }
            } else {
                index = new LinkedHashMap<>();
                indexFileLastModified = null;
            }
        } catch (Exception e) {
            LOG.warning("Unable to read index file", e);
            index = new LinkedHashMap<>();
            indexFileLastModified = null;
        } finally {
            lock.writeLock().unlock();
        }
    }

    public Path getCommonDirectory() {
        return commonDirectory;
    }

    public Path getCacheDirectory() {
        return cacheDirectory;
    }

    protected Path getFile(String algorithm, String hash) {
        hash = hash.toLowerCase(Locale.ROOT);
        return getCacheDirectory().resolve(algorithm).resolve(hash.substring(0, 2)).resolve(hash);
    }

    protected boolean fileExists(String algorithm, String hash) {
        if (!DigestUtils.isSha1Digest(hash)) return false;
        Path file = getFile(algorithm, hash);
        if (Files.exists(file)) {
            try {
                return DigestUtils.digestToString(algorithm, file).equalsIgnoreCase(hash);
            } catch (IOException e) {
                return false;
            }
        } else {
            return false;
        }
    }

    private void checkHash(String hash) throws IOException {
        if (!DigestUtils.isSha1Digest(hash)) {
            throw new IOException("Not SHA-1 checksum: " + hash);
        }
    }

    public void tryCacheFile(Path path, String algorithm, String hash) throws IOException {
        checkHash(hash);

        Path cache = getFile(algorithm, hash);
        if (Files.isRegularFile(cache)) return;
        FileUtils.copyFile(path, cache);
    }

    public Path cacheFile(Path path, String algorithm, String hash) throws IOException {
        checkHash(hash);

        Path cache = getFile(algorithm, hash);
        FileUtils.copyFile(path, cache);
        return cache;
    }

    public Optional<Path> checkExistentFile(@Nullable Path original, String algorithm, String hash) {
        if (fileExists(algorithm, hash))
            return Optional.of(getFile(algorithm, hash));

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

    protected Path restore(Path original, ExceptionalSupplier<Path, ? extends IOException> cacheSupplier) throws IOException {
        Path cache = cacheSupplier.get();
        Files.delete(original);
        Files.createLink(original, cache);
        return cache;
    }

    /// Returns an existing cache file for the URL, ignoring its fragment.
    ///
    /// @param url the remote URL
    /// @param checkExpires whether to reject expired entries
    /// @throws IOException if the entry is missing, invalid, unreadable, or expired when checked
    public Path getCachedRemoteFile(WebURL url, boolean checkExpires) throws IOException {
        return checkedFile(remoteEntry(remoteCacheKey(url)), checkExpires);
    }

    /// Returns the cached file validated by a 304 response and its conditional request headers.
    ///
    /// @param info the 304 response metadata
    /// @param requestHeaders the headers sent with the conditional request, keyed by lowercase names
    /// @throws IOException if the response does not validate the cached entry or the file is invalid
    public Path getCachedRemoteFile(UrlResponseInfo info, Map<String, String> requestHeaders) throws IOException {
        @Nullable ETagItem item = remoteEntry(remoteCacheKey(info.url()));
        if (info.responseCode() != HttpURLConnection.HTTP_NOT_MODIFIED || item == null || !item.matches(info, requestHeaders))
            throw new IOException("Response does not validate the cached representation");
        return checkedFile(item, false);
    }

    /// Returns a snapshot of the current entry for a normalized URL, or null on a miss.
    private @Nullable ETagItem remoteEntry(WebURL key) {
        lock.readLock().lock();
        try {
            return index.get(key);
        } finally {
            lock.readLock().unlock();
        }
    }

    /// Checks the content and optionally the freshness of a single index snapshot.
    private Path checkedFile(@Nullable ETagItem eTagItem, boolean checkExpires) throws IOException {
        if (eTagItem == null) throw new IOException("Cannot find the URL");
        if (StringUtils.isBlank(eTagItem.hash) || !fileExists(SHA1, eTagItem.hash)) throw new FileNotFoundException();
        if (checkExpires && System.currentTimeMillis() >= eTagItem.expires)
            throw new CacheExpiredException(eTagItem.expires);

        Path file = getFile(SHA1, eTagItem.hash);
        if (Files.getLastModifiedTime(file).toMillis() != eTagItem.localLastModified) {
            String hash = DigestUtils.digestToString(SHA1, file);
            if (!Objects.equals(hash, eTagItem.hash))
                throw new IOException("This file is modified");
        }
        return file;
    }

    /// Removes the URL's index entry (ignoring its fragment) if it has not been replaced on disk.
    /// The cache file is retained.
    /// I/O failures while saving the index are logged.
    public void removeRemoteEntry(WebURL url) {
        WebURL key = remoteCacheKey(url);
        if (remoteEntry(key) == null)
            return;
        lock.writeLock().lock();
        try {
            @Nullable ETagItem removed = index.remove(key);
            if (removed != null)
                saveETagIndex(entries -> entries.remove(key, removed));
        } catch (IOException e) {
            LOG.warning("Failed to update remote cache index", e);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /// Returns immutable conditional request headers for the URL's cached validator, or an empty map.
    public @NotNull @Unmodifiable Map<String, String> injectConnection(WebURL url) {
        try {
            url = remoteCacheKey(url);
        } catch (IllegalArgumentException e) {
            return Map.of();
        }

        @Nullable ETagItem eTagItem = remoteEntry(url);
        if (eTagItem == null) return Map.of();
        if (!StringUtils.isBlank(eTagItem.eTag))
            return Map.of("if-none-match", eTagItem.eTag);
        if (!StringUtils.isBlank(eTagItem.remoteLastModified))
            return Map.of("if-modified-since", eTagItem.remoteLastModified);
        return Map.of();
    }

    /// Adds a conditional request header for the URL's cached validator.
    public void injectConnection(WebURL url, HttpRequest.Builder requestBuilder) {
        injectConnection(url).forEach(requestBuilder::header);
    }

    /// Copies an eligible downloaded file to the cache and indexes it by response URL.
    /// If the response is ineligible for storage, any existing entry for that URL is evicted.
    ///
    /// @return the cached copy, or null if the response is ineligible
    /// @throws IOException if reading, caching, or indexing the file fails
    public @Nullable Path cacheRemoteFile(UrlResponseInfo info, Path downloaded) throws IOException {
        return cacheData(info, () -> {
            String hash = DigestUtils.digestToString(SHA1, downloaded);
            Path cached = cacheFile(downloaded, SHA1, hash);
            return new CacheResult(hash, cached);
        });
    }

    /// Caches the UTF-8 encoding of the response text as in [#cacheBytes(UrlResponseInfo, byte[])].
    /// If the response is ineligible for storage, any existing entry for that URL is evicted.
    ///
    /// @return the cached file, or null if the response is ineligible
    /// @throws IOException if writing or indexing the file fails
    public @Nullable Path cacheText(UrlResponseInfo info, String text) throws IOException {
        return cacheBytes(info, text.getBytes(UTF_8));
    }

    /// Writes eligible response bytes to the cache and indexes them by response URL.
    /// If the response is ineligible for storage, any existing entry for that URL is evicted.
    ///
    /// @return the cached file, or null if the response is ineligible
    /// @throws IOException if writing or indexing the file fails
    public @Nullable Path cacheBytes(UrlResponseInfo info, byte[] bytes) throws IOException {
        return cacheData(info, () -> {
            String hash = DigestUtils.digestToString(SHA1, bytes);
            Path cached = getFile(SHA1, hash);
            Files.createDirectories(cached.getParent());
            Files.write(cached, bytes);
            return new CacheResult(hash, cached);
        });
    }

    private static WebURL remoteCacheKey(WebURL url) {
        return url.getRawFragment() == null ? url : WebURL.newBuilder(url).setRawFragment(null).build();
    }

    /// Refreshes metadata only if the 304 identifies the stored response and its index entry is unchanged.
    /// Evicts the entry when the response specifies `no-store`; I/O failures while saving are logged.
    ///
    /// @param info the 304 response metadata
    /// @param requestHeaders the headers sent with the conditional request, keyed by lowercase names
    public void refreshRemoteCache(UrlResponseInfo info, Map<String, String> requestHeaders) {
        if (info.responseCode() != HttpURLConnection.HTTP_NOT_MODIFIED)
            return;

        WebURL url = remoteCacheKey(info.url());
        @Unmodifiable List<String> cacheControlValues = info.headers().allValues("cache-control");
        @Nullable String responseExpires = info.headers().firstValue("expires").orElse(null);
        @Nullable String responseTag = info.headers().firstValue("etag").filter(StringUtils::isNotBlank).orElse(null);
        @Nullable String responseLastModified = info.headers().firstValue("last-modified").filter(StringUtils::isNotBlank).orElse(null);

        lock.writeLock().lock();
        try {
            @Nullable ETagItem item = index.get(url);
            if (item == null || !item.matches(info, requestHeaders))
                return;

            @Nullable String eTag = StringUtils.isNotBlank(item.eTag) ? item.eTag : responseTag;
            @Nullable String remoteLastModified = StringUtils.isNotBlank(item.remoteLastModified) ? item.remoteLastModified : responseLastModified;
            @Nullable String cacheControl = cacheControlValues.isEmpty() ? item.cacheControl : String.join(",", cacheControlValues);
            @Nullable String expiresHeader = responseExpires != null ? responseExpires : item.expiresHeader;

            long expires = item.expires;
            if (cacheControl != null) {
                CachePolicy policy = CachePolicy.parse(info, cacheControl, expiresHeader);
                if (policy.noStore()) {
                    index.remove(url);
                    saveETagIndex(entries -> entries.remove(url, item));
                    return;
                }
                expires = policy.expires();
                // Keep an already-expired timestamp as-is so revalidation does not rewrite the index solely to zero it.
                if (expires == 0L && item.expires <= info.requestTimeMillis())
                    expires = item.expires;
            } else {
                // Older indexes do not record whether the original response required revalidation.
                expiresHeader = item.expiresHeader;
            }

            ETagItem updated = new ETagItem(item.url, eTag, item.hash, item.localLastModified,
                    remoteLastModified, expires, cacheControl, expiresHeader);
            if (!updated.equals(item) && item.canRefresh(responseTag, responseLastModified))
                saveETagIndex(entries -> entries.replace(url, item, updated));
        } catch (IOException e) {
            LOG.warning("Failed to update remote cache index", e);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /// Stores eligible responses and their cache fields, evicting any existing entry and returning null when storage is skipped.
    private @Nullable Path cacheData(UrlResponseInfo info, ExceptionalSupplier<CacheResult, IOException> cacheSupplier) throws IOException {
        @Nullable String eTag = info.headers().firstValue("etag").orElse(null);
        @Nullable String lastModified = info.headers().firstValue("last-modified").orElse(null);
        WebURL url = remoteCacheKey(info.url());
        String cacheControl = String.join(",", info.headers().allValues("cache-control"));
        @Nullable String expiresHeader = info.headers().firstValue("expires").orElse(null);
        CachePolicy policy = CachePolicy.parse(info, cacheControl, expiresHeader);
        if (policy.noStore()) {
            removeRemoteEntry(url);
            return null;
        }

        long expires = policy.expires();
        boolean freshByMaxAge = policy.hasMaxAge() && expires > System.currentTimeMillis();
        if (!freshByMaxAge && StringUtils.isBlank(eTag) && StringUtils.isBlank(lastModified)) {
            removeRemoteEntry(url);
            return null;
        }

        CacheResult cacheResult = cacheSupplier.get();
        ETagItem eTagItem = new ETagItem(url.toString(),
                eTag,
                cacheResult.hash,
                Files.getLastModifiedTime(cacheResult.cachedFile).toMillis(),
                lastModified,
                expires,
                cacheControl,
                expiresHeader);
        lock.writeLock().lock();
        try {
            index.compute(url, updateEntity(eTagItem, true));
            saveETagIndex();
        } finally {
            lock.writeLock().unlock();
        }
        return cacheResult.cachedFile;
    }

    private static final class CacheResult {
        public String hash;
        public Path cachedFile;

        public CacheResult(String hash, Path cachedFile) {
            this.hash = hash;
            this.cachedFile = cachedFile;
        }
    }

    /// Creates a merge operation that selects an entry and removes replaced content when its hash differs.
    private BiFunction<WebURL, @Nullable ETagItem, ETagItem> updateEntity(ETagItem newItem, boolean force) {
        return (key, oldItem) -> {
            if (oldItem == null) {
                return newItem;
            } else if (force || oldItem.compareTo(newItem) < 0) {
                if (!oldItem.hash.equalsIgnoreCase(newItem.hash)) {
                    Path cached = getFile(SHA1, oldItem.hash);
                    try {
                        Files.deleteIfExists(cached);
                    } catch (IOException e) {
                        LOG.warning("Cannot delete old file");
                    }
                }
                return newItem;
            } else {
                return oldItem;
            }
        };
    }

    /// Merges persisted indexes using normalized URL keys and the entry replacement policy.
    @SafeVarargs
    private LinkedHashMap<WebURL, ETagItem> joinETagIndexes(@Nullable Collection<ETagItem>... indexes) {
        var eTags = new LinkedHashMap<WebURL, ETagItem>();
        for (@Nullable Collection<ETagItem> eTagItems : indexes) {
            if (eTagItems != null) {
                for (ETagItem eTag : eTagItems) {
                    eTags.compute(WebURL.parse(eTag.url), updateEntity(eTag, false));
                }
            }
        }
        return eTags;
    }

    /// Saves the in-memory index, merging changes detected on disk.
    ///
    /// @throws IOException if the index cannot be read or written
    public void saveETagIndex() throws IOException {
        saveETagIndex(null);
    }

    /// Applies a conditional change to the locked disk snapshot, skipping the write on a mismatch.
    /// A null change saves pending in-memory updates using the normal merge policy.
    private void saveETagIndex(@Nullable Predicate<Map<WebURL, ETagItem>> change) throws IOException {
        try (FileChannel channel = FileChannel.open(indexFile, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
             @SuppressWarnings("unused") FileLock lock = channel.lock()) {
            @Nullable FileTime lastModified = Lang.ignoringException(() -> Files.getLastModifiedTime(indexFile));
            if (change != null) {
                // A concurrent write can have the same timestamp as our snapshot.
                try {
                    @Nullable ETagIndex disk = readIndex(channel);
                    index = disk == null ? new LinkedHashMap<>() : joinETagIndexes(disk.eTag);
                } catch (JsonSyntaxException e) {
                    throw new IOException("Cannot read the remote cache index", e);
                }
                indexFileLastModified = lastModified;
                if (!change.test(index))
                    return;
            } else if (lastModified == null || indexFileLastModified == null || indexFileLastModified.compareTo(lastModified) < 0) {
                try {
                    @Nullable ETagIndex disk = readIndex(channel);
                    if (disk != null)
                        index = joinETagIndexes(index.values(), disk.eTag);
                } catch (JsonSyntaxException ignored) {
                }
            }

            channel.truncate(0);
            BufferedWriter writer = new BufferedWriter(Channels.newWriter(channel, UTF_8));
            GSON.toJson(new ETagIndex(index.values()), writer);
            writer.flush();
            channel.force(true);

            this.indexFileLastModified = Lang.ignoringException(() -> Files.getLastModifiedTime(indexFile));
        }
    }

    /// Reads an index at the current channel position without closing the channel. An empty file yields null.
    private static @Nullable ETagIndex readIndex(FileChannel channel) {
        return GSON.fromJson(new BufferedReader(Channels.newReader(channel, UTF_8)), ETagIndex.class);
    }

    private record ETagIndex(Collection<ETagItem> eTag) {
        public ETagIndex() {
            this(new HashSet<>());
        }

        private ETagIndex(Collection<ETagItem> eTag) {
            this.eTag = new HashSet<>(eTag);
        }
    }

    /// Parsed HTTP storage and freshness rules for a private cache.
    ///
    /// @param noStore whether the response must be excluded from the URL index
    /// @param hasMaxAge whether a max-age directive was supplied for a storable response
    /// @param expires the exclusive expiration time in epoch milliseconds, or zero to require validation
    @NotNullByDefault
    record CachePolicy(boolean noStore, boolean hasMaxAge, long expires) {
        /// Recommended upper bound for delta-seconds overflow (RFC 9111 §1.2.2).
        static final long MAX_DELTA_SECONDS = 1L << 31;

        /// Parses the effective Cache-Control and Expires headers using the response timing and Age.
        static CachePolicy parse(UrlResponseInfo info, String cacheControl, @Nullable String expiresHeader) {
            boolean noCache = false;
            @Nullable String maxAge = null;
            for (int start = 0, end; start < cacheControl.length(); start = end + 1) {
                end = directiveEnd(cacheControl, start);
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
            return new CachePolicy(false, maxAge != null, noCache ? 0L : expirationTime(info, maxAge, expiresHeader));
        }

        /// Finds the next comma outside a quoted directive argument, or the end of the field.
        private static int directiveEnd(String value, int start) {
            boolean quoted = false;
            for (int i = start; i < value.length(); i++) {
                char c = value.charAt(i);
                if (c == '"')
                    quoted = !quoted;
                else if (quoted && c == '\\')
                    i++;
                else if (!quoted && c == ',')
                    return i;
            }
            return value.length();
        }

        /// Computes the freshness deadline accounting for apparent age and request latency (RFC 9111 §4.2.3).
        private static long expirationTime(UrlResponseInfo info, @Nullable String maxAge, @Nullable String expiresHeader) {
            try {
                long requestTime = info.requestTimeMillis();
                long date = info.headers().firstValue("date").map(CachePolicy::parseDate).orElse(requestTime);
                long ageSeconds = info.headers().firstValue("age").map(CachePolicy::parseDeltaSeconds).orElse(0L);
                if (ageSeconds < 0L || ageSeconds >= MAX_DELTA_SECONDS)
                    return 0L;

                long lifetimeMillis;
                if (maxAge != null) {
                    long maxAgeSeconds = parseDeltaSeconds(maxAge);
                    if (maxAgeSeconds <= 0L)
                        return 0L;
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
    private record ETagItem(String url, @Nullable String eTag, String hash, @SerializedName("local") long localLastModified,
                            @SerializedName("remote") @Nullable String remoteLastModified, long expires,
                            @Nullable String cacheControl, @Nullable String expiresHeader) {

        /// Checks that the request targeted this entry and the response does not contradict its validator.
        private boolean matches(UrlResponseInfo info, Map<String, String> requestHeaders) {
            @Nullable String responseTag = info.headers().firstValue("etag").filter(StringUtils::isNotBlank).orElse(null);
            if (responseTag != null && StringUtils.isNotBlank(eTag) && !weakETag(responseTag).equals(weakETag(eTag)))
                return false;
            @Nullable String responseDate = info.headers().firstValue("last-modified").filter(StringUtils::isNotBlank).orElse(null);
            if (responseDate != null && StringUtils.isNotBlank(remoteLastModified) && !responseDate.equals(remoteLastModified))
                return false;
            if (StringUtils.isNotBlank(eTag))
                return eTag.equals(requestHeaders.get("if-none-match"));
            return StringUtils.isNotBlank(remoteLastModified)
                    && remoteLastModified.equals(requestHeaders.get("if-modified-since"));
        }

        /// Checks whether a matching 304 also identifies this entry for update (RFC 9111 §4.3.4).
        private boolean canRefresh(@Nullable String responseTag, @Nullable String responseLastModified) {
            if (responseTag != null && !responseTag.startsWith("W/"))
                return responseTag.equals(eTag);
            return (responseTag != null && StringUtils.isNotBlank(eTag) && weakETag(responseTag).equals(weakETag(eTag)))
                    || (responseLastModified != null && responseLastModified.equals(remoteLastModified));
        }

        /// Normalizes an entity tag for weak comparison by trimming and dropping a leading `W/` (RFC 9110 §8.8.3.2).
        private static String weakETag(String eTag) {
            String trimmed = eTag.trim();
            return trimmed.startsWith("W/") ? trimmed.substring(2) : trimmed;
        }

        /// Compares remote modification dates for the same URL, preferring entries without a parseable date.
        public int compareTo(ETagItem other) {
            if (!url.equals(other.url) && !WebURL.parse(url).equals(WebURL.parse(other.url)))
                throw new IllegalArgumentException();

            ZonedDateTime thisTime = Lang.ignoringException(() -> ZonedDateTime.parse(remoteLastModified, DateTimeFormatter.RFC_1123_DATE_TIME), null);
            ZonedDateTime otherTime = Lang.ignoringException(() -> ZonedDateTime.parse(other.remoteLastModified, DateTimeFormatter.RFC_1123_DATE_TIME), null);
            if (thisTime == null && otherTime == null) return 0;
            else if (thisTime == null) return 1;
            else if (otherTime == null) return -1;
            else return thisTime.compareTo(otherTime);
        }
    }

    private static CacheRepository instance = new CacheRepository();

    public static CacheRepository getInstance() {
        return instance;
    }

    public static void setInstance(CacheRepository instance) {
        CacheRepository.instance = instance;
    }

    public static final String SHA1 = "SHA-1";

    public static class CacheExpiredException extends IOException {
        private final long expires;

        public CacheExpiredException(long expires) {
            this.expires = expires;
        }

        public CacheExpiredException(String message, long expires) {
            super(message);
            this.expires = expires;
        }

        public long getExpires() {
            return expires;
        }
    }
}
