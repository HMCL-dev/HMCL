// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util;

import com.google.gson.JsonSyntaxException;
import com.google.gson.annotations.SerializedName;
import org.apache.hc.core5.http.HeaderElement;
import org.apache.hc.core5.http.message.BasicHeaderValueParser;
import org.apache.hc.core5.http.message.ParserCursor;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.util.function.ExceptionalSupplier;
import org.jackhuang.hmcl.util.gson.JsonUtils;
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
import java.net.http.HttpRequest;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.jackhuang.hmcl.util.gson.JsonUtils.GSON;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Stores content-addressed files and HTTP validators in a selectable directory.
/// Until a directory is selected, cache lookups miss and optional HTTP writes
/// return `null`. Callers that require a cached file must select a directory first.
public class CacheRepository {
    /// Common directory selected by the launcher, or `null` before configuration.
    private volatile @Nullable Path commonDirectory;
    /// Root of content-addressed files, or `null` before configuration.
    private volatile @Nullable Path cacheDirectory;
    /// Location of the selected HTTP index, guarded by [#lock].
    private @Nullable Path indexFile;
    /// Last observed index timestamp, or `null` if the file did not exist or could not be read.
    private @Nullable FileTime indexFileLastModified;
    /// Remote entries keyed by URLs without fragments, guarded by [#lock].
    private LinkedHashMap<WebURL, ETagItem> index = new LinkedHashMap<>();
    /// Protects the in-memory indexes and directory changes.
    protected final ReadWriteLock lock = new ReentrantReadWriteLock();
    /// Remote writes that may have installed content not yet referenced by the index.
    /// Guarded by the write lock, as is [#replacedHashes].
    private int pendingPublications;
    /// Content to check for remaining references after concurrent publications finish.
    private final Set<String> replacedHashes = new HashSet<>();

    /// Selects the cache directory and loads its HTTP index. An unreadable
    /// index is logged and replaced in memory with an empty one.
    public void changeDirectory(Path commonDir) {
        lock.writeLock().lock();
        try {
            commonDirectory = commonDir;
            cacheDirectory = commonDir.resolve("cache");
            indexFile = cacheDirectory.resolve("etag.json");
            replacedHashes.clear();
            if (Files.isRegularFile(indexFile)) {
                try (FileChannel channel = FileChannel.open(indexFile, StandardOpenOption.READ);
                     @SuppressWarnings("unused") FileLock lock = channel.tryLock(0, Long.MAX_VALUE, true)) {
                    @Nullable FileTime lastModified = Lang.ignoringException(() -> Files.getLastModifiedTime(indexFile));
                    @Nullable ETagIndex raw = JsonUtils.GSON.fromJson(new BufferedReader(Channels.newReader(channel, UTF_8)), ETagIndex.class);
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

    /// Returns the selected common directory, or `null` before [#changeDirectory(Path)].
    public @Nullable Path getCommonDirectory() {
        return commonDirectory;
    }

    /// Returns the cache root, or `null` before [#changeDirectory(Path)].
    public @Nullable Path getCacheDirectory() {
        return cacheDirectory;
    }

    /// Resolves a validated content key in the currently configured directory.
    protected Path getFile(String algorithm, String hash) {
        hash = hash.toLowerCase(Locale.ROOT);
        return Objects.requireNonNull(getCacheDirectory()).resolve(algorithm).resolve(hash.substring(0, 2)).resolve(hash);
    }

    /// Returns whether the cached file matches the given SHA-1 digest.
    protected boolean fileExists(String algorithm, @Nullable String hash) {
        return findVerifiedFile(algorithm, hash, () -> {}) != null;
    }

    /// Returns the path actually verified, or `null` on a cache miss. The selected
    /// directory may change during verification. Cancellation propagates to the caller.
    protected @Nullable Path findVerifiedFile(String algorithm, @Nullable String hash, Runnable checkCancellation) {
        if (cacheDirectory == null || !DigestUtils.isSha1Digest(hash)) return null;
        Path file = getFile(algorithm, hash);
        return matchesFile(file, algorithm, hash, checkCancellation) ? file : null;
    }

    /// Verifies a fixed path without holding the index lock while reading file data.
    private static boolean matchesFile(Path file, String algorithm, String hash, Runnable checkCancellation) {
        if (!Files.isRegularFile(file))
            return false;
        try {
            return DigestUtils.digestToString(algorithm, file, checkCancellation).equalsIgnoreCase(hash);
        } catch (IOException e) {
            return false;
        }
    }

    /// Checks the content key and requires a configured destination for a cache write.
    private void checkHash(String hash) throws IOException {
        if (cacheDirectory == null)
            throw new IOException("Cache directory not configured");
        if (!DigestUtils.isSha1Digest(hash)) {
            throw new IOException("Not SHA-1 checksum: " + hash);
        }
    }

    /// Copies a file to the cache only if its content-addressed path is missing.
    ///
    /// @throws IOException if no directory is selected, the hash is invalid, or the copy fails
    public void tryCacheFile(Path path, String algorithm, String hash) throws IOException {
        checkHash(hash);

        Path cache = getFile(algorithm, hash);
        if (Files.isRegularFile(cache)) return;
        FileUtils.replaceFile(cache, staged -> FileUtils.copyFile(path, staged));
    }

    /// Stages a complete copy before publishing it under the supplied hash.
    /// The caller is responsible for verifying the file's contents.
    ///
    /// @return the path of the cached copy
    /// @throws IOException if no directory is selected, the hash is invalid, or publication fails
    public Path cacheFile(Path path, String algorithm, String hash) throws IOException {
        checkHash(hash);

        Path cache = getFile(algorithm, hash);
        FileUtils.replaceFile(cache, staged -> FileUtils.copyFile(path, staged));
        return cache;
    }

    /// Looks for a verified cached file or a matching local copy.
    public Optional<Path> checkExistentFile(@Nullable Path original, String algorithm, @Nullable String hash) {
        return checkExistentFile(original, algorithm, hash, () -> {});
    }

    /// Looks for a cached file, checking for cancellation while computing digests.
    /// On a miss, a matching original may be cached and replaced with a link to
    /// the cache. With a null hash, an existing original is returned unchanged.
    ///
    /// @throws java.util.concurrent.CancellationException if the check signals cancellation
    public Optional<Path> checkExistentFile(@Nullable Path original, String algorithm, @Nullable String hash,
                                            Runnable checkCancellation) {
        @Nullable Path verified = findVerifiedFile(algorithm, hash, checkCancellation);
        if (verified != null)
            return Optional.of(verified);

        if (original != null && Files.exists(original)) {
            if (hash != null) {
                try {
                    String checksum = DigestUtils.digestToString(algorithm, original, checkCancellation);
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

    /// Caches the original, then tries to replace it with a hard link to the cached
    /// copy. A file system without hard links can retain the separate original.
    ///
    /// @return the cached copy, including when the files cannot be linked
    /// @throws IOException if the supplier cannot cache the file
    protected Path restore(Path original, ExceptionalSupplier<Path, ? extends IOException> cacheSupplier) throws IOException {
        Path cache = cacheSupplier.get();
        if (original.getFileSystem() != cache.getFileSystem())
            return cache;

        // Linking may fail across volumes even with the same file system provider.
        Path link = original.resolveSibling("hmcl-link-" + UUID.randomUUID() + ".tmp");
        try {
            Files.createLink(link, cache);
            try {
                // Linking is optional. Keep the original if it cannot be replaced atomically.
                Files.move(link, original, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                // A rename between two links to the same inode can be a no-op.
                Files.deleteIfExists(link);
            }
        } catch (IOException | UnsupportedOperationException e) {
            LOG.trace("Unable to link " + original + " to " + cache, e);
        }
        return cache;
    }

    /// A verified cached response, with any HTTP content coding already removed.
    ///
    /// @param file path to the cached bytes, which may be replaced or evicted after lookup
    /// @param contentType media type with parameters, or `null` if unavailable
    @NotNullByDefault
    public record CachedResponse(Path file, @Nullable String contentType) {
    }

    /// Returns an existing cache file for the URL, ignoring its fragment.
    ///
    /// @param url the remote URL
    /// @param checkExpires whether to reject expired entries
    /// @throws IOException if the entry is missing, invalid, unreadable, or expired when checked
    public Path getCachedRemoteFile(WebURL url, boolean checkExpires) throws IOException {
        return getCachedRemoteFile(url, checkExpires, () -> {});
    }

    /// Looks up the same entry as [#getCachedRemoteFile(WebURL, boolean)], checking
    /// for cancellation during file verification.
    ///
    /// @throws java.util.concurrent.CancellationException if the check signals cancellation
    /// @throws IOException if the entry is missing, invalid, unreadable, or expired when checked
    public Path getCachedRemoteFile(WebURL url, boolean checkExpires, Runnable checkCancellation) throws IOException {
        return getCachedRemoteResponse(url, checkExpires, Map.of(), checkCancellation).file();
    }

    /// Retrieves the file and its content type from the same index entry. The URL's
    /// fragment is ignored. Only unexpired entries qualify when `checkExpires` is true.
    ///
    /// @param validators conditional headers sent for revalidation, or an empty map
    ///        to accept any version of the entry
    /// @throws java.util.concurrent.CancellationException if verification signals cancellation
    /// @throws IOException if the entry is missing, invalid, unreadable, no longer
    ///         matches the validators, or is expired when checked
    public CachedResponse getCachedRemoteResponse(WebURL url, boolean checkExpires, Map<String, String> validators,
                                                  Runnable checkCancellation) throws IOException {
        lock.readLock().lock();
        @Nullable ETagItem eTagItem;
        Path file;
        try {
            eTagItem = index.get(remoteCacheKey(url));
            if (eTagItem == null) throw new IOException("Cannot find the URL");
            file = getFile(SHA1, eTagItem.hash);
        } finally {
            lock.readLock().unlock();
        }
        if (!validators.isEmpty() && !validators.equals(eTagItem.validators()))
            throw new IOException("Cache entry changed during revalidation");
        if (checkExpires && System.currentTimeMillis() > eTagItem.expires)
            throw new CacheExpiredException(eTagItem.expires);
        if (!matchesFile(file, SHA1, eTagItem.hash, checkCancellation))
            throw new FileNotFoundException();
        return new CachedResponse(file, eTagItem.contentType);
    }

    /// Removes the URL's index entry, ignoring its fragment; the cache file is retained.
    public void removeRemoteEntry(WebURL url) {
        removeRemoteEntry(url, Map.of());
    }

    /// Removes an entry only if its conditional headers match those sent by the
    /// caller. An empty map removes any version. The cached file is retained.
    public void removeRemoteEntry(WebURL url, Map<String, String> validators) {
        lock.writeLock().lock();
        try {
            WebURL key = remoteCacheKey(url);
            @Nullable ETagItem item = index.get(key);
            if (item != null && (validators.isEmpty() || validators.equals(item.validators())))
                index.remove(key);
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

        @Nullable ETagItem eTagItem;
        lock.readLock().lock();
        try {
            eTagItem = index.get(url);
        } finally {
            lock.readLock().unlock();
        }
        return eTagItem == null ? Map.of() : eTagItem.validators();
    }

    /// Adds a conditional request header for the URL's cached validator.
    public void injectConnection(WebURL url, HttpRequest.Builder requestBuilder) {
        injectConnection(url).forEach(requestBuilder::header);
    }

    /// Caches the downloaded file and its HTTP metadata if the response is reusable.
    ///
    /// @return the cached path, or `null` if the response does not qualify for caching
    /// @throws IOException if reading the file or storing the cache entry fails
    public @Nullable Path cacheRemoteFile(UrlResponseInfo info, Path downloaded) throws IOException {
        return cacheRemoteFile(info, downloaded, () -> {});
    }

    /// Caches a reusable response, checking for cancellation while computing
    /// the file's digest and before copying it into the cache.
    ///
    /// @return the cached path, or `null` if the response does not qualify for caching
    /// @throws java.util.concurrent.CancellationException if the check signals cancellation
    /// @throws IOException if reading the file or storing the cache entry fails
    public @Nullable Path cacheRemoteFile(UrlResponseInfo info, Path downloaded,
                                          Runnable checkCancellation) throws IOException {
        return cacheData(info, info.headers().firstValue("content-type").orElse(null), () -> {
            String hash = DigestUtils.digestToString(SHA1, downloaded, checkCancellation);
            Path cached = cacheFile(downloaded, SHA1, hash);
            return new CacheResult(hash, cached);
        });
    }

    /// Caches a reusable text response encoded as UTF-8.
    ///
    /// @return the cached path, or `null` if the response does not qualify for caching
    /// @throws IOException if writing the data or cache metadata fails
    public @Nullable Path cacheText(UrlResponseInfo info, String text) throws IOException {
        return cacheBytes(info, text.getBytes(UTF_8), "text/plain; charset=UTF-8");
    }

    /// Stores a reusable response under its SHA-1, publishing only a completed copy.
    ///
    /// @return the cached path, or `null` if the response does not qualify for caching
    /// @throws IOException if writing the data or cache metadata fails
    public @Nullable Path cacheBytes(UrlResponseInfo info, byte[] bytes) throws IOException {
        return cacheBytes(info, bytes, info.headers().firstValue("content-type").orElse(null));
    }

    /// Associates the content type of the stored bytes with their URL and validators.
    private @Nullable Path cacheBytes(UrlResponseInfo info, byte[] bytes, @Nullable String contentType) throws IOException {
        return cacheData(info, contentType, () -> {
            String hash = DigestUtils.digestToString(SHA1, bytes);
            Path cached = getFile(SHA1, hash);
            FileUtils.replaceFile(cached, staged -> Files.write(staged, bytes));
            return new CacheResult(hash, cached);
        });
    }

    /// Removes the fragment while retaining the query as part of the resource identity.
    private static WebURL remoteCacheKey(WebURL url) {
        return url.getRawFragment() == null ? url : WebURL.newBuilder(url).setRawFragment(null).build();
    }

    /// Returns the cached path after storing the response metadata, or `null`
    /// without invoking the supplier when the response is not reusable.
    private @Nullable Path cacheData(UrlResponseInfo info, @Nullable String contentType,
                                     ExceptionalSupplier<CacheResult, IOException> cacheSupplier) throws IOException {
        if (cacheDirectory == null)
            return null;
        @Nullable String eTag = info.headers().firstValue("etag").orElse(null);
        @Nullable String lastModified = info.headers().firstValue("last-modified").orElse(null);
        WebURL url = remoteCacheKey(info.url());
        long expires = 0L;
        boolean freshByMaxAge = false;

        try {
            String cacheControl = String.join(",", info.headers().allValues("cache-control"));
            @Nullable String maxAge = null;
            boolean revalidate = false;
            // Parse the entire field list before applying freshness. A later no-store
            // overrides max-age, and extension values may contain quoted commas.
            for (HeaderElement directive : BasicHeaderValueParser.INSTANCE.parseElements(cacheControl,
                    new ParserCursor(0, cacheControl.length()))) {
                String name = directive.getName();
                if ("no-store".equalsIgnoreCase(name))
                    return null;
                if ("no-cache".equalsIgnoreCase(name))
                    revalidate = true;
                if ("max-age".equalsIgnoreCase(name)) {
                    if (maxAge != null || directive.getValue() == null)
                        revalidate = true;
                    maxAge = directive.getValue();
                }
            }
            if (!revalidate) {
                if (maxAge != null) {
                    long seconds = Long.parseLong(maxAge);
                    expires = Instant.now().plusSeconds(seconds).toEpochMilli();
                    freshByMaxAge = seconds > 0;
                } else {
                    @Nullable String expiresHeader = info.headers().firstValue("expires").orElse(null);
                    if (StringUtils.isNotBlank(expiresHeader))
                        expires = ZonedDateTime.parse(expiresHeader.trim(), DateTimeFormatter.RFC_1123_DATE_TIME)
                                .toInstant().toEpochMilli();
                }
            }
        } catch (RuntimeException e) {
            LOG.warning("Failed to parse expires time", e);
        }

        if (!freshByMaxAge && StringUtils.isBlank(eTag) && StringUtils.isBlank(lastModified))
            return null;

        // Hashing and copying can run concurrently. Defer cleanup until every writer
        // has either registered its content in the index or abandoned publication.
        lock.writeLock().lock();
        try {
            pendingPublications++;
        } finally {
            lock.writeLock().unlock();
        }

        try {
            CacheResult result = cacheSupplier.get();
            var item = new ETagItem(url.toString(), eTag, result.hash,
                    Files.getLastModifiedTime(result.cachedFile).toMillis(), lastModified, expires, contentType);
            lock.writeLock().lock();
            try {
                // A directory change after copying must not publish the old file
                // in the new index or evict a valid entry from the new directory.
                if (!result.cachedFile.equals(getFile(SHA1, result.hash)))
                    return result.cachedFile;
                @Nullable ETagItem old = index.put(url, item);
                saveETagIndex();
                if (old != null && !old.hash.equalsIgnoreCase(item.hash))
                    replacedHashes.add(old.hash.toLowerCase(Locale.ROOT));
            } finally {
                lock.writeLock().unlock();
            }
            return result.cachedFile;
        } finally {
            finishPublication();
        }
    }

    /// Releases a pending publication and removes only replaced files that no
    /// URL in the completed index still references.
    private void finishPublication() {
        lock.writeLock().lock();
        try {
            if (--pendingPublications != 0 || replacedHashes.isEmpty())
                return;
            for (ETagItem item : index.values())
                replacedHashes.remove(item.hash.toLowerCase(Locale.ROOT));
            for (String hash : replacedHashes) {
                try {
                    Files.deleteIfExists(getFile(SHA1, hash));
                } catch (IOException e) {
                    LOG.warning("Cannot delete old cache file", e);
                }
            }
            replacedHashes.clear();
        } finally {
            lock.writeLock().unlock();
        }
    }

    /// Content ready to be associated with a remote URL.
    ///
    /// @param hash SHA-1 of the stored bytes
    /// @param cachedFile path where the copy was installed
    private record CacheResult(String hash, Path cachedFile) {
    }

    /// Merges entries with usable URLs and SHA-1 keys without deleting files while
    /// collecting references. The first entry wins ties in modification time.
    @SafeVarargs
    private LinkedHashMap<WebURL, ETagItem> joinETagIndexes(@Nullable Collection<ETagItem>... indexes) {
        var eTags = new LinkedHashMap<WebURL, ETagItem>();
        for (@Nullable Collection<ETagItem> eTagItems : indexes) {
            if (eTagItems != null) {
                for (@Nullable ETagItem eTag : eTagItems) {
                    if (eTag == null || eTag.url == null || !DigestUtils.isSha1Digest(eTag.hash))
                        continue;
                    @Nullable WebURL url = WebURL.tryParse(eTag.url);
                    if (url != null)
                        eTags.merge(remoteCacheKey(url), eTag, (old, next) -> old.compareTo(next) < 0 ? next : old);
                }
            }
        }
        return eTags;
    }

    /// Merges on-disk updates and writes the selected directory's HTTP index.
    ///
    /// @throws IOException if no directory is selected or the index cannot be updated
    public void saveETagIndex() throws IOException {
        lock.writeLock().lock();
        try {
            if (indexFile == null)
                throw new IOException("Cache directory not configured");
            writeETagIndex(indexFile);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /// Updates the index under both the repository write lock and an exclusive file lock.
    private void writeETagIndex(Path indexFile) throws IOException {
        try (FileChannel channel = FileChannel.open(indexFile, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
             @SuppressWarnings("unused") FileLock lock = channel.lock()) {
            @Nullable FileTime lastModified = Lang.ignoringException(() -> Files.getLastModifiedTime(indexFile));
            if (lastModified == null || indexFileLastModified == null || indexFileLastModified.compareTo(lastModified) < 0) {
                try {
                    @Nullable ETagIndex indexOnDisk = GSON.fromJson(
                            // Should not be closed
                            new BufferedReader(Channels.newReader(channel, UTF_8)),
                            ETagIndex.class
                    );
                    if (indexOnDisk != null) {
                        index = joinETagIndexes(index.values(), indexOnDisk.eTag);
                        indexFileLastModified = lastModified;
                    }
                } catch (JsonSyntaxException ignored) {
                }
            }

            channel.truncate(0);
            BufferedWriter writer = new BufferedWriter(Channels.newWriter(channel, UTF_8));
            JsonUtils.GSON.toJson(new ETagIndex(index.values()), writer);
            writer.flush();
            channel.force(true);

            this.indexFileLastModified = Lang.ignoringException(() -> Files.getLastModifiedTime(indexFile));
        }
    }

    /// Serialized snapshot of the HTTP index.
    ///
    /// @param eTag entries to persist, in arbitrary order
    private record ETagIndex(@Unmodifiable Collection<ETagItem> eTag) {
        /// Takes a snapshot independent of subsequent index updates.
        private ETagIndex(Collection<ETagItem> eTag) {
            this.eTag = Collections.unmodifiableSet(new HashSet<>(eTag));
        }
    }

    /// An entry in the persisted HTTP cache index.
    ///
    /// @param url cache key without a fragment
    /// @param eTag server validator, if available
    /// @param hash SHA-1 of the stored bytes
    /// @param localLastModified modification time of the cached copy in epoch milliseconds
    /// @param remoteLastModified server modification date, if available
    /// @param expires expiration time in epoch milliseconds, or zero for immediate revalidation
    /// @param contentType content type of the stored bytes, if known
    private record ETagItem(String url, @Nullable String eTag, String hash, @SerializedName("local") long localLastModified,
                            @SerializedName("remote") @Nullable String remoteLastModified, long expires,
                            @Nullable String contentType) {

        /// Returns the preferred validator for a conditional GET, or an empty map if none is available.
        private @Unmodifiable Map<String, String> validators() {
            if (StringUtils.isNotBlank(eTag))
                return Map.of("if-none-match", eTag);
            if (StringUtils.isNotBlank(remoteLastModified))
                return Map.of("if-modified-since", remoteLastModified);
            return Map.of();
        }

        /// Compares versions of the same cache key, treating missing dates as newer.
        public int compareTo(ETagItem other) {
            @Nullable ZonedDateTime thisTime = Lang.ignoringException(() -> ZonedDateTime.parse(remoteLastModified, DateTimeFormatter.RFC_1123_DATE_TIME), null);
            @Nullable ZonedDateTime otherTime = Lang.ignoringException(() -> ZonedDateTime.parse(other.remoteLastModified, DateTimeFormatter.RFC_1123_DATE_TIME), null);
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
