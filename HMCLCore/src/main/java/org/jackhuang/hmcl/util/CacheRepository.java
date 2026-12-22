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
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.jackhuang.hmcl.util.gson.JsonUtils.GSON;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

public class CacheRepository {
    private Path commonDirectory;
    private Path cacheDirectory;
    private Path indexFile;
    private FileTime indexFileLastModified;
    /// Remote entries keyed by URLs without queries or fragments; initialized by [#changeDirectory(Path)].
    private @Nullable LinkedHashMap<WebURL, ETagItem> index;
    protected final ReadWriteLock lock = new ReentrantReadWriteLock();

    public void changeDirectory(Path commonDir) {
        commonDirectory = commonDir;
        cacheDirectory = commonDir.resolve("cache");
        indexFile = cacheDirectory.resolve("etag.json");

        lock.writeLock().lock();
        try {
            if (Files.isRegularFile(indexFile)) {
                try (FileChannel channel = FileChannel.open(indexFile, StandardOpenOption.READ);
                     @SuppressWarnings("unused") FileLock lock = channel.tryLock(0, Long.MAX_VALUE, true)) {
                    FileTime lastModified = Lang.ignoringException(() -> Files.getLastModifiedTime(indexFile));
                    ETagIndex raw = JsonUtils.GSON.fromJson(new BufferedReader(Channels.newReader(channel, UTF_8)), ETagIndex.class);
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
        lock.readLock().lock();
        @Nullable ETagItem eTagItem;
        try {
            eTagItem = index.get(remoteCacheKey(url));
        } finally {
            lock.readLock().unlock();
        }
        if (eTagItem == null) throw new IOException("Cannot find the URL");
        if (StringUtils.isBlank(eTagItem.hash) || !fileExists(SHA1, eTagItem.hash)) throw new FileNotFoundException();
        if (checkExpires && System.currentTimeMillis() > eTagItem.expires)
            throw new CacheExpiredException(eTagItem.expires);

        Path file = getFile(SHA1, eTagItem.hash);
        if (Files.getLastModifiedTime(file).toMillis() != eTagItem.localLastModified) {
            String hash = DigestUtils.digestToString(SHA1, file);
            if (!Objects.equals(hash, eTagItem.hash))
                throw new IOException("This file is modified");
        }
        return file;
    }

    /// Removes the URL's index entry, ignoring its fragment; the cache file is retained.
    public void removeRemoteEntry(WebURL url) {
        lock.writeLock().lock();
        try {
            index.remove(remoteCacheKey(url));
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

    public Path cacheRemoteFile(UrlResponseInfo info, Path downloaded) throws IOException {
        return cacheData(info, () -> {
            String hash = DigestUtils.digestToString(SHA1, downloaded);
            Path cached = cacheFile(downloaded, SHA1, hash);
            return new CacheResult(hash, cached);
        });
    }

    public Path cacheText(UrlResponseInfo info, String text) throws IOException {
        return cacheBytes(info, text.getBytes(UTF_8));
    }

    public Path cacheBytes(UrlResponseInfo info, byte[] bytes) throws IOException {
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

    private static final Pattern NO_CACHE = Pattern.compile("(?i)(?:^|,)\\s*no-cache\\s*(?:[=,]|$)");

    private static final Pattern MAX_AGE = Pattern.compile("(s-maxage|max-age)=(?<time>[0-9]+)");

    /// Computes the expiration time from the effective cache headers, or returns zero if validation is required.
    private static long expirationTime(String cacheControl, @Nullable String expiresHeader) {
        if (NO_CACHE.matcher(cacheControl).find())
            return 0L;
        try {
            Matcher matcher = MAX_AGE.matcher(cacheControl);
            if (matcher.find())
                return Instant.now().plusSeconds(Long.parseLong(matcher.group("time"))).toEpochMilli();

            if (StringUtils.isNotBlank(expiresHeader)) {
                return ZonedDateTime.parse(expiresHeader.trim(), DateTimeFormatter.RFC_1123_DATE_TIME)
                        .toInstant().toEpochMilli();
            }
        } catch (RuntimeException e) {
            LOG.warning("Failed to parse expires time", e);
        }
        return 0L;
    }

    public void refreshRemoteCache(UrlResponseInfo info, Map<String, String> requestHeaders) {
        var url = remoteCacheKey(info.url());
        List<String> cacheControlValues = info.headers().allValues("cache-control");
        String expiresHeader = info.headers().firstValue("expires").orElse(null);
        if (cacheControlValues.isEmpty() && expiresHeader == null)
            return;

        lock.writeLock().lock();
        try {
            var item = index.get(url);
            var validators = injectConnection(url);
            if (item == null || validators.isEmpty() || !requestHeaders.entrySet().containsAll(validators.entrySet()))
                return;

            String cacheControl = cacheControlValues.isEmpty() ? item.cacheControl : String.join(",", cacheControlValues);
            if (cacheControl == null)
                return;
            if (expiresHeader == null)
                expiresHeader = item.expiresHeader;

            if (cacheControl.contains("no-store")) {
                index.remove(url);
                saveETagIndex(url);
                return;
            }

            long expires = expirationTime(cacheControl, expiresHeader);
            if (expires == item.expires && cacheControl.equals(item.cacheControl)
                    && Objects.equals(expiresHeader, item.expiresHeader))
                return;
            index.put(url, new ETagItem(item.url, item.eTag, item.hash, item.localLastModified,
                    item.remoteLastModified, expires, cacheControl, expiresHeader));
            saveETagIndex();
        } catch (IOException e) {
            LOG.warning("Failed to save refreshed cache entry", e);
        } finally {
            lock.writeLock().unlock();
        }
    }

    private Path cacheData(UrlResponseInfo info, ExceptionalSupplier<CacheResult, IOException> cacheSupplier) throws IOException {
        String eTag = info.headers().firstValue("etag").orElse(null);
        String lastModified = info.headers().firstValue("last-modified").orElse(null);
        WebURL url = remoteCacheKey(info.url());
        String cacheControl = String.join(",", info.headers().allValues("cache-control"));
        if (cacheControl.contains("no-store"))
            return null;

        String expiresHeader = info.headers().firstValue("expires").orElse(null);
        long expires = expirationTime(cacheControl, expiresHeader);
        Matcher maxAge = MAX_AGE.matcher(cacheControl);
        boolean freshByMaxAge = expires > System.currentTimeMillis() && maxAge.find() && maxAge.group(1).equals("max-age");
        if (!freshByMaxAge && StringUtils.isBlank(eTag) && StringUtils.isBlank(lastModified))
            return null;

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

    public void saveETagIndex() throws IOException {
        saveETagIndex(null);
    }

    private void saveETagIndex(WebURL evictedUrl) throws IOException {
        try (FileChannel channel = FileChannel.open(indexFile, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
             @SuppressWarnings("unused") FileLock lock = channel.lock()) {
            @Nullable FileTime lastModified = Lang.ignoringException(() -> Files.getLastModifiedTime(indexFile));
            if (lastModified == null || indexFileLastModified == null || indexFileLastModified.compareTo(lastModified) < 0) {
                try {
                    ETagIndex indexOnDisk = GSON.fromJson(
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

            if (evictedUrl != null)
                index.remove(evictedUrl);

            channel.truncate(0);
            BufferedWriter writer = new BufferedWriter(Channels.newWriter(channel, UTF_8));
            JsonUtils.GSON.toJson(new ETagIndex(index.values()), writer);
            writer.flush();
            channel.force(true);

            this.indexFileLastModified = Lang.ignoringException(() -> Files.getLastModifiedTime(indexFile));
        }
    }

    private record ETagIndex(Collection<ETagItem> eTag) {
        public ETagIndex() {
            this(new HashSet<>());
        }

        private ETagIndex(Collection<ETagItem> eTag) {
            this.eTag = new HashSet<>(eTag);
        }
    }

    private record ETagItem(String url, String eTag, String hash, @SerializedName("local") long localLastModified,
                            @SerializedName("remote") String remoteLastModified, long expires,
                            String cacheControl, String expiresHeader) {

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

        @Override
        public @NotNull String toString() {
            return "ETagItem[" +
                    "url='" + url + '\'' +
                    ", eTag='" + eTag + '\'' +
                    ", hash='" + hash + '\'' +
                    ", localLastModified=" + localLastModified +
                    ", remoteLastModified='" + remoteLastModified + '\'' +
                    ", expires=" + expires +
                    ']';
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
