// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download;

import org.glavo.url.WebURL;
import org.jackhuang.hmcl.game.Library;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.function.ExceptionalConsumer;
import org.jackhuang.hmcl.util.function.ExceptionalSupplier;
import org.jackhuang.hmcl.util.io.ChecksumMismatchException;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.IOUtils;
import org.jackhuang.hmcl.util.io.NetworkUtils;
import org.jackhuang.hmcl.util.io.UrlResponseInfo;
import org.jackhuang.hmcl.util.io.UrlResponseInfo.CacheSnapshot;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpHeaders;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.security.DigestInputStream;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

import static java.nio.file.attribute.PosixFilePermission.*;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Stores content-addressed files, HTTP responses and Minecraft libraries.
/// Each operation uses the directory selected when it starts, even if another
/// thread changes the directory while a file is being verified or copied.
@NotNullByDefault
public class CacheRepository {
    /// Digest algorithm used by the remote and library caches.
    public static final String SHA1 = "SHA-1";

    /// Shared repository retained by download tasks across directory changes.
    private static final CacheRepository INSTANCE = new CacheRepository();

    /// Used when the caller does not supply a cancellation check.
    private static final Runnable NO_CANCELLATION = () -> {};

    /// Prevents overlapping JVM file locks when repositories share a directory.
    private static final Object INDEX_WRITE_LOCK = new Object();

    /// Stable lock shared by both indexes and retained during cache cleanup.
    private static final String INDEX_LOCK_FILE = "etag.json.lock";

    /// Directories locked by the thread holding INDEX_WRITE_LOCK.
    private static final Set<Path> LOCKED_DIRECTORIES = new HashSet<>();

    /// The selected directory and its indexes, published together.
    private volatile @Nullable State state;

    /// Paths and indexes that belong to a single directory selection.
    @NotNullByDefault
    private static final class State {
        /// Root of the shared Minecraft files.
        final Path commonDirectory;
        /// Root of the content-addressed store.
        final Path cacheDirectory;
        /// Legacy directory searched for libraries missing from the store.
        final Path librariesDirectory;
        /// HTTP validators and expiry times by URL.
        final ETagIndex remote;
        /// Library coordinates and checksums.
        final LibraryIndex libraries;

        /// Selects the paths without performing any I/O on the settings thread.
        State(Path directory) {
            commonDirectory = directory;
            cacheDirectory = directory.resolve("cache");
            librariesDirectory = directory.resolve("libraries");
            remote = new ETagIndex(cacheDirectory.resolve("etag.json"));
            libraries = new LibraryIndex(cacheDirectory.resolve("index.json"));
        }

        /// Returns null for a missing or corrupt body. Other read failures leave the entry intact.
        @Nullable Path verify(ETagIndex.Entry item, Runnable checkCancellation) throws IOException {
            Path file = resolveFile(cacheDirectory, SHA1, item.hash());
            try {
                if (!Files.readAttributes(file, BasicFileAttributes.class).isRegularFile())
                    return null;
                ChecksumMismatchException.verifyChecksum(file, SHA1, item.hash(), checkCancellation);
                return file;
            } catch (NoSuchFileException | ChecksumMismatchException e) {
                return null;
            }
        }

        /// Removes a superseded response only if neither index still references it.
        /// Called while holding the directory's index file lock.
        void discard(String hash) {
            try {
                if (!libraries.references(hash))
                    Files.deleteIfExists(resolveFile(cacheDirectory, SHA1, hash));
            } catch (IOException e) {
                LOG.warning("Unable to remove old cache file", e);
            }
        }
    }

    /// Returns the shared repository used by default for downloads.
    public static CacheRepository getInstance() {
        return INSTANCE;
    }

    /// Creates an unconfigured repository. Lookups miss and optional HTTP writes
    /// return `null` until a directory is selected.
    public CacheRepository() {
    }

    /// Creates a repository with an initial HTTP snapshot. Library mappings load on demand.
    public CacheRepository(Path commonDirectory) {
        state = new State(commonDirectory);
        refresh(state.remote);
    }

    /// Switches directories immediately and defers index reads to the first lookup.
    /// Operations already in progress may still update the previous directory.
    public void changeDirectory(Path commonDirectory) {
        state = new State(commonDirectory);
    }

    /// Clears the selected cache, keeping its lock and preserving shared index permissions when possible.
    ///
    /// @throws IOException if the cache cannot be locked or a file cannot be removed
    public void clear(Path commonDirectory) throws IOException {
        @Nullable State current = state;
        if (current == null || !current.commonDirectory.equals(commonDirectory))
            return;
        Path directory = current.cacheDirectory;
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
            return;

        withIndexLock(directory, () -> {
            Path lock = directory.resolve(INDEX_LOCK_FILE);
            Path etag = current.remote.file;
            Path libraries = current.libraries.file;
            try (var files = Files.newDirectoryStream(directory)) {
                for (Path file : files) {
                    if (file.equals(lock))
                        continue;
                    if (Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS))
                        FileUtils.deleteDirectory(file);
                    else if (!file.equals(etag) && !file.equals(libraries))
                        Files.deleteIfExists(file);
                }
                // Free the cached content before staging the empty indexes.
                try {
                    resetIndex(etag, "{\"eTag\":[]}");
                } finally {
                    resetIndex(libraries, "{\"libraries\":[]}");
                }
            } finally {
                // A partial cleanup also invalidates both in-memory snapshots.
                State selected = stateForUpdate(current);
                selected.remote.invalidate();
                selected.libraries.invalidate();
            }
            return null;
        });
    }

    /// Preserves POSIX access when an empty snapshot can be staged, otherwise removes the index.
    private static void resetIndex(Path file, String emptyIndex) throws IOException {
        if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                && Files.getFileAttributeView(file, PosixFileAttributeView.class) != null) {
            try {
                FileUtils.replaceFile(file, temp -> Files.writeString(temp, emptyIndex, StandardOpenOption.WRITE));
                return;
            } catch (IOException e) {
                LOG.trace("Unable to preserve cache index permissions for " + file, e);
            }
        }
        Files.deleteIfExists(file);
    }

    /// Returns the selected common directory, or `null` before configuration.
    public @Nullable Path getCommonDirectory() {
        @Nullable State current = state;
        return current == null ? null : current.commonDirectory;
    }

    /// Returns the cache root, or `null` before configuration.
    public @Nullable Path getCacheDirectory() {
        @Nullable State current = state;
        return current == null ? null : current.cacheDirectory;
    }

    /// Captures the directory for an operation that requires persistent storage.
    private State requireState() throws IOException {
        @Nullable State current = state;
        if (current == null)
            throw new IOException("Cache directory not configured");
        return current;
    }

    /// Resolves a validated content key under the captured cache root.
    private static Path resolveFile(Path cacheDirectory, String algorithm, String hash) {
        hash = hash.toLowerCase(Locale.ROOT);
        return cacheDirectory.resolve(algorithm).resolve(hash.substring(0, 2)).resolve(hash);
    }

    /// Returns a verified file in the captured directory, or `null` on a cache miss.
    private static @Nullable Path findVerifiedFile(Path cacheDirectory, String algorithm, @Nullable String hash,
                                                   Runnable checkCancellation) {
        if (hash == null || !DigestUtils.isSha1Digest(hash))
            return null;
        Path file = resolveFile(cacheDirectory, algorithm, hash);
        return matchesFile(file, algorithm, hash, checkCancellation) ? file : null;
    }

    /// Checks the digest of a regular file, treating read failures as cache misses.
    private static boolean matchesFile(Path file, String algorithm, String hash, Runnable checkCancellation,
                                       LinkOption... options) {
        if (!Files.isRegularFile(file, options))
            return false;
        try {
            return DigestUtils.digestToString(algorithm, file, checkCancellation).equalsIgnoreCase(hash);
        } catch (IOException e) {
            return false;
        }
    }

    /// Resolves the destination of a caller-supplied content key.
    private Path cachePath(String algorithm, String hash) throws IOException {
        State current = requireState();
        if (!DigestUtils.isSha1Digest(hash))
            throw new IOException("Not SHA-1 checksum: " + hash);
        return resolveFile(current.cacheDirectory, algorithm, hash);
    }

    /// Reuses a verified file or installs a verified copy of the source.
    ///
    /// @throws IOException if publication fails and no matching copy can be reused
    private static void store(Path target, String algorithm, String hash, ExceptionalSupplier<InputStream, IOException> source) throws IOException {
        for (int attempt = 0; attempt < 2; attempt++) {
            if (matchesFile(target, algorithm, hash, NO_CANCELLATION, LinkOption.NOFOLLOW_LINKS))
                return;
            try {
                FileUtils.replacePrivateFile(target, staged -> copyAndVerify(source, staged, algorithm, hash));
                return;
            } catch (NoSuchFileException e) {
                // A concurrent cache clear can remove the staging file before the move.
                if (attempt > 0)
                    throw e;
            } catch (AccessDeniedException | FileAlreadyExistsException e) {
                // Windows can deny replacement while a reader has the winning copy open.
                if (!matchesFile(target, algorithm, hash, NO_CANCELLATION, LinkOption.NOFOLLOW_LINKS))
                    throw e;
                return;
            }
        }
    }

    /// Verifies the bytes copied on each attempt, even if the source changed after hashing.
    private static void copyAndVerify(ExceptionalSupplier<InputStream, IOException> source, Path staged,
                                      String algorithm, String expectedHash) throws IOException {
        var digest = DigestUtils.getDigest(algorithm);
        try (var in = new DigestInputStream(source.get(), digest);
             var out = Files.newOutputStream(staged, StandardOpenOption.WRITE)) {
            in.transferTo(out);
        }
        String actualHash = HexFormat.of().formatHex(digest.digest());
        if (!expectedHash.equalsIgnoreCase(actualHash))
            throw new ChecksumMismatchException(algorithm, expectedHash, actualHash);
    }

    /// Copies a file only if its content-addressed path is missing. Existing
    /// files are not verified during bulk asset scans.
    ///
    /// @throws IOException if no directory is selected, the hash is invalid, or the copy fails
    public void tryCacheFile(Path path, String algorithm, String hash) throws IOException {
        Path cache = cachePath(algorithm, hash);
        if (!Files.isRegularFile(cache))
            store(cache, algorithm, hash, () -> Files.newInputStream(path));
    }

    /// Reuses a verified cache file or verifies the source while copying it.
    ///
    /// @return the path of the cached copy
    /// @throws IOException if no directory is selected, the hash is invalid, or publication fails
    public Path cacheFile(Path path, String algorithm, String hash) throws IOException {
        Path cache = cachePath(algorithm, hash);
        store(cache, algorithm, hash, () -> Files.newInputStream(path));
        return cache;
    }

    /// Returns the verified content-addressed file, or `null` on a cache miss.
    public @Nullable Path findCachedFile(String algorithm, String hash) {
        return findCachedFile(algorithm, hash, NO_CANCELLATION);
    }

    /// Returns the verified file as in [#findCachedFile(String, String)], checking
    /// for cancellation while hashing its contents.
    ///
    /// @throws java.util.concurrent.CancellationException if the check signals cancellation
    public @Nullable Path findCachedFile(String algorithm, String hash, Runnable checkCancellation) {
        @Nullable State current = state;
        return current == null ? null : findVerifiedFile(current.cacheDirectory, algorithm, hash, checkCancellation);
    }

    /// Lets the group of a shared index acquire the same lock even under a restrictive umask.
    private static void shareIndexLock(Path file) {
        @Nullable var view = Files.getFileAttributeView(file, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (view == null)
            return;
        for (String name : List.of("etag.json", "index.json")) {
            try {
                var index = Files.readAttributes(file.resolveSibling(name), PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!index.isRegularFile() || !index.permissions().contains(GROUP_WRITE))
                    continue;

                var lock = view.readAttributes();
                if (!lock.group().equals(index.group()))
                    view.setGroup(index.group());
                var permissions = EnumSet.of(OWNER_READ, OWNER_WRITE, GROUP_WRITE);
                if (index.permissions().contains(GROUP_READ))
                    permissions.add(GROUP_READ);
                if (!lock.permissions().equals(permissions))
                    view.setPermissions(permissions);
                return;
            } catch (NoSuchFileException ignored) {
                // Either index may be absent.
            } catch (IOException | UnsupportedOperationException e) {
                // A group member can use the lock without owning it.
                LOG.trace("Unable to adjust cache lock permissions for " + file, e);
                return;
            }
        }
    }

    /// Acquires a directory lock under INDEX_WRITE_LOCK, returning `null` on reentry.
    private static @Nullable Closeable acquireIndexLock(Path directory) throws IOException {
        // Closing a second descriptor for the same file can release the outer POSIX lock.
        for (Path locked : LOCKED_DIRECTORIES) {
            if (Files.isSameFile(locked, directory))
                return null;
        }

        Path file = directory.resolve(INDEX_LOCK_FILE);
        FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        try {
            shareIndexLock(file);
            channel.lock();
            LOCKED_DIRECTORIES.add(directory);
        } catch (Throwable e) {
            IOUtils.closeQuietly(channel, e);
            throw e;
        }
        return () -> {
            LOCKED_DIRECTORIES.remove(directory);
            channel.close();
        };
    }

    /// Allows reading the indexes without a file lock when the lock file is unavailable.
    private static @Nullable Closeable lockForReading(Path directory) {
        try {
            return acquireIndexLock(directory);
        } catch (IOException | UnsupportedOperationException | OverlappingFileLockException e) {
            LOG.trace("Reading cache indexes without a file lock in " + directory, e);
            return null;
        }
    }

    /// Serializes index updates and reclamation across repositories.
    <T extends @Nullable Object> T withIndexLock(Path directory, ExceptionalSupplier<T, IOException> action) throws IOException {
        Files.createDirectories(directory);
        synchronized (INDEX_WRITE_LOCK) {
            try (@SuppressWarnings("unused") @Nullable Closeable lock = acquireIndexLock(directory)) {
                return action.get();
            }
        }
    }

    /// Uses the live indexes if the original directory was selected again.
    /// Called under the index lock during an update.
    private State stateForUpdate(State original) {
        @Nullable State active = state;
        if (active == null || active == original)
            return original;
        try {
            return Files.isSameFile(active.cacheDirectory, original.cacheDirectory) ? active : original;
        } catch (IOException ignored) {
            // The newly selected cache may not exist yet.
            return original;
        }
    }

    /// Stages new content outside the lock and verifies reused files at publication.
    private Path publish(State current, String hash, ExceptionalSupplier<InputStream, IOException> source,
                         ExceptionalConsumer<Path, IOException> update) throws IOException {
        Path target = resolveFile(current.cacheDirectory, SHA1, hash);
        boolean existing = Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS);
        if (!existing)
            store(target, SHA1, hash, source);
        return withIndexLock(current.cacheDirectory, () -> {
            // Older launchers linked cache files to mutable originals. Timestamps cannot prove a hit.
            if (existing || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS))
                store(target, SHA1, hash, source);
            update.accept(target);
            return target;
        });
    }

    /// Rechecks a changed index under the same lock used for replacements.
    private static void refresh(CacheIndex index) {
        synchronized (INDEX_WRITE_LOCK) {
            try {
                if (index.needsRefresh()) {
                    try (@SuppressWarnings("unused") @Nullable Closeable lock = lockForReading(index.file.getParent())) {
                        index.reload();
                    }
                } else {
                    index.loaded = true;
                }
            } catch (IOException e) {
                index.invalidate();
                LOG.warning("Unable to refresh " + index.file, e);
            }
        }
    }

    /// Skips indexed libraries during bulk scans of installed files.
    public void tryCacheLibrary(Library library, Path jar) {
        tryCacheLibrary(library, jar, null);
    }

    /// Caches a verified installation. A legacy source means the indexed copy was unavailable.
    public void tryCacheLibrary(Library library, Path jar, @Nullable Path restoredFrom) {
        @Nullable State current = state;
        if (current == null)
            return;
        if (restoredFrom == null || !restoredFrom.startsWith(current.librariesDirectory)) {
            if (!current.libraries.loaded)
                refresh(current.libraries);
            if (current.libraries.contains(library.name()))
                return;
        }

        try {
            @Nullable String hash = library.getDownload().getSha1();
            if (hash != null) {
                if (hash.equalsIgnoreCase(DigestUtils.digestToString(SHA1, jar)))
                    cacheLibrary(current, library, jar, false);
            } else if (library.checksums() != null && !library.checksums().isEmpty() && library.validateChecksums(jar)) {
                cacheLibrary(current, library, jar, true);
            }
        } catch (IOException e) {
            LOG.warning("Unable to cache library " + jar, e);
        }
    }

    /// Finds a cached library or a legacy file matching the available checksums.
    /// Migration is deferred until the caller has installed the library.
    public Optional<Path> getLibrary(Library library) {
        @Nullable State current = state;
        if (current == null)
            return Optional.empty();
        var info = library.getDownload();
        @Nullable String hash = info.getSha1();
        if (hash != null) {
            @Nullable Path cached = findVerifiedFile(current.cacheDirectory, SHA1, hash, NO_CANCELLATION);
            if (cached != null)
                return Optional.of(cached);
        } else {
            refresh(current.libraries);
            for (String candidate : current.libraries.forgeHashes(library.name())) {
                @Nullable Path file = findVerifiedFile(current.cacheDirectory, SHA1, candidate, NO_CANCELLATION);
                if (file != null && library.validateChecksums(file))
                    return Optional.of(file);
            }
        }

        Path jar = current.librariesDirectory.resolve(info.getPath());
        if (!Files.isRegularFile(jar))
            return Optional.empty();
        return Optional.of(jar).filter(hash == null ? library::validateChecksums
                : file -> matchesFile(file, SHA1, hash, NO_CANCELLATION));
    }

    /// Stores a verified library and records its checksum in the library index.
    ///
    /// @param library the library to cache
    /// @param path the verified file
    /// @param forge whether this is a Forge library
    /// @return the path of the cached copy
    /// @throws IOException if no directory is selected or hashing or copying fails
    public Path cacheLibrary(Library library, Path path, boolean forge) throws IOException {
        return cacheLibrary(requireState(), library, path, forge);
    }

    /// Publishes a library to the directory captured before verification.
    private Path cacheLibrary(State current, Library library, Path path, boolean forge) throws IOException {
        @Nullable String expected = library.getDownload().getSha1();
        String hash = expected != null && DigestUtils.isSha1Digest(expected) ? expected : DigestUtils.digestToString(SHA1, path);
        return publish(current, hash, () -> Files.newInputStream(path),
                cached -> stateForUpdate(current).libraries.add(library.name(), hash, forge));
    }

    /// A verified body, its Content-Type and the URL entry after any 304 update.
    ///
    /// @param file path to the verified bytes, which may be replaced or evicted after lookup
    /// @param contentType the response Content-Type, or an empty string if absent
    /// @param snapshot the observed entry including any applied update, or [CacheSnapshot#MISS]
    ///        if no URL entry was used or the update removed it
    @NotNullByDefault
    public record CachedResponse(Path file, String contentType, CacheSnapshot snapshot) {
    }

    /// Returns a verified fresh response, or `null` when the request must go to the server.
    public @Nullable CachedResponse getCachedResponse(WebURL url) {
        return getCachedResponse(url, NO_CANCELLATION);
    }

    /// Returns a fresh response as in [#getCachedResponse(WebURL)], checking
    /// for cancellation while verifying the body. Stale bodies are not read.
    ///
    /// @throws java.util.concurrent.CancellationException if the check signals cancellation
    public @Nullable CachedResponse getCachedResponse(WebURL url, Runnable checkCancellation) {
        return getCachedResponse(url, null, checkCancellation);
    }

    /// Merges 304 metadata only into the entry observed before the conditional request.
    public @Nullable CachedResponse getRevalidatedResponse(UrlResponseInfo response) {
        return getRevalidatedResponse(response, NO_CANCELLATION);
    }

    /// Verifies the response body for a 304 and merges the supplied metadata.
    /// Returns `null` if the cached entry is missing, has changed or cannot be verified.
    ///
    /// @throws java.util.concurrent.CancellationException if the check signals cancellation during verification
    public @Nullable CachedResponse getRevalidatedResponse(UrlResponseInfo response, Runnable checkCancellation) {
        @Nullable CacheSnapshot snapshot = response.cacheSnapshot();
        @Unmodifiable Map<String, String> validators = snapshot == null ? Map.of() : snapshot.validators();
        if (validators.isEmpty())
            return null;

        // If-None-Match uses weak comparison. A different tag cannot validate the stored bytes.
        @Nullable String expected = validators.get("if-none-match");
        @Nullable String received = response.headers().firstValue("etag").orElse(null);
        if (expected != null && received != null
                && !StringUtils.removePrefix(expected, "W/").equals(StringUtils.removePrefix(received, "W/")))
            return null;
        return getCachedResponse(response.url(), response, checkCancellation);
    }

    /// Accepts either a fresh entry or the exact entry revalidated by the server.
    private @Nullable CachedResponse getCachedResponse(WebURL url, @Nullable UrlResponseInfo revalidated,
                                                       Runnable checkCancellation) {
        @Nullable State current = state;
        if (current == null)
            return null;
        WebURL key = remoteCacheKey(url);
        // A local miss is rechecked when preparing the request.
        if (current.remote.loaded && current.remote.get(key) == null)
            return null;
        refresh(current.remote);
        @Nullable ETagIndex.Entry item = current.remote.get(key);
        if (item == null)
            return null;
        if (revalidated == null ? item.expires() <= System.currentTimeMillis() : !item.equals(revalidated.cacheSnapshot()))
            return null;

        @Nullable Path file;
        try {
            file = current.verify(item, checkCancellation);
        } catch (IOException e) {
            LOG.trace("Unable to access cached response", e);
            return null;
        }

        String contentType = Objects.requireNonNull(item.contentType());
        @Nullable ETagIndex.Entry updated;
        if (file == null) {
            updated = null;
        } else if (revalidated != null) {
            contentType = revalidated.headers().firstValue("content-type").orElse(contentType);
            updated = mergeHeaders(item, revalidated.headers(), contentType);
        } else {
            updated = item;
        }

        CacheSnapshot snapshot = item;
        if (!item.equals(updated)) {
            try {
                boolean applied = withIndexLock(current.cacheDirectory, () -> {
                    // A checksum download can repair the body without changing the URL entry.
                    if (file == null && current.verify(item, checkCancellation) != null)
                        return false;
                    return stateForUpdate(current).remote.replace(key, item, updated);
                });
                if (!applied)
                    return null;
                snapshot = updated == null ? CacheSnapshot.MISS : updated;
            } catch (IOException e) {
                LOG.warning("Unable to update cached response metadata", e);
            }
        }
        return file == null ? null : new CachedResponse(file, contentType, snapshot);
    }

    /// A 304 replaces only the fields it supplies. An earlier Cache-Control can still override a new Expires.
    private static @Nullable ETagIndex.Entry mergeHeaders(ETagIndex.Entry item, HttpHeaders headers, String contentType) {
        @Nullable String control = cacheControl(headers, item.cacheControl());
        @Nullable String date = headers.firstValue("expires").orElse(item.expiresHeader());
        @Nullable Long expires = item.expires();
        if (control != null || date != null)
            expires = expiration(control, date, true);
        if (expires == null)
            return null;

        return new ETagIndex.Entry(item.url(), headers.firstValue("etag").orElse(item.eTag()), item.hash(),
                item.localLastModified(), headers.firstValue("last-modified").orElse(item.remoteLastModified()),
                expires, contentType, control, date);
    }

    /// Captures the complete current entry for one request.
    public CacheSnapshot snapshot(WebURL url) {
        @Nullable State current = state;
        if (current == null)
            return CacheSnapshot.MISS;
        refresh(current.remote);
        @Nullable var entry = current.remote.get(remoteCacheKey(url));
        return entry == null ? CacheSnapshot.MISS : entry;
    }

    /// Caches the downloaded file and its HTTP metadata if the response is reusable.
    ///
    /// @return the cached path, or `null` if the response does not qualify for caching
    /// @throws IOException if reading the file or storing the cache entry fails
    public @Nullable Path cacheRemoteFile(UrlResponseInfo info, Path downloaded) throws IOException {
        return cacheRemoteFile(info, downloaded, NO_CANCELLATION);
    }

    /// Caches a reusable response, checking for cancellation while computing the
    /// downloaded file's digest before publication.
    ///
    /// @return the cached path, or `null` if the response does not qualify for caching
    /// @throws java.util.concurrent.CancellationException if the check signals cancellation
    /// @throws IOException if reading the file or storing the cache entry fails
    public @Nullable Path cacheRemoteFile(UrlResponseInfo info, Path downloaded, Runnable checkCancellation) throws IOException {
        return cacheData(info, () -> DigestUtils.digestToString(SHA1, downloaded, checkCancellation),
                () -> Files.newInputStream(downloaded));
    }

    /// Encodes supplied text in the response charset, defaulting to UTF-8.
    ///
    /// @return the cached path, or `null` if the response does not qualify for caching
    /// @throws IOException if writing the data or cache metadata fails
    public @Nullable Path cacheText(UrlResponseInfo info, String text) throws IOException {
        return cacheBytes(info, text.getBytes(NetworkUtils.getCharsetFromContentType(info.contentType())));
    }

    /// Stores a reusable response under its SHA-1, publishing only a completed copy.
    ///
    /// @return the cached path, or `null` if the response does not qualify for caching
    /// @throws IOException if writing the data or cache metadata fails
    public @Nullable Path cacheBytes(UrlResponseInfo info, byte[] bytes) throws IOException {
        return cacheData(info, () -> DigestUtils.digestToString(SHA1, bytes), () -> new ByteArrayInputStream(bytes));
    }

    /// Removes the fragment while retaining the query as part of the resource identity.
    public static WebURL remoteCacheKey(WebURL url) {
        return url.getRawFragment() == null ? url : WebURL.newBuilder(url).setRawFragment(null).build();
    }

    /// Combines repeated Cache-Control fields, retaining the previous value when omitted.
    private static @Nullable String cacheControl(HttpHeaders headers, @Nullable String previous) {
        @Unmodifiable List<String> fields = headers.allValues("cache-control");
        return fields.isEmpty() ? previous : String.join(",", fields);
    }

    /// Returns the expiry time, zero for immediate revalidation or null to skip storage.
    /// Responses without validators require a positive max-age.
    private static @Nullable Long expiration(@Nullable String cacheControl, @Nullable String date, boolean hasValidator) {
        @Nullable Long stale = hasValidator ? 0L : null;
        @Nullable String maxAge = null;
        @Nullable String sharedAge = null;
        boolean invalidSharedAge = false;
        boolean revalidate = false;
        // Parse all fields before deciding freshness. Quoted extension values may contain commas.
        for (var directive : NetworkUtils.parseHeaderParameters(Objects.requireNonNullElse(cacheControl, ""), ',')) {
            String name = directive.key();
            if ("no-store".equalsIgnoreCase(name))
                return null;
            if ("no-cache".equalsIgnoreCase(name))
                revalidate = true;
            if ("max-age".equalsIgnoreCase(name)) {
                if (maxAge != null || directive.value() == null)
                    revalidate = true;
                maxAge = directive.value();
            } else if ("s-maxage".equalsIgnoreCase(name) && hasValidator) {
                if (sharedAge != null || directive.value() == null)
                    invalidSharedAge = true;
                sharedAge = directive.value();
            }
        }
        if (revalidate || (maxAge == null && invalidSharedAge))
            return stale;

        try {
            @Nullable String age = maxAge != null ? maxAge : sharedAge;
            if (age != null) {
                long seconds = Long.parseLong(age);
                if (seconds > 0)
                    return Instant.now().plusSeconds(seconds).toEpochMilli();
            } else if (hasValidator && StringUtils.isNotBlank(date)) {
                return ZonedDateTime.parse(date.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli();
            }
        } catch (DateTimeException | NumberFormatException | ArithmeticException e) {
            LOG.warning("Invalid HTTP cache lifetime", e);
        }
        return stale;
    }

    /// Checks the cache policy before hashing or staging a reusable response.
    private @Nullable Path cacheData(UrlResponseInfo info, ExceptionalSupplier<String, IOException> digest,
                                     ExceptionalSupplier<InputStream, IOException> source) throws IOException {
        @Nullable State current = state;
        if (current == null)
            return null;
        @Nullable String eTag = info.headers().firstValue("etag").orElse(null);
        @Nullable String lastModified = info.headers().firstValue("last-modified").orElse(null);
        @Nullable String control = cacheControl(info.headers(), null);
        @Nullable String date = info.headers().firstValue("expires").orElse(null);
        @Nullable Long expires = expiration(control, date, StringUtils.isNotBlank(eTag) || StringUtils.isNotBlank(lastModified));
        if (expires == null)
            return null;

        String hash = digest.get();
        WebURL url = remoteCacheKey(info.url());
        return publish(current, hash, source, cached -> {
            State selected = stateForUpdate(current);
            long modified = Files.getLastModifiedTime(cached).toMillis();
            var item = new ETagIndex.Entry(url.toString(), eTag, hash, modified, lastModified, expires,
                    info.contentType(), control, date);
            @Nullable String replaced = selected.remote.put(url, item, info.cacheSnapshot(),
                    oldHash -> findVerifiedFile(selected.cacheDirectory, SHA1, oldHash, NO_CANCELLATION) != null);
            if (replaced != null)
                selected.discard(replaced);
        });
    }
}
