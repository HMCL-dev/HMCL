// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download;

import org.glavo.url.WebURL;
import org.jackhuang.hmcl.game.Library;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.function.ExceptionalConsumer;
import org.jackhuang.hmcl.util.function.ExceptionalFunction;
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
import java.net.HttpURLConnection;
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
        @Nullable Path verify(ETagIndex.Entry item) throws IOException {
            Path file = resolveFile(cacheDirectory, SHA1, item.hash());
            try {
                if (!Files.readAttributes(file, BasicFileAttributes.class).isRegularFile())
                    return null;
                ChecksumMismatchException.verifyChecksum(file, SHA1, item.hash());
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
    private static @Nullable Path findVerifiedFile(Path cacheDirectory, String algorithm, @Nullable String hash) {
        if (hash == null || !DigestUtils.isSha1Digest(hash))
            return null;
        Path file = resolveFile(cacheDirectory, algorithm, hash);
        return matchesFile(file, algorithm, hash) ? file : null;
    }

    /// Checks the digest of a regular file, treating read failures as cache misses.
    private static boolean matchesFile(Path file, String algorithm, String hash, LinkOption... options) {
        if (!Files.isRegularFile(file, options))
            return false;
        try {
            return DigestUtils.digestToString(algorithm, file).equalsIgnoreCase(hash);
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
            if (matchesFile(target, algorithm, hash, LinkOption.NOFOLLOW_LINKS))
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
                if (!matchesFile(target, algorithm, hash, LinkOption.NOFOLLOW_LINKS))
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
        @Nullable State current = state;
        return current == null ? null : findVerifiedFile(current.cacheDirectory, algorithm, hash);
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
            } catch (OverlappingFileLockException e) {
                throw new IOException("Cache index is already locked in " + directory, e);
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
            @Nullable Path cached = findVerifiedFile(current.cacheDirectory, SHA1, hash);
            if (cached != null)
                return Optional.of(cached);
        } else {
            refresh(current.libraries);
            for (String candidate : current.libraries.forgeHashes(library.name())) {
                @Nullable Path file = findVerifiedFile(current.cacheDirectory, SHA1, candidate);
                if (file != null && library.validateChecksums(file))
                    return Optional.of(file);
            }
        }

        Path jar = current.librariesDirectory.resolve(info.getPath());
        if (!Files.isRegularFile(jar))
            return Optional.empty();
        return Optional.of(jar).filter(hash == null ? library::validateChecksums : file -> matchesFile(file, SHA1, hash));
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

    /// A verified response body and its HTTP metadata.
    ///
    /// @param file path of the cached bytes
    /// @param contentType response Content-Type, empty when absent
    /// @param snapshot the URL mapping selected for reuse, or a miss for a hash-only lookup
    @NotNullByDefault
    public record CachedResponse(Path file, String contentType, CacheSnapshot snapshot) {
    }

    /// Captures the directory and URL entry used to select validators and publish a response.
    public CacheRequest snapshot(WebURL url) {
        @Nullable State current = state;
        WebURL key = remoteCacheKey(url);
        if (current == null)
            return new CacheRequest(null, key, null);
        refresh(current.remote);
        return new CacheRequest(current, key, current.remote.get(key));
    }

    /// Returns a verified fresh response, or `null` when the request must go to the server.
    public @Nullable CachedResponse getCachedResponse(WebURL url) {
        try {
            return snapshot(url).freshResponse();
        } catch (IOException e) {
            LOG.trace("Unable to access cached response", e);
            return null;
        }
    }

    /// Returns the verified response to a conditional request, or `null` if its snapshot
    /// is no longer current, the validators conflict, or the cached body is unavailable.
    public @Nullable CachedResponse getRevalidatedResponse(UrlResponseInfo response) {
        if (!(response.cacheSnapshot() instanceof CacheRequest request))
            return null;
        try {
            return request.use(response, cached -> cached, true);
        } catch (IOException e) {
            LOG.trace("Unable to revalidate cached response", e);
            return null;
        }
    }

    /// A single request's immutable view of the URL index. Reads and updates remain
    /// bound to the captured directory even if the repository changes directories.
    @NotNullByDefault
    public final class CacheRequest implements CacheSnapshot {
        /// Directory and indexes selected before connecting, if configured.
        private final @Nullable State directory;
        /// URL without its fragment.
        private final WebURL key;
        /// Entry observed before the request, or `null` for a miss.
        private final ETagIndex.@Nullable Entry item;

        /// Binds a request to the selected directory and its observed mapping.
        private CacheRequest(@Nullable State directory, WebURL key, ETagIndex.@Nullable Entry item) {
            this.directory = directory;
            this.key = key;
            this.item = item;
        }

        /// {@inheritDoc}
        @Override
        public @Nullable String hash() {
            return item == null ? null : item.hash();
        }

        /// {@inheritDoc}
        @Override
        public @Unmodifiable Map<String, String> validators() {
            return item == null ? Map.of() : item.validators();
        }

        /// Returns the snapshot for an unconditional retry after a cache rejection.
        /// Accounts for an eviction without adopting a concurrent writer's replacement.
        public CacheRequest forRetry() {
            if (directory != null && item != null && directory.remote.get(key) == null)
                return new CacheRequest(directory, key, null);
            return this;
        }

        /// Looks up a verified SHA-1 in the captured directory, or returns `null` on a miss.
        public @Nullable Path findCachedFile(String sha1) {
            return directory == null ? null : findVerifiedFile(directory.cacheDirectory, SHA1, sha1);
        }

        /// Returns this request's verified response, or `null` if absent or stale.
        ///
        /// @throws IOException if the fresh entry's body is missing, corrupt, or inaccessible
        public @Nullable CachedResponse freshResponse() throws IOException {
            if (item == null || item.expires() <= System.currentTimeMillis())
                return null;
            return new CachedResponse(verifiedFile(), Objects.requireNonNull(item.contentType()), this);
        }

        /// Verifies the captured body. A missing or corrupt body is rechecked under
        /// the index lock so a concurrent repair is not discarded.
        private Path verifiedFile() throws IOException {
            if (directory == null || item == null)
                throw new IOException("No cached response");
            @Nullable Path file = directory.verify(item);
            if (file == null) {
                update(null, true);
                throw new IOException("Missing or corrupt cached response");
            }
            return file;
        }

        /// Consumes a verified body for a 304 response without holding the index lock.
        /// A newer fresh entry can satisfy the request independently. Otherwise only
        /// the observed mapping may be refreshed, and only after the consumer succeeds.
        /// A conflicting validator or a consumer I/O failure evicts that mapping.
        ///
        /// @param info the response to this request
        /// @param consumer validates and consumes the cached response
        /// @return the consumer's result
        /// @throws IOException if validation fails, the file is unavailable, or the consumer rejects it
        public <T extends @Nullable Object> T use(UrlResponseInfo info,
                                                 ExceptionalFunction<CachedResponse, T, IOException> consumer) throws IOException {
            return use(info, consumer, false);
        }

        /// Distinguishes an exact snapshot lookup from a download that can use a newer fresh entry.
        private <T extends @Nullable Object> T use(UrlResponseInfo info, ExceptionalFunction<CachedResponse, T, IOException> consumer,
                                                  boolean requireCurrent) throws IOException {
            if (directory == null || item == null || validators().isEmpty() || info.cacheSnapshot() != this
                    || info.responseCode() != HttpURLConnection.HTTP_NOT_MODIFIED || !key.equals(remoteCacheKey(info.url())))
                throw new IOException("Expected a 304 response for the conditional request");

            refresh(directory.remote);
            ETagIndex.@Nullable Entry current = directory.remote.get(key);
            if (!item.equals(current)) {
                if (requireCurrent)
                    throw new IOException("Cached response changed during revalidation");
                @Nullable CachedResponse fresh = new CacheRequest(directory, key, current).freshResponse();
                if (fresh != null)
                    return consumer.apply(fresh);
            }

            ETagIndex.@Nullable Entry updated;
            try {
                @Nullable String hash = info.bmclapiHash();
                if (hash != null && !hash.equalsIgnoreCase(item.hash()))
                    throw new IOException("Content hash changed in a 304 response");
                updated = item.revalidated(info);
            } catch (IOException e) {
                evict();
                throw e;
            }
            Path file = verifiedFile();
            String type = Objects.requireNonNull(updated == null ? item.contentType() : updated.contentType());
            T result;
            try {
                result = consumer.apply(new CachedResponse(file, type, new CacheRequest(directory, key, updated)));
            } catch (IOException e) {
                evict();
                throw e;
            }
            update(updated, false);
            return result;
        }

        /// Removes only the observed mapping, leaving the content-addressed file intact.
        /// Failures to persist the removal are logged.
        public void evict() {
            update(null, false);
        }

        /// Rechecks the observed entry under the index lock. A metadata write failure
        /// cannot invalidate a body already accepted by the consumer.
        private void update(ETagIndex.@Nullable Entry replacement, boolean checkRepair) {
            if (directory == null || item == null || item.equals(replacement))
                return;
            try {
                withIndexLock(directory.cacheDirectory, () -> {
                    if (checkRepair && directory.verify(item) != null)
                        return false;
                    return stateForUpdate(directory).remote.replace(key, item, replacement);
                });
            } catch (IOException e) {
                LOG.warning("Unable to update cached response metadata", e);
            }
        }
    }

    /// Caches the downloaded file and its HTTP metadata if the response is reusable.
    /// Otherwise evicts the observed URL mapping without deleting its body.
    ///
    /// @return the cached path, or `null` if the response does not qualify for caching
    /// @throws IllegalArgumentException if the snapshot belongs to another URL
    /// @throws IOException if reading the file or storing the cache entry fails
    public @Nullable Path cacheRemoteFile(UrlResponseInfo info, Path downloaded) throws IOException {
        return cacheData(info, null, () -> Files.newInputStream(downloaded));
    }

    /// Applies the HTTP cache policy of a 200 response satisfied by a local BMCLAPI hash hit.
    /// Verifies the file against the advertised digest before publishing its URL mapping.
    /// Ignores other responses and responses without a valid hash.
    ///
    /// @throws IllegalArgumentException if the snapshot belongs to another URL
    /// @throws IOException if verification or publication fails
    public void recordHashHit(UrlResponseInfo info, Path cached) throws IOException {
        @Nullable String hash = info.bmclapiHash();
        if (info.responseCode() == HttpURLConnection.HTTP_OK && hash != null)
            cacheData(info, hash.toLowerCase(Locale.ROOT), () -> Files.newInputStream(cached));
    }

    /// Encodes supplied text in the response charset, defaulting to UTF-8, and
    /// caches the result as in [#cacheBytes(UrlResponseInfo, byte[])].
    ///
    /// @return the cached path, or `null` if the response does not qualify for caching
    /// @throws IllegalArgumentException if the snapshot belongs to another URL
    /// @throws IOException if writing the data or cache metadata fails
    public @Nullable Path cacheText(UrlResponseInfo info, String text) throws IOException {
        return cacheBytes(info, text.getBytes(NetworkUtils.getCharsetFromContentType(info.contentType())));
    }

    /// Stores a reusable response under its SHA-1, publishing only a completed copy.
    /// If storage is disallowed, evicts only the observed URL mapping.
    ///
    /// @return the cached path, or `null` if the response does not qualify for caching
    /// @throws IllegalArgumentException if the snapshot belongs to another URL
    /// @throws IOException if writing the data or cache metadata fails
    public @Nullable Path cacheBytes(UrlResponseInfo info, byte[] bytes) throws IOException {
        return cacheData(info, null, () -> new ByteArrayInputStream(bytes));
    }

    /// Removes the fragment while retaining the query as part of the resource identity.
    public static WebURL remoteCacheKey(WebURL url) {
        return url.getRawFragment() == null ? url : WebURL.newBuilder(url).setRawFragment(null).build();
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

    /// Checks the cache policy before hashing or staging a reusable response.
    private @Nullable Path cacheData(UrlResponseInfo info, @Nullable String knownHash,
                                     ExceptionalSupplier<InputStream, IOException> source) throws IOException {
        WebURL url = remoteCacheKey(info.url());
        CacheRequest request;
        @Nullable CacheSnapshot observed;
        if (info.cacheSnapshot() instanceof CacheRequest captured) {
            if (!captured.key.equals(url))
                throw new IllegalArgumentException("Response URL differs from request URL");
            request = captured;
            observed = captured.item == null ? CacheSnapshot.MISS : captured.item;
        } else {
            // Only writes without a request snapshot may observe the current mapping here.
            observed = info.cacheSnapshot();
            request = observed == null ? snapshot(url) : new CacheRequest(state, url, null);
        }
        @Nullable State current = request.directory;
        if (current == null)
            return null;

        @Nullable String eTag = info.singleValue("etag");
        @Nullable String lastModified = info.singleValue("last-modified");
        String control = String.join(",", info.headers().allValues("cache-control"));
        @Nullable String date = info.singleValue("expires");
        CachePolicy policy = CachePolicy.parse(info, control, date);
        if (!policy.allowsStorage(eTag, lastModified)) {
            request.evict();
            return null;
        }

        String hash;
        if (knownHash != null) {
            hash = knownHash;
        } else {
            try (InputStream in = source.get()) {
                hash = DigestUtils.digestToString(SHA1, in);
            }
        }
        return publish(current, hash, source, cached -> {
            State selected = stateForUpdate(current);
            long modified = Files.getLastModifiedTime(cached).toMillis();
            var item = new ETagIndex.Entry(url.toString(), eTag, hash, modified, lastModified, policy.expires(),
                    info.contentType(), control, date, ETagIndex.Entry.varies(info, false));
            @Nullable String replaced = selected.remote.put(url, item, observed,
                    oldHash -> findVerifiedFile(selected.cacheDirectory, SHA1, oldHash) != null);
            if (replaced != null)
                selected.discard(replaced);
        });
    }
}
