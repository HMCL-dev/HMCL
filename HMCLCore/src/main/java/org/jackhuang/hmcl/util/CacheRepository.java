// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util;

import com.google.gson.JsonSyntaxException;
import com.google.gson.annotations.SerializedName;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.util.function.ExceptionalSupplier;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.UrlResponseInfo;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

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
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Stores content-addressed files and HTTP validators in a selectable directory.
/// Until a directory is selected, cache lookups miss and optional HTTP writes
/// return `null`. Callers that require a cached file must select a directory first.
public class CacheRepository {
    /// Common directory selected by the launcher, or `null` before configuration.
    private volatile @Nullable Path commonDirectory;
    /// Root of content-addressed files, or `null` before configuration.
    private volatile @Nullable Path cacheDirectory;
    /// Serializes index writers in this JVM before they acquire the OS file lock.
    private static final Object INDEX_WRITE_LOCK = new Object();
    /// Location of the selected HTTP index, guarded by [#lock].
    private @Nullable Path indexFile;
    /// Identity and timestamp of the last index read or written by this repository.
    private @Nullable BasicFileAttributes indexAttributes;
    /// Remote entries keyed by URLs without fragments, guarded by [#lock].
    private LinkedHashMap<WebURL, ETagItem> index = new LinkedHashMap<>();
    /// Local edits to apply over a newer on-disk index, including removed URLs.
    private final Set<WebURL> changedUrls = new HashSet<>();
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
            changedUrls.clear();
            if (Files.isRegularFile(indexFile)) {
                indexAttributes = Files.readAttributes(indexFile, BasicFileAttributes.class);
                @Nullable ETagIndex raw = JsonUtils.fromJsonFile(indexFile, ETagIndex.class);
                index = raw != null ? readEntries(raw.eTag) : new LinkedHashMap<>();
            } else {
                index = new LinkedHashMap<>();
                indexAttributes = null;
            }
        } catch (Exception e) {
            LOG.warning("Unable to read index file", e);
            index = new LinkedHashMap<>();
            indexAttributes = null;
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
        return findVerifiedFile(algorithm, hash) != null;
    }

    /// Returns the path actually verified, or `null` on a cache miss. The selected
    /// directory may change during verification.
    protected @Nullable Path findVerifiedFile(String algorithm, @Nullable String hash) {
        if (cacheDirectory == null || !DigestUtils.isSha1Digest(hash)) return null;
        Path file = getFile(algorithm, hash);
        return matchesFile(file, algorithm, hash) ? file : null;
    }

    /// Verifies a fixed path without holding the index lock while reading file data.
    private static boolean matchesFile(Path file, String algorithm, String hash) {
        if (!Files.isRegularFile(file))
            return false;
        try {
            return DigestUtils.digestToString(algorithm, file).equalsIgnoreCase(hash);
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

    /// Returns a verified cache file or a matching original installed in the cache.
    /// An existing original without an expected hash is returned unchanged.
    /// Returns an empty result if neither file qualifies or caching fails.
    public Optional<Path> checkExistentFile(@Nullable Path original, String algorithm, @Nullable String hash) {
        @Nullable Path verified = findVerifiedFile(algorithm, hash);
        if (verified != null)
            return Optional.of(verified);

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

    /// Returns an existing cache file for the URL, ignoring its fragment.
    ///
    /// @param url the remote URL
    /// @param checkExpires whether to reject expired entries
    /// @throws IOException if the entry is missing, invalid, unreadable, or expired when checked
    public Path getCachedRemoteFile(WebURL url, boolean checkExpires) throws IOException {
        @Nullable ETagItem item;
        Path file;
        lock.readLock().lock();
        try {
            item = index.get(remoteCacheKey(url));
            if (item == null)
                throw new IOException("Cannot find the URL");
            file = getFile(SHA1, item.hash);
        } finally {
            lock.readLock().unlock();
        }

        // Verify the path selected with the entry, even if the directory changes.
        if (!matchesFile(file, SHA1, item.hash))
            throw new FileNotFoundException();
        if (checkExpires && System.currentTimeMillis() > item.expires)
            throw new CacheExpiredException(item.expires);
        return file;
    }

    /// Removes the URL's index entry, ignoring its fragment; the cache file is retained.
    public void removeRemoteEntry(WebURL url) {
        lock.writeLock().lock();
        try {
            WebURL key = remoteCacheKey(url);
            if (index.remove(key) != null)
                changedUrls.add(key);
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

    /// Caches the downloaded file and its HTTP metadata if the response is reusable.
    ///
    /// @return the cached path, or `null` if the response does not qualify for caching
    /// @throws IOException if reading the file or storing the cache entry fails
    public @Nullable Path cacheRemoteFile(UrlResponseInfo info, Path downloaded) throws IOException {
        return cacheData(info, () -> {
            String hash = DigestUtils.digestToString(SHA1, downloaded);
            Path cached = cacheFile(downloaded, SHA1, hash);
            return new CacheResult(hash, cached);
        });
    }

    /// Caches a reusable text response encoded as UTF-8.
    ///
    /// @return the cached path, or `null` if the response does not qualify for caching
    /// @throws IOException if writing the data or cache metadata fails
    public @Nullable Path cacheText(UrlResponseInfo info, String text) throws IOException {
        return cacheBytes(info, text.getBytes(UTF_8));
    }

    /// Stores a reusable response under its SHA-1, publishing only a completed copy.
    ///
    /// @return the cached path, or `null` if the response does not qualify for caching
    /// @throws IOException if writing the data or cache metadata fails
    public @Nullable Path cacheBytes(UrlResponseInfo info, byte[] bytes) throws IOException {
        return cacheData(info, () -> {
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

    /// Matches a no-cache directive in the response.
    private static final Pattern NO_CACHE = Pattern.compile("(?i)(?:^|,)\\s*no-cache\\s*(?:[=,]|$)");

    /// Matches a shared or private cache lifetime in seconds.
    private static final Pattern MAX_AGE = Pattern.compile("(s-maxage|max-age)=(?<time>[0-9]+)");

    /// Returns the stored path, or `null` without invoking the supplier when the
    /// response is not reusable. A directory change can leave the copy unindexed.
    private @Nullable Path cacheData(UrlResponseInfo info,
                                     ExceptionalSupplier<CacheResult, IOException> cacheSupplier) throws IOException {
        @Nullable Path directory = cacheDirectory;
        if (directory == null)
            return null;
        @Nullable String eTag = info.headers().firstValue("etag").orElse(null);
        @Nullable String lastModified = info.headers().firstValue("last-modified").orElse(null);
        WebURL url = remoteCacheKey(info.url());
        long expires = 0L;
        boolean freshByMaxAge = false;

        expires:
        try {
            String cacheControl = String.join(",", info.headers().allValues("cache-control"));
            if (StringUtils.isNotBlank(cacheControl)) {
                if (cacheControl.contains("no-store"))
                    return null;

                if (NO_CACHE.matcher(cacheControl).find())
                    break expires;

                Matcher matcher = MAX_AGE.matcher(cacheControl);
                if (matcher.find()) {
                    long seconds = Long.parseLong(matcher.group("time"));
                    expires = Instant.now().plusSeconds(seconds).toEpochMilli();
                    freshByMaxAge = seconds > 0 && matcher.group(1).equals("max-age");
                    break expires;
                }
            }

            @Nullable String expiresHeader = info.headers().firstValue("expires").orElse(null);
            if (StringUtils.isNotBlank(expiresHeader)) {
                expires = ZonedDateTime.parse(expiresHeader.trim(), DateTimeFormatter.RFC_1123_DATE_TIME)
                        .toInstant().toEpochMilli();
            }
        } catch (Throwable e) {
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
                    Files.getLastModifiedTime(result.cachedFile).toMillis(), lastModified, expires);
            lock.writeLock().lock();
            try {
                // A directory change after copying must not publish the old file
                // in the new index or evict a valid entry from the new directory.
                if (!directory.equals(cacheDirectory) || !result.cachedFile.equals(getFile(SHA1, result.hash)))
                    return result.cachedFile;
                @Nullable ETagItem old = index.put(url, item);
                changedUrls.add(url);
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

    /// Collects valid references without deleting files while loading the index.
    /// For duplicate URLs the first entry wins ties in modification time.
    private static LinkedHashMap<WebURL, ETagItem> readEntries(Collection<@Nullable ETagItem> entries) {
        var result = new LinkedHashMap<WebURL, ETagItem>();
        for (@Nullable ETagItem item : entries) {
            if (item == null || item.url == null || !DigestUtils.isSha1Digest(item.hash))
                continue;
            @Nullable WebURL url = WebURL.tryParse(item.url);
            if (url != null)
                result.merge(remoteCacheKey(url), item, (old, next) -> old.compareTo(next) < 0 ? next : old);
        }
        return result;
    }

    /// Merges on-disk updates and writes the selected directory's HTTP index.
    ///
    /// @throws IOException if no directory is selected or the index cannot be updated
    public void saveETagIndex() throws IOException {
        lock.writeLock().lock();
        try {
            if (indexFile == null)
                throw new IOException("Cache directory not configured");
            synchronized (INDEX_WRITE_LOCK) {
                writeETagIndex(indexFile);
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    /// Detects replacement even when the file system assigns both versions the same timestamp.
    /// Without a file key, conservatively reload the index.
    private boolean indexChanged(Path file) throws IOException {
        if (!Files.isRegularFile(file))
            return false;
        var current = Files.readAttributes(file, BasicFileAttributes.class);
        return indexAttributes == null || current.fileKey() == null
                || !current.fileKey().equals(indexAttributes.fileKey())
                || !current.lastModifiedTime().equals(indexAttributes.lastModifiedTime());
    }

    /// Updates the index under both the repository write lock and an exclusive file lock.
    private void writeETagIndex(Path indexFile) throws IOException {
        // The lock must survive replacement of the index itself.
        Path lockFile = indexFile.resolveSibling("etag.json.lock");
        Files.createDirectories(Objects.requireNonNull(indexFile.getParent()));
        try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             @SuppressWarnings("unused") FileLock fileLock = channel.lock()) {
            if (indexChanged(indexFile)) {
                try {
                    @Nullable ETagIndex onDisk = JsonUtils.fromJsonFile(indexFile, ETagIndex.class);
                    if (onDisk != null) {
                        // Only overlay local edits. An unchanged entry in memory can
                        // mask another writer's new reference to a shared file.
                        var merged = readEntries(onDisk.eTag);
                        for (WebURL url : changedUrls) {
                            @Nullable ETagItem local = index.get(url);
                            if (local == null)
                                merged.remove(url);
                            else
                                merged.put(url, local);
                        }
                        index = merged;
                    }
                } catch (JsonSyntaxException ignored) {
                    // Replace a malformed index with the entries still held in memory.
                }
            }

            FileUtils.replaceFile(indexFile, temp -> {
                try (FileChannel output = FileChannel.open(temp, StandardOpenOption.WRITE);
                     var writer = new BufferedWriter(Channels.newWriter(output, UTF_8))) {
                    JsonUtils.GSON.toJson(new ETagIndex(index.values()), writer);
                    writer.flush();
                    output.force(true);
                }
            });
            indexAttributes = Files.readAttributes(indexFile, BasicFileAttributes.class);
            changedUrls.clear();
        }
    }

    /// Serialized snapshot of the HTTP index.
    ///
    /// @param eTag entries to persist, in arbitrary order
    private record ETagIndex(@Unmodifiable Collection<@Nullable ETagItem> eTag) {
        /// Takes a snapshot independent of subsequent index updates.
        private ETagIndex(Collection<@Nullable ETagItem> eTag) {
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
    private record ETagItem(String url, @Nullable String eTag, String hash, @SerializedName("local") long localLastModified,
                            @SerializedName("remote") @Nullable String remoteLastModified, long expires) {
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

    /// Repository used by default for downloads.
    private static CacheRepository instance = new CacheRepository();

    /// Returns the default repository.
    public static CacheRepository getInstance() {
        return instance;
    }

    /// Selects the default repository for subsequent lookups.
    public static void setInstance(CacheRepository instance) {
        CacheRepository.instance = instance;
    }

    /// Digest algorithm used by the remote cache.
    public static final String SHA1 = "SHA-1";

    /// Indicates that the requested entry requires revalidation.
    public static class CacheExpiredException extends IOException {
        /// Expiration time in epoch milliseconds.
        private final long expires;

        /// Records the expiration time in epoch milliseconds.
        public CacheExpiredException(long expires) {
            this.expires = expires;
        }

        /// Records a detail message and expiration time in epoch milliseconds.
        public CacheExpiredException(@Nullable String message, long expires) {
            super(message);
            this.expires = expires;
        }

        /// Returns the expiration time in epoch milliseconds.
        public long getExpires() {
            return expires;
        }
    }
}
