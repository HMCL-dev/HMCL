// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download;

import com.google.gson.JsonIOException;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.game.Library;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.function.ExceptionalConsumer;
import org.jackhuang.hmcl.util.function.ExceptionalRunnable;
import org.jackhuang.hmcl.util.function.ExceptionalSupplier;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.io.ChecksumMismatchException;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.IOUtils;
import org.jackhuang.hmcl.util.io.UrlResponseInfo;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.Writer;
import java.net.http.HttpRequest;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestInputStream;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;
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

        /// Whether the initial snapshot has been read for this selection.
        private volatile boolean loaded;

        /// Selects the paths without performing any I/O on the settings thread.
        State(Path directory) {
            commonDirectory = directory;
            cacheDirectory = directory.resolve("cache");
            librariesDirectory = directory.resolve("libraries");
            remote = new ETagIndex(cacheDirectory.resolve("etag.json"));
            libraries = new LibraryIndex(cacheDirectory.resolve("index.json"));
        }

        /// Loads both indexes on first lookup. Writers already reload under the same lock.
        void ensureLoaded() {
            if (loaded)
                return;
            synchronized (INDEX_WRITE_LOCK) {
                if (loaded)
                    return;
                if (Files.isRegularFile(cacheDirectory.resolve("etag.json")) || Files.isRegularFile(cacheDirectory.resolve("index.json"))) {
                    try (@SuppressWarnings("unused") @Nullable Closeable lock = lockForReading(cacheDirectory)) {
                        remote.load();
                        libraries.load();
                    } catch (IOException e) {
                        LOG.trace("Unable to close the cache index lock in " + cacheDirectory, e);
                    }
                }
                loaded = true;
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

    /// Creates a repository and loads the indexes under the common directory.
    public CacheRepository(Path commonDirectory) {
        state = new State(commonDirectory);
        state.ensureLoaded();
    }

    /// Switches directories immediately and defers index reads to the first lookup.
    /// Operations already in progress may still update the previous directory.
    public void changeDirectory(Path commonDirectory) {
        state = new State(commonDirectory);
    }

    /// Captures a directory with its indexes ready for lookup.
    private @Nullable State loadedState() {
        @Nullable State current = state;
        if (current != null)
            current.ensureLoaded();
        return current;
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

    /// Reuses a verified file or publishes the writer's complete output at the target.
    /// The writer must supply content matching the hash and close its output before returning.
    ///
    /// @throws IOException if publication fails and no matching copy can be reused
    static void store(Path target, String algorithm, String hash, ExceptionalConsumer<Path, IOException> writer) throws IOException {
        if (matchesFile(target, algorithm, hash, LinkOption.NOFOLLOW_LINKS))
            return;

        try {
            FileUtils.replacePrivateFile(target, writer);
        } catch (AccessDeniedException | FileAlreadyExistsException e) {
            // Windows can deny replacement while a reader has the winning copy open.
            if (!matchesFile(target, algorithm, hash, LinkOption.NOFOLLOW_LINKS))
                throw e;
        }
    }

    /// Writes into the original staging file to retain its private, writable permissions.
    private static void copyToStaged(Path source, Path staged) throws IOException {
        try (var out = Files.newOutputStream(staged, StandardOpenOption.WRITE)) {
            Files.copy(source, out);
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
            store(cache, algorithm, hash, staged -> copyToStaged(path, staged));
    }

    /// Reuses a verified cache file, copying the source only on a miss.
    /// The caller must verify the source against the supplied hash.
    ///
    /// @return the path of the cached copy
    /// @throws IOException if no directory is selected, the hash is invalid, or publication fails
    public Path cacheFile(Path path, String algorithm, String hash) throws IOException {
        Path cache = cachePath(algorithm, hash);
        store(cache, algorithm, hash, staged -> copyToStaged(path, staged));
        return cache;
    }

    /// Returns a verified cache file or a matching original installed in the cache.
    /// An existing original without an expected hash is returned unchanged.
    /// Returns an empty result if neither file qualifies or caching fails.
    public Optional<Path> checkExistentFile(@Nullable Path original, String algorithm, @Nullable String hash) {
        if (hash == null)
            return Optional.ofNullable(original).filter(Files::exists);

        @Nullable State current = state;
        if (current == null || !DigestUtils.isSha1Digest(hash))
            return Optional.empty();
        @Nullable Path verified = findVerifiedFile(current.cacheDirectory, algorithm, hash);
        if (verified != null)
            return Optional.of(verified);

        if (original != null && matchesFile(original, algorithm, hash)) {
            Path cache = resolveFile(current.cacheDirectory, algorithm, hash);
            try {
                store(cache, algorithm, hash,
                        staged -> copyAndVerify(() -> Files.newInputStream(original), staged, algorithm, hash));
                return Optional.of(restore(original, cache));
            } catch (IOException ignored) {
                // The verified candidate could not be copied into the cache.
            }
        }
        return Optional.empty();
    }

    /// Tries to replace a writable original with a hard link preserving its POSIX permissions.
    /// Returns the cached path even when linking is unavailable.
    private static Path restore(Path original, Path cache) {
        if (original.getFileSystem() != cache.getFileSystem() || !Files.isWritable(original))
            return cache;

        // Linking may fail across volumes even with the same file system provider.
        Path link = original.resolveSibling("hmcl-link-" + UUID.randomUUID() + ".tmp");
        try {
            if (original.getFileSystem().supportedFileAttributeViews().contains("posix")
                    && !Files.getPosixFilePermissions(original).equals(Files.getPosixFilePermissions(cache)))
                return cache;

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

    /// Acquires a directory lock under INDEX_WRITE_LOCK, returning `null` on reentry.
    private static @Nullable Closeable acquireIndexLock(Path directory) throws IOException {
        // Closing a second descriptor for the same file can release the outer POSIX lock.
        for (Path locked : LOCKED_DIRECTORIES) {
            if (Files.isSameFile(locked, directory))
                return null;
        }

        FileChannel channel = FileChannel.open(directory.resolve("etag.json.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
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

    /// Allows an initial read without a file lock when the lock file is unavailable.
    private static @Nullable Closeable lockForReading(Path directory) {
        try {
            return acquireIndexLock(directory);
        } catch (IOException | UnsupportedOperationException | OverlappingFileLockException e) {
            LOG.trace("Reading cache indexes without a file lock in " + directory, e);
            return null;
        }
    }

    /// Serializes index updates and reclamation across repositories.
    void withIndexLock(Path directory, ExceptionalRunnable<IOException> action) throws IOException {
        Files.createDirectories(directory);
        synchronized (INDEX_WRITE_LOCK) {
            try (@SuppressWarnings("unused") @Nullable Closeable lock = acquireIndexLock(directory)) {
                action.run();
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

    /// Stores verified content before locking and restores it if reclaimed before publication.
    private Path publish(State current, String hash, ExceptionalSupplier<InputStream, IOException> source,
                         ExceptionalConsumer<Path, IOException> update) throws IOException {
        Path target = resolveFile(current.cacheDirectory, SHA1, hash);
        ExceptionalConsumer<Path, IOException> writer = staged -> copyAndVerify(source, staged, SHA1, hash);
        store(target, SHA1, hash, writer);
        withIndexLock(current.cacheDirectory, () -> {
            if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS))
                store(target, SHA1, hash, writer);
            update.accept(target);
        });
        return target;
    }

    /// Decodes the index before Gson can mistake a read failure for invalid JSON.
    static <T> @Nullable T readIndexFile(Path file, Class<T> type) throws IOException {
        return JsonUtils.fromJson(Files.readString(file), type);
    }

    /// Keeps failures during serialization on the same I/O path as flush and close failures.
    static void writeIndex(Writer writer, Object snapshot) throws IOException {
        try {
            JsonUtils.GSON.toJson(snapshot, writer);
        } catch (JsonIOException e) {
            if (e.getCause() instanceof IOException io)
                throw io;
            throw e;
        }
    }

    /// Reads the index identity, distinguishing absence from a failed read.
    static @Nullable BasicFileAttributes indexAttributes(Path file) throws IOException {
        try {
            return Files.readAttributes(file, BasicFileAttributes.class);
        } catch (NoSuchFileException e) {
            return null;
        }
    }

    /// Detects index replacement even when the timestamp has not changed.
    static boolean indexChanged(@Nullable BasicFileAttributes previous, @Nullable BasicFileAttributes current) {
        if (current == null)
            return previous != null;
        return previous == null || current.fileKey() == null
                || !current.fileKey().equals(previous.fileKey())
                || !current.lastModifiedTime().equals(previous.lastModifiedTime());
    }

    /// Caches a library only when its download SHA-1 or nonempty legacy checksum list verifies the file.
    /// Already indexed libraries are skipped. I/O failures are logged without propagating.
    public void tryCacheLibrary(Library library, Path jar) {
        @Nullable State current = loadedState();
        if (current == null || current.libraries.contains(library.name()))
            return;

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

    /// Finds a verified cached library, falling back to the legacy common-directory layout.
    /// Legacy files remain usable if caching fails or no checksum metadata is available.
    public Optional<Path> getLibrary(Library library) {
        @Nullable State current = loadedState();
        if (current == null)
            return Optional.empty();
        var info = library.getDownload();
        @Nullable String hash = info.getSha1();
        @Nullable Path cached = findVerifiedFile(current.cacheDirectory, SHA1, hash);
        if (cached != null)
            return Optional.of(cached);

        for (String candidate : current.libraries.forgeHashes(library.name())) {
            @Nullable Path file = findVerifiedFile(current.cacheDirectory, SHA1, candidate);
            if (file != null && library.validateChecksums(file))
                return Optional.of(file);
        }

        Path jar = current.librariesDirectory.resolve(info.getPath());
        if (!Files.isRegularFile(jar))
            return Optional.empty();
        if (hash == null && (library.checksums() == null || library.checksums().isEmpty()))
            return Optional.of(jar);
        Predicate<Path> valid = hash == null ? library::validateChecksums : file -> matchesFile(file, SHA1, hash);
        if (!valid.test(jar))
            return Optional.empty();
        try {
            return Optional.of(restore(jar, cacheLibrary(current, library, jar, hash == null)));
        } catch (IOException ignored) {
            // The original may have changed while the cache was being populated.
            return Optional.of(jar).filter(valid);
        }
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

    /// Returns an existing cache file for the URL, ignoring its fragment.
    ///
    /// @param url the remote URL
    /// @param checkExpires whether to reject expired entries
    /// @throws IOException if the entry is missing, invalid, unreadable, or expired when checked
    public Path getCachedRemoteFile(WebURL url, boolean checkExpires) throws IOException {
        State current = requireState();
        current.ensureLoaded();
        @Nullable ETagIndex.Entry item = current.remote.get(remoteCacheKey(url));
        if (item == null)
            throw new IOException("Cannot find the URL");
        Path file = resolveFile(current.cacheDirectory, SHA1, item.hash());
        if (!matchesFile(file, SHA1, item.hash()))
            throw new FileNotFoundException();
        if (checkExpires && System.currentTimeMillis() > item.expires())
            throw new CacheExpiredException(item.expires());
        return file;
    }

    /// Returns the verified file identified by a conditional request, or `null` if it changed or disappeared.
    public @Nullable Path getRevalidatedFile(UrlResponseInfo response) {
        @Nullable @Unmodifiable Map<String, String> validators = response.cacheValidators();
        if (validators == null || validators.isEmpty())
            return null;
        @Nullable State current = loadedState();
        if (current == null)
            return null;
        @Nullable ETagIndex.Entry item = current.remote.get(remoteCacheKey(response.url()));
        if (item == null || !validators.equals(item.validators()))
            return null;
        return findVerifiedFile(current.cacheDirectory, SHA1, item.hash());
    }

    /// Removes the URL's validator from memory and queues its removal for the next index save.
    /// The cached file is retained.
    public void removeRemoteEntry(WebURL url) {
        @Nullable State current = loadedState();
        if (current != null)
            current.remote.remove(remoteCacheKey(url));
    }

    /// Returns immutable conditional request headers for the URL's cached validator, or an empty map.
    public @Unmodifiable Map<String, String> injectConnection(WebURL url) {
        @Nullable State current = loadedState();
        return current == null ? Map.of() : current.remote.validators(remoteCacheKey(url));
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
        return cacheData(info, () -> Files.newInputStream(downloaded));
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
        return cacheData(info, () -> new ByteArrayInputStream(bytes));
    }

    /// Removes the fragment while retaining the query as part of the resource identity.
    static WebURL remoteCacheKey(WebURL url) {
        return url.getRawFragment() == null ? url : WebURL.newBuilder(url).setRawFragment(null).build();
    }

    /// Matches a no-cache directive in the response.
    private static final Pattern NO_CACHE = Pattern.compile("(?i)(?:^|,)\\s*no-cache\\s*(?:[=,]|$)");

    /// Matches a shared or private cache lifetime in seconds.
    private static final Pattern MAX_AGE = Pattern.compile("(s-maxage|max-age)=(?<time>[0-9]+)");

    /// Checks the cache policy before hashing or staging a reusable response.
    private @Nullable Path cacheData(UrlResponseInfo info, ExceptionalSupplier<InputStream, IOException> source) throws IOException {
        @Nullable State current = state;
        if (current == null)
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

        String hash;
        try (InputStream in = source.get()) {
            hash = DigestUtils.digestToString(SHA1, in);
        }
        long expiration = expires;
        return publish(current, hash, source, cached -> {
            State selected = stateForUpdate(current);
            long modified = Files.getLastModifiedTime(cached).toMillis();
            var item = new ETagIndex.Entry(url.toString(), eTag, hash, modified, lastModified, expiration);
            @Nullable String replaced = selected.remote.put(url, item, info.cacheValidators(),
                    oldHash -> findVerifiedFile(selected.cacheDirectory, SHA1, oldHash) != null);
            if (replaced != null)
                selected.discard(replaced);
        });
    }

    /// Merges pending removals with the on-disk HTTP index and saves the result.
    ///
    /// @throws IOException if no directory is selected or the index cannot be updated
    public void saveETagIndex() throws IOException {
        State current = requireState();
        withIndexLock(current.cacheDirectory, () -> {
            // Pending removals belong to the selection that queued them.
            current.remote.save();
            State selected = stateForUpdate(current);
            if (selected != current)
                selected.remote.reload();
        });
    }

    /// Indicates that the requested entry requires revalidation.
    @NotNullByDefault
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
