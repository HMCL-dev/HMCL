// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download;

import com.google.gson.JsonParseException;
import org.jackhuang.hmcl.game.Library;
import org.jackhuang.hmcl.game.LibraryDownloadInfo;
import org.jackhuang.hmcl.util.CacheRepository;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.gson.TolerableValidationException;
import org.jackhuang.hmcl.util.gson.Validation;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.platform.SystemUtils;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.locks.Lock;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Caches verified library files and resolves cached or legacy library locations.
public class DefaultCacheRepository extends CacheRepository {
    /// Legacy library root for the selected directory.
    private Path librariesDir;
    /// Destination of the selected library index, guarded by the repository lock.
    private Path indexFile;
    /// Library mappings for the selected directory, guarded by the repository lock.
    private Index index;

    /// Opens the default Minecraft common directory.
    public DefaultCacheRepository() {
        this(SystemUtils.getWorkingDirectory("minecraft"));
    }

    /// Opens the library and HTTP caches under the given directory.
    public DefaultCacheRepository(Path commonDirectory) {
        changeDirectory(commonDirectory);
    }

    /// Switches the library and HTTP indexes together under the repository write lock.
    @Override
    public void changeDirectory(Path commonDir) {
        lock.writeLock().lock();
        try {
            super.changeDirectory(commonDir);
            librariesDir = commonDir.resolve("libraries");
            indexFile = Objects.requireNonNull(getCacheDirectory()).resolve("index.json");
            if (Files.isRegularFile(indexFile)) {
                @Nullable Index loaded = JsonUtils.fromJsonFile(indexFile, Index.class);
                if (loaded == null)
                    throw new JsonParseException("Index file is empty or invalid");
                index = loaded;
            } else {
                index = new Index();
            }
        } catch (Exception e) {
            LOG.warning("Unable to read index file", e);
            index = new Index();
        } finally {
            lock.writeLock().unlock();
        }
    }

    /// Caches a library only when its download SHA-1 or nonempty legacy checksum list verifies the file.
    /// Already indexed libraries are skipped; I/O failures are logged without propagating.
    ///
    /// @param library the library metadata used for validation
    /// @param jar the local file to verify and cache
    public void tryCacheLibrary(Library library, Path jar) {
        lock.readLock().lock();
        try {
            if (index.libraries().stream().anyMatch(it -> library.name().equals(it.name())))
                return;
        } finally {
            lock.readLock().unlock();
        }

        try {
            LibraryDownloadInfo info = library.getDownload();
            @Nullable String hash = info.getSha1();
            if (hash != null) {
                String checksum = DigestUtils.digestToString("SHA-1", jar);
                if (hash.equalsIgnoreCase(checksum))
                    cacheLibrary(library, jar, false);
            } else if (library.checksums() != null && !library.checksums().isEmpty()
                    && library.validateChecksums(jar)) {
                cacheLibrary(library, jar, true);
            }
        } catch (IOException e) {
            LOG.warning("Unable to calc hash value of file " + jar, e);
        }
    }

    /// Finds a verified cached library, falling back to the legacy common-directory layout.
    /// Legacy files without checksum metadata remain usable without being added to the cache.
    ///
    /// @param library the library to locate
    /// @return its cached or legacy path, or empty when no usable file is found
    public Optional<Path> getLibrary(Library library) {
        LibraryDownloadInfo info = library.getDownload();
        @Nullable String hash = info.getSha1();

        @Nullable Path cached = findVerifiedFile(SHA1, hash);
        if (cached != null)
            return Optional.of(cached);

        Path jar;
        Lock readLock = lock.readLock();
        readLock.lock();

        try {
            // check if this library is from Forge
            for (LibraryIndex entry : index.libraries()) {
                if (!entry.name().equals(library.name()) || !entry.type().equalsIgnoreCase(LibraryIndex.TYPE_FORGE))
                    continue;
                @Nullable Path file = findVerifiedFile(SHA1, entry.hash());
                if (file != null && library.validateChecksums(file))
                    return Optional.of(file);
            }
            jar = librariesDir.resolve(info.getPath());
        } finally {
            readLock.unlock();
        }

        // check old common directory
        if (Files.exists(jar)) {
            try {
                if (hash != null) {
                    String checksum = DigestUtils.digestToString("SHA-1", jar);
                    if (hash.equalsIgnoreCase(checksum))
                        return Optional.of(restore(jar, () -> cacheLibrary(library, jar, false)));
                } else {
                    if (library.checksums() != null && !library.checksums().isEmpty()) {
                        if (library.validateChecksums(jar))
                            return Optional.of(restore(jar, () -> cacheLibrary(library, jar, true)));
                    } else {
                        return Optional.of(jar);
                    }
                }
            } catch (IOException e) {
                // we cannot check the hashcode or unable to move file.
            }
        }

        return Optional.empty();
    }

    /// Stores a verified library and records its checksum in the library index
    /// if the selected cache still contains the published copy.
    ///
    /// @param library the library to cache
    /// @param path the verified file
    /// @param forge whether this is a Forge library
    /// @return the path of the cached copy
    /// @throws IOException if hashing or copying fails
    public Path cacheLibrary(Library library, Path path, boolean forge) throws IOException {
        Path directory = Objects.requireNonNull(getCacheDirectory());
        @Nullable String hash = library.getDownload().getSha1();
        if (!DigestUtils.isSha1Digest(hash))
            hash = DigestUtils.digestToString(SHA1, path);

        Path cache = cacheFile(path, SHA1, hash);

        Lock writeLock = lock.writeLock();
        writeLock.lock();
        try {
            if (!directory.equals(getCacheDirectory()) || !cache.equals(getFile(SHA1, hash)))
                return cache;
            LibraryIndex libIndex = new LibraryIndex(library.name(), hash, forge ? LibraryIndex.TYPE_FORGE : LibraryIndex.TYPE_JAR);
            index.libraries().add(libIndex);
            saveIndex();
        } finally {
            writeLock.unlock();
        }

        return cache;
    }

    /// Publishes the library index while holding the write lock. Logs write failures.
    private void saveIndex() {
        try {
            FileUtils.replaceFile(indexFile, temp -> {
                try (BufferedWriter writer = Files.newBufferedWriter(temp, StandardCharsets.UTF_8)) {
                    JsonUtils.GSON.toJson(index, writer);
                }
            });
        } catch (IOException e) {
            LOG.error("Unable to save index.json", e);
        }
    }

    /// ```json
    /// {
    ///     "libraries": {
    ///         // allow a library has multiple hash code.
    ///         [
    ///             "name": "net.minecraftforge:forge:1.11.2-13.20.0.2345",
    ///             "hash": "blablabla",
    ///             "type": "forge"
    ///         ]
    ///     }
    /// }
    /// ```
    /// assets and versions will not be included in index.
    ///
    /// @param libraries mutable set of known library checksums
    private record Index(@NotNull Set<LibraryIndex> libraries) implements Validation {
        /// Creates an empty library index.
        public Index() {
            this(new HashSet<>());
        }

        /// Retains the supplied set for subsequent updates.
        private Index(Set<LibraryIndex> libraries) {
            this.libraries = Objects.requireNonNull(libraries);
        }

        @Override
        public void validate() throws JsonParseException, TolerableValidationException {
            if (libraries == null)
                throw new JsonParseException("Index.libraries cannot be null");
        }
    }

    /// Identifies a cached library variant.
    ///
    /// @param name library coordinates
    /// @param hash SHA-1 of the library file
    /// @param type library source
    private record LibraryIndex(@NotNull String name, @NotNull String hash, @NotNull String type) implements Validation {
        /// Creates a placeholder for deserialization.
        public LibraryIndex() {
            this("", "", "");
        }

        @Override
        public void validate() throws JsonParseException, TolerableValidationException {
            if (name == null || hash == null || type == null)
                throw new JsonParseException("Index.LibraryIndex.* cannot be null");
        }

        /// Library validated with Forge checksums.
        public static final String TYPE_FORGE = "forge";
        /// Ordinary library archive.
        public static final String TYPE_JAR = "jar";
    }
}
