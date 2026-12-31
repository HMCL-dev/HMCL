// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download;

import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.game.Artifact;
import org.jackhuang.hmcl.game.Library;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.function.ExceptionalConsumer;
import org.jackhuang.hmcl.util.function.ExceptionalRunnable;
import org.jackhuang.hmcl.util.io.ChecksumMismatchException;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.UrlResponseInfo;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Unmodifiable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.http.HttpHeaders;
import java.nio.charset.MalformedInputException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.abort;

/// Verifies publication and reuse of cached download results.
@NotNullByDefault
final class CacheRepositoryTest {
    /// Creates a reusable response for a test URL.
    private static UrlResponseInfo response(String name) {
        return response(name, "Mon, 01 Jan 2024 12:00:00 GMT");
    }

    /// Creates a fresh response with a comparable server modification time.
    private static UrlResponseInfo response(String name, String modified) {
        var headers = HttpHeaders.of(Map.of("cache-control", List.of("max-age=3600"),
                "last-modified", List.of(modified)), (key, value) -> true);
        return new UrlResponseInfo(200, WebURL.parse("https://example.org/" + name), headers);
    }

    /// Runs a competing operation once between content storage and index publication.
    private static CacheRepository beforeFirstUpdate(Path directory, ExceptionalConsumer<CacheRepository, IOException> operation) {
        return new CacheRepository(directory) {
            /// Prevents nested writes from running the operation again.
            private boolean pending = true;

            /// Interleaves the operation before acquiring the file lock.
            @Override
            void withIndexLock(Path root, ExceptionalRunnable<IOException> action) throws IOException {
                if (pending) {
                    pending = false;
                    operation.accept(this);
                }
                super.withIndexLock(root, action);
            }
        };
    }

    /// Optional reads and writes do not select a directory implicitly.
    @Test
    void remainsUnconfiguredUntilSelected(@TempDir Path directory) throws IOException {
        var cache = new CacheRepository();
        var library = new Library("example", "library", "1");
        var info = response("file");
        assertNull(cache.getCommonDirectory());
        assertNull(cache.getCacheDirectory());
        assertNull(cache.cacheText(info, "response"));
        assertTrue(cache.getLibrary(library).isEmpty());
        assertThrows(IOException.class, () -> cache.cacheLibrary(library, directory.resolve("file"), false));
        assertThrows(IOException.class, cache::saveETagIndex);
    }

    /// Opening or reselecting a cache must not interfere with concurrent index replacements.
    @Test
    void loadsIndexesDuringPublication(@TempDir Path directory) throws Exception {
        var writer = new CacheRepository(directory);
        assertFalse(Files.exists(directory.resolve("cache")));
        var info = response("file");
        writer.cacheText(info, "initial");
        var reads = Schedulers.io().submit(() -> {
            var reader = new CacheRepository();
            for (int i = 0; i < 32; i++) {
                assertFalse(new CacheRepository(directory).injectConnection(info.url()).isEmpty());
                reader.changeDirectory(directory);
                assertFalse(reader.injectConnection(info.url()).isEmpty());
            }
        });
        for (int i = 0; i < 32; i++)
            writer.cacheText(info, "revision-" + i);
        reads.get(15, TimeUnit.SECONDS);
    }

    /// Existing validators remain readable when the lock file cannot be opened for writing.
    @Test
    void loadsIndexesWithoutWritableLock(@TempDir Path directory) throws IOException {
        var info = response("file");
        var cache = new CacheRepository(directory);
        cache.cacheText(info, "original");
        Path lock = directory.resolve("cache/etag.json.lock");
        Files.delete(lock);
        Files.createDirectory(lock);
        assertEquals(cache.injectConnection(info.url()), new CacheRepository(directory).injectConnection(info.url()));
    }

    /// Selecting a directory must not wait for another repository to finish writing.
    @Test
    void selectsDirectoryWhileWriterHoldsLock(@TempDir Path directory) throws IOException {
        var writer = new CacheRepository(directory);
        var reader = new CacheRepository();
        var info = response("file");
        writer.cacheText(info, "original");
        writer.withIndexLock(directory.resolve("cache"), () -> {
            var load = Schedulers.io().submit(() -> reader.changeDirectory(directory));
            assertDoesNotThrow(() -> load.get(5, TimeUnit.SECONDS));
            assertEquals(directory, reader.getCommonDirectory());
        });
        assertEquals(writer.injectConnection(info.url()), reader.injectConnection(info.url()));
    }

    /// A lookup inside an update must reuse the writer's lock without opening its path again.
    @Test
    void reusesIndexLockDuringLookup() throws IOException {
        try (var fs = Jimfs.newFileSystem(Configuration.unix())) {
            Path root = fs.getPath("/");
            var writer = new CacheRepository(root);
            var info = response("file");
            writer.cacheText(info, "original");
            Path directory = root.resolve("cache");
            Path lock = directory.resolve("etag.json.lock");
            writer.withIndexLock(directory, () -> {
                // Reopening the lock with CREATE would recreate the original name.
                Files.move(lock, directory.resolve("held.lock"));
                var reader = new CacheRepository(root);
                assertEquals(writer.injectConnection(info.url()), reader.injectConnection(info.url()));
                assertFalse(Files.exists(lock));
            });
            writer.saveETagIndex();
            assertTrue(Files.isRegularFile(lock));
        }
    }

    /// Clearing drops both indexes' entries but keeps their shared access and the lock inode.
    @Test
    void clearsCacheUnderIndexLock() throws IOException {
        var config = Configuration.unix().toBuilder().setAttributeViews("basic", "posix").build();
        try (var fs = Jimfs.newFileSystem(config)) {
            Path root = fs.getPath("/");
            var cache = new CacheRepository(root);
            var info = response("file");
            var library = new Library("example", "library", "1");
            Path source = Files.writeString(root.resolve("source"), "shared");
            Path cached = cache.cacheLibrary(library, source, true);
            cache.cacheText(info, "shared");
            Path directory = root.resolve("cache");
            Files.createSymbolicLink(directory.resolve("link"), root);
            Path lock = directory.resolve("etag.json.lock");
            var key = Objects.requireNonNull(Files.readAttributes(lock, BasicFileAttributes.class).fileKey());
            @Unmodifiable List<Path> indexes = List.of(directory.resolve("etag.json"), directory.resolve("index.json"));
            var group = fs.getUserPrincipalLookupService().lookupPrincipalByGroupName("shared");
            var permissions = PosixFilePermissions.fromString("rw-rw-r--");
            for (Path index : indexes) {
                Files.setAttribute(index, "posix:group", group);
                Files.setPosixFilePermissions(index, permissions);
            }

            cache.clear(root);
            assertEquals(key, Files.readAttributes(lock, BasicFileAttributes.class).fileKey());
            assertEquals(group, Files.getAttribute(lock, "posix:group"));
            assertEquals(PosixFilePermissions.fromString("rw-rw----"), Files.getPosixFilePermissions(lock));
            assertEquals("shared", Files.readString(source));
            assertFalse(Files.exists(cached));
            assertTrue(cache.injectConnection(info.url()).isEmpty());
            cache.cacheText(info, "shared");
            assertTrue(cache.getLibrary(library).isEmpty());
            new CacheRepository(root).cacheLibrary(library, source, true);
            for (Path index : indexes) {
                assertEquals(group, Files.getAttribute(index, "posix:group"));
                assertEquals(permissions, Files.getPosixFilePermissions(index));
            }
        }
    }

    /// A full cache containing only its indexes can still release their disk space.
    @Test
    void clearsIndexesOnFullDisk() throws IOException {
        var config = Configuration.unix().toBuilder().setBlockSize(4096).setMaxSize(8192).build();
        try (var fs = Jimfs.newFileSystem(config)) {
            Path root = fs.getPath("/");
            Path directory = Files.createDirectory(root.resolve("cache"));
            Files.writeString(directory.resolve("etag.json"), "{\"eTag\":[]}");
            Files.writeString(directory.resolve("index.json"), "{\"libraries\":[]}");
            var store = Files.getFileStore(directory);
            assertEquals(0, store.getUsableSpace());

            new CacheRepository(root).clear(root);
            assertEquals(8192, store.getUsableSpace());
        }
    }

    /// Decoding errors in the JSON body and after it must both prevent replacement.
    @ParameterizedTest
    @ValueSource(ints = {0, 65536})
    void reportsIndexReadFailure(int padding, @TempDir Path directory) throws IOException {
        var cache = new CacheRepository(directory);
        Path index = Files.createDirectory(directory.resolve("cache")).resolve("etag.json");
        Files.writeString(index, padding == 0 ? "" : "{}" + " ".repeat(padding));
        Files.write(index, new byte[]{(byte) 0xFF}, StandardOpenOption.APPEND);
        byte @Unmodifiable [] original = Files.readAllBytes(index);
        assertThrows(MalformedInputException.class, cache::saveETagIndex);
        assertArrayEquals(original, Files.readAllBytes(index));
    }

    /// Running out of space before Gson finishes writing must leave the previous index intact.
    @Test
    void reportsIndexWriteFailure() throws IOException {
        var config = Configuration.unix().toBuilder().setBlockSize(4096).setMaxSize(32768).build();
        try (var fs = Jimfs.newFileSystem(config)) {
            Path root = fs.getPath("/");
            var cache = new CacheRepository(root);
            var info = response("file");
            cache.cacheText(info, "original");
            // The oversized URL forces the buffered writer to flush during serialization.
            var large = response("x".repeat(65536));
            assertThrows(IOException.class, () -> cache.cacheText(large, "original"));
            assertTrue(cache.injectConnection(large.url()).isEmpty());
            assertEquals("original", Files.readString(new CacheRepository(root).getCachedRemoteFile(info.url(), true)));
        }
    }

    /// Without a request snapshot, a late response must preserve an already committed newer version.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesNewerResponse(boolean sameRepository, @TempDir Path directory) throws IOException {
        var first = new CacheRepository(directory);
        var second = sameRepository ? first : new CacheRepository(directory);
        var older = response("file");
        var newer = response("file", "Tue, 02 Jan 2024 12:00:00 GMT");
        second.cacheText(newer, "new");
        Path late = Objects.requireNonNull(first.cacheText(older, "old"));
        assertEquals("old", Files.readString(late));
        assertEquals("new", Files.readString(first.getCachedRemoteFile(newer.url(), true)));
        assertEquals("new", Files.readString(new CacheRepository(directory).getCachedRemoteFile(newer.url(), true)));
    }

    /// Even without validators, a cache miss cannot authorize overwriting a concurrent response.
    @Test
    void preservesConcurrentMaxAgeResponse(@TempDir Path directory) throws IOException {
        var cache = new CacheRepository(directory);
        var url = response("file").url();
        var headers = HttpHeaders.of(Map.of("Cache-Control", List.of("max-age=3600")), (key, value) -> true);
        var pending = new UrlResponseInfo(200, url, headers, cache.snapshot(url));
        cache.cacheText(new UrlResponseInfo(200, url, headers), "new");
        cache.cacheText(pending, "old");
        assertEquals("new", Files.readString(cache.getCachedRemoteFile(url, true)));
    }

    /// Neither an unknown modification time nor corrupt newer content may block replacement.
    @Test
    void replacesUnusableResponse(@TempDir Path directory) throws IOException {
        var cache = new CacheRepository(directory);
        var older = response("file");
        var newer = response("file", "Tue, 02 Jan 2024 12:00:00 GMT");
        cache.cacheText(response("file", "invalid"), "undated");
        Path cached = Objects.requireNonNull(cache.cacheText(newer, "new"));
        assertEquals(cached, cache.getCachedRemoteFile(newer.url(), true));
        Files.writeString(cached, "damaged");
        cache.cacheText(older, "available");
        assertEquals("available", Files.readString(cache.getCachedRemoteFile(older.url(), true)));
    }

    /// Neither a fresh lookup nor a 304 can reuse a body retained for another URL.
    @Test
    void refreshesSharedResponseBeforeReuse(@TempDir Path directory) throws IOException {
        var writer = new CacheRepository(directory);
        var original = response("file");
        writer.cacheText(original, "old");
        writer.cacheText(response("other"), "old");
        var reader = new CacheRepository(directory);
        var pending = new CacheRepository(directory);
        var url = original.url();
        var response = new UrlResponseInfo(304, url, original.headers(), pending.snapshot(url));
        Path index = directory.resolve("cache/etag.json");
        var timestamp = Files.getLastModifiedTime(index);
        writer.cacheText(response("file", "Tue, 02 Jan 2024 12:00:00 GMT"), "new");
        Files.setLastModifiedTime(index, timestamp);

        assertEquals("new", Files.readString(reader.getCachedRemoteFile(url, true)));
        assertNull(pending.getRevalidatedResponse(response));
        assertEquals("old", Files.readString(reader.getCachedRemoteFile(response("other").url(), true)));
    }

    /// A missing body invalidates only the version that was observed locally.
    @Test
    void preservesRefreshAfterRemoval(@TempDir Path directory) throws IOException {
        var first = new CacheRepository(directory);
        var older = response("file");
        var newer = response("file", "Tue, 02 Jan 2024 12:00:00 GMT");
        Path body = Objects.requireNonNull(first.cacheText(older, "old"));
        var second = new CacheRepository(directory);
        var response = new UrlResponseInfo(304, older.url(), older.headers(), first.snapshot(older.url()));
        Files.delete(body);
        assertNull(first.getRevalidatedResponse(response));
        assertTrue(first.injectConnection(older.url()).isEmpty());
        assertTrue(new CacheRepository(directory).injectConnection(older.url()).isEmpty());
        second.cacheText(newer, "new");
        first.saveETagIndex();
        assertEquals("new", Files.readString(new CacheRepository(directory).getCachedRemoteFile(newer.url(), true)));
        first.removeRemoteEntry(newer.url());
        first.saveETagIndex();
        assertTrue(new CacheRepository(directory).injectConnection(newer.url()).isEmpty());
    }

    /// An HTTP replacement must preserve a matching library added by another repository.
    @Test
    void preservesSharedLibrary(@TempDir Path directory) throws IOException {
        var first = new CacheRepository(directory);
        var second = new CacheRepository(directory);
        var info = response("file");
        var library = new Library("example", "library", "1");
        Path shared = Objects.requireNonNull(first.cacheText(info, "shared"));
        assertEquals(shared, second.cacheLibrary(library, Files.writeString(directory.resolve("library"), "shared"), true));
        assertEquals(shared, first.getLibrary(library).orElseThrow());
        first.cacheText(info, "updated");
        assertEquals(shared, new CacheRepository(directory).getLibrary(library).orElseThrow());
        assertEquals("shared", Files.readString(shared));
    }

    /// A broken library index can be rebuilt without disturbing HTTP metadata.
    @Test
    void rebuildsInvalidLibraryIndex(@TempDir Path directory) throws IOException {
        var cache = new CacheRepository(directory);
        var info = response("file");
        Path original = Objects.requireNonNull(cache.cacheText(info, "original"));
        Files.writeString(directory.resolve("cache/index.json"), "{");
        cache.cacheText(info, "updated");
        assertTrue(Files.exists(original));
        var library = new Library("example", "library", "1");
        Path cached = cache.cacheLibrary(library, Files.writeString(directory.resolve("library"), "contents"), true);
        var reloaded = new CacheRepository(directory);
        assertEquals(cached, reloaded.getLibrary(library).orElseThrow());
        assertEquals("updated", Files.readString(reloaded.getCachedRemoteFile(info.url(), true)));
    }

    /// Looking up a legacy library verifies it without consuming space for another copy.
    @Test
    void verifiesLegacyLibraryBeforeMigration(@TempDir Path directory) throws IOException {
        String hash = DigestUtils.digestToString(CacheRepository.SHA1, "contents".getBytes(UTF_8));
        var library = new Library(new Artifact("example", "library", "1"), null, null, List.of(hash),
                null, null, null, null, null);
        Path jar = directory.resolve("libraries").resolve(library.getPath());
        Files.createDirectories(jar.getParent());
        Files.writeString(jar, "contents");
        var cache = new CacheRepository(directory);
        assertEquals(jar, cache.getLibrary(library).orElseThrow());
        assertFalse(Files.exists(directory.resolve("cache")));
        Files.writeString(jar, "changed");
        assertTrue(cache.getLibrary(library).isEmpty());
    }

    /// A failed index write must leave the same library eligible for a later scan.
    @Test
    void retriesLibraryAfterIndexWriteFailure(@TempDir Path directory) throws IOException {
        Path source = Files.writeString(directory.resolve("library"), "contents");
        String hash = DigestUtils.digestToString(CacheRepository.SHA1, source);
        var library = new Library(new Artifact("example", "library", "1"), null, null, List.of(hash),
                null, null, null, null, null);
        // Leave one block for the library itself and none for index.json.
        var config = Configuration.unix().toBuilder().setBlockSize(4096).setMaxSize(8192).build();
        try (var fs = Jimfs.newFileSystem(config)) {
            Path root = fs.getPath("/");
            Path blocker = Files.writeString(root.resolve("blocker"), "reserved");
            var cache = new CacheRepository(root);
            cache.tryCacheLibrary(library, source);
            assertNotNull(cache.findCachedFile(CacheRepository.SHA1, hash));
            assertFalse(Files.exists(root.resolve("cache/index.json")));
            assertTrue(cache.getLibrary(library).isEmpty());

            Files.delete(blocker);
            cache.tryCacheLibrary(library, source);
            assertEquals("contents", Files.readString(new CacheRepository(root).getLibrary(library).orElseThrow()));
        }
    }

    /// Read-only candidates keep their mode and their cached copies stay private and writable.
    @Test
    void preservesReadOnlyCandidatePermissions() throws IOException {
        var config = Configuration.unix().toBuilder().setAttributeViews("basic", "posix").build();
        try (var fs = Jimfs.newFileSystem(config)) {
            var repository = new CacheRepository(fs.getPath("/"));
            Path source = Files.writeString(fs.getPath("/asset"), "contents");
            var permissions = PosixFilePermissions.fromString("r--------");
            Files.setPosixFilePermissions(source, permissions);
            String hash = DigestUtils.digestToString(CacheRepository.SHA1, source);

            Path cached = repository.cacheFile(source, CacheRepository.SHA1, hash);
            assertEquals("contents", Files.readString(cached));
            assertEquals(permissions, Files.getPosixFilePermissions(source));
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(cached));
            assertFalse(Files.isSameFile(source, cached));

            Files.writeString(cached, "damaged");
            repository.cacheFile(source, CacheRepository.SHA1, hash);
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(cached));
        }
    }

    /// The replaced index and its lock remain writable by the original group.
    @Test
    void preservesSharedIndexPermissions() throws IOException {
        var config = Configuration.unix().toBuilder().setAttributeViews("basic", "posix").build();
        try (var fs = Jimfs.newFileSystem(config)) {
            Path directory = Files.createDirectory(fs.getPath("/cache"));
            Path index = Files.writeString(directory.resolve("etag.json"), "{}");
            var group = fs.getUserPrincipalLookupService().lookupPrincipalByGroupName("shared");
            Files.setAttribute(index, "posix:group", group);
            var permissions = PosixFilePermissions.fromString("rw-rw----");
            Files.setPosixFilePermissions(index, permissions);

            var repository = new CacheRepository(fs.getPath("/"));
            Path lock = directory.resolve("etag.json.lock");
            assertEquals(group, Files.getAttribute(lock, "posix:group"));
            assertEquals(permissions, Files.getPosixFilePermissions(lock));

            // A lock created by an older launcher may lack group write access.
            var key = Files.getAttribute(lock, "basic:fileKey");
            Files.setPosixFilePermissions(lock, PosixFilePermissions.fromString("rw-r--r--"));
            repository.saveETagIndex();
            assertEquals(key, Files.getAttribute(lock, "basic:fileKey"));
            assertEquals(permissions, Files.getPosixFilePermissions(lock));
            assertEquals(group, Files.getAttribute(index, "posix:group"));
            assertEquals(permissions, Files.getPosixFilePermissions(index));
        }
    }

    /// New copies are independent and legacy hard links are verified after waiting for the lock.
    @Test
    void isolatesWritableCandidate() throws IOException {
        var config = Configuration.unix().toBuilder().setFileTimeSource(() -> FileTime.fromMillis(0)).build();
        try (var fs = Jimfs.newFileSystem(config)) {
            Path root = fs.getPath("/");
            Path source = Files.writeString(root.resolve("asset"), "original");
            String hash = DigestUtils.digestToString(CacheRepository.SHA1, source);
            Path cached = new CacheRepository(root).cacheFile(source, CacheRepository.SHA1, hash);
            assertFalse(Files.isSameFile(source, cached));
            Path legacy = Files.createLink(root.resolve("legacy"), cached);
            var info = response("file");
            var repository = beforeFirstUpdate(root, cache -> Files.writeString(legacy, "modified"));
            assertEquals(cached, repository.cacheRemoteFile(info, source));
            assertEquals("original", Files.readString(repository.getCachedRemoteFile(info.url(), true)));
            assertEquals("modified", Files.readString(legacy));
        }
    }

    /// A library copied into an old directory must not create an entry in the new index.
    @Test
    void isolatesLibraryIndexByDirectory(@TempDir Path directory) throws IOException {
        Path other = directory.resolve("other");
        var repository = beforeFirstUpdate(directory, cache -> cache.changeDirectory(other));
        Path source = Files.writeString(directory.resolve("source"), "contents");
        Path cached = repository.cacheLibrary(new Library("example", "library", "1"), source, false);
        assertTrue(cached.startsWith(directory.resolve("cache")));
        assertEquals("contents", Files.readString(cached));
        assertFalse(Files.exists(other.resolve("cache/index.json")));
        assertTrue(Files.exists(directory.resolve("cache/index.json")));
    }

    /// A file installed under a previous directory must not replace the active
    /// directory's URL mapping when its digest and index update finish later.
    @Test
    void isolatesPendingPublicationsByDirectory(@TempDir Path directory) throws IOException {
        Path other = directory.resolve("other");
        var info = response("file");
        Path active = Objects.requireNonNull(new CacheRepository(other).cacheText(info, "active"));
        var repository = beforeFirstUpdate(directory, cache -> cache.changeDirectory(other));
        Path input = Files.writeString(directory.resolve("download"), "other");
        Path cached = Objects.requireNonNull(repository.cacheRemoteFile(info, input));
        assertEquals("other", Files.readString(cached));
        assertEquals(active, repository.getCachedRemoteFile(info.url(), false));
        assertEquals("active", Files.readString(active));
        assertEquals(cached, new CacheRepository(directory).getCachedRemoteFile(info.url(), false));
    }

    /// Reselecting the same directory through an alias must update already loaded indexes.
    @Test
    void updatesReselectedDirectory(@TempDir Path directory) throws IOException {
        var info = response("file");
        new CacheRepository(directory).cacheText(info, "old");
        ExceptionalConsumer<CacheRepository, IOException> reselect = cache -> {
            cache.changeDirectory(directory.resolve("other"));
            cache.changeDirectory(directory.resolve("."));
            cache.injectConnection(info.url());
        };
        var http = beforeFirstUpdate(directory, reselect);
        http.cacheText(info, "new");
        assertEquals("new", Files.readString(http.getCachedRemoteFile(info.url(), true)));

        var removal = beforeFirstUpdate(directory, reselect);
        removal.removeRemoteEntry(info.url());
        removal.saveETagIndex();
        assertTrue(removal.injectConnection(info.url()).isEmpty());
        assertTrue(new CacheRepository(directory).injectConnection(info.url()).isEmpty());

        var libraries = beforeFirstUpdate(directory, reselect);
        var library = new Library("example", "library", "1");
        Path source = Files.writeString(directory.resolve("library"), "contents");
        Path cached = libraries.cacheLibrary(library, source, true);
        assertTrue(Files.isSameFile(cached, libraries.getLibrary(library).orElseThrow()));
    }

    /// Replacing an index within one timestamp tick must not hide another
    /// repository's reference to a shared file.
    @Test
    void mergesReplacedIndexWithSameTimestamp(@TempDir Path directory) throws IOException {
        var first = new CacheRepository(directory);
        var a = response("a");
        var b = response("b");
        Path shared = Objects.requireNonNull(first.cacheText(a, "original"));
        first.cacheText(b, "previous");
        Path index = directory.resolve("cache/etag.json");
        var timestamp = Files.getLastModifiedTime(index);

        var second = new CacheRepository(directory);
        assertEquals(shared, second.cacheText(b, "original"));
        Files.setLastModifiedTime(index, timestamp);
        first.cacheText(a, "replacement");

        second.changeDirectory(directory);
        assertEquals(shared, second.getCachedRemoteFile(b.url(), true));
        assertEquals("replacement", Files.readString(second.getCachedRemoteFile(a.url(), true)));
        second.cacheText(b, "other");
        assertFalse(Files.exists(shared));
    }

    /// Incomplete persisted metadata must not disrupt cleanup for valid entries.
    @Test
    void skipsIncompleteIndexEntry(@TempDir Path directory) throws IOException {
        Path index = Files.createDirectories(directory.resolve("cache")).resolve("etag.json");
        Files.writeString(index, """
                {"eTag":[{"url":"https://example.org/other","eTag":"old"}]}
                """);
        var repository = new CacheRepository(directory);
        var info = response("file");
        Path cached = Objects.requireNonNull(repository.cacheText(info, "original"));
        repository.cacheText(info, "new");
        assertFalse(Files.exists(cached));
        assertEquals("new", Files.readString(repository.getCachedRemoteFile(info.url(), false)));
    }

    /// Reclaims a verified hit just before the second repository publishes its URL.
    @Test
    void preservesContentAwaitingIndexUpdate(@TempDir Path directory) throws IOException {
        var other = new CacheRepository(directory);
        var first = response("first");
        var second = response("second");
        Path shared = Objects.requireNonNull(other.cacheText(first, "original"));
        var repository = beforeFirstUpdate(directory, cache -> {
            other.cacheText(first, "replacement");
            assertFalse(Files.exists(shared));
        });
        assertEquals(shared, repository.cacheText(second, "original"));
        assertEquals("original", Files.readString(repository.getCachedRemoteFile(second.url(), true)));
    }

    /// A download replaced between hashing and the first copy must leave neither content nor metadata.
    @Test
    void rejectsChangedSourceOnFirstCopy(@TempDir Path directory) throws IOException {
        Path source = directory.resolve("source");
        var replace = new AtomicBoolean();
        // The first timestamp request for staging occurs after hashing the source on the host.
        var config = Configuration.unix().toBuilder().setFileTimeSource(() -> {
            if (replace.getAndSet(false))
                assertDoesNotThrow(() -> Files.writeString(source, "changed"));
            return FileTime.fromMillis(0);
        }).build();
        try (var fs = Jimfs.newFileSystem(config)) {
            var cache = new CacheRepository(fs.getPath("/"));
            var info = response("file");
            var library = new Library("example", "library", "1");
            Files.writeString(source, "original");
            replace.set(true);
            assertThrows(ChecksumMismatchException.class, () -> cache.cacheRemoteFile(info, source));
            assertTrue(cache.injectConnection(info.url()).isEmpty());

            Files.writeString(source, "original");
            replace.set(true);
            assertThrows(ChecksumMismatchException.class, () -> cache.cacheLibrary(library, source, true));
            try (var files = Files.walk(fs.getPath("/cache"))) {
                assertFalse(files.anyMatch(Files::isRegularFile));
            }
        }
    }

    /// A concurrent download can replace the source path and reclaim the original hash.
    @Test
    void rejectsChangedSourceOnRetry(@TempDir Path directory) throws IOException {
        var info = response("file");
        Path source = Files.writeString(directory.resolve("download"), "first");
        Path first = Objects.requireNonNull(new CacheRepository(directory).cacheRemoteFile(info, source));
        var cache = beforeFirstUpdate(directory, repo -> {
            Files.writeString(source, "second");
            repo.cacheRemoteFile(info, source);
            assertFalse(Files.exists(first));
        });
        assertThrows(ChecksumMismatchException.class, () -> cache.cacheRemoteFile(info, source));
        assertFalse(Files.exists(first));
        assertEquals("second", Files.readString(cache.getCachedRemoteFile(info.url(), true)));
        assertEquals("second", Files.readString(new CacheRepository(directory).getCachedRemoteFile(info.url(), true)));
    }

    /// A failed writer leaves the old destination intact and removes the staged copy.
    @Test
    void discardsCancelledReplacement(@TempDir Path directory) throws IOException {
        Path destination = Files.writeString(directory.resolve("file"), "previous");
        assertThrows(CancellationException.class, () -> FileUtils.replaceFile(destination, temp -> {
            assertEquals(destination.getParent(), temp.getParent());
            Files.writeString(temp, "partial");
            throw new CancellationException();
        }));
        assertEquals("previous", Files.readString(destination));
        try (var children = Files.list(directory)) {
            assertEquals(List.of(destination), children.toList());
        }
    }

    /// A read-only download must not prevent cache repair, reclamation or staging cleanup.
    @Test
    void cachesReadOnlySource(@TempDir Path directory) throws IOException {
        var cache = new CacheRepository(directory);
        var info = response("file");
        Path source = Files.writeString(directory.resolve("source"), "original");
        String hash = DigestUtils.digestToString(CacheRepository.SHA1, source);
        assertTrue(source.toFile().setReadOnly());
        try {
            cache.tryCacheFile(source, CacheRepository.SHA1, hash);
            Path cached = cache.cacheFile(source, CacheRepository.SHA1, hash);
            Files.writeString(cached, "damaged");
            assertEquals(cached, cache.cacheRemoteFile(info, source));
            assertEquals("original", Files.readString(cached));
            cache.cacheText(info, "replacement");
            assertFalse(Files.exists(cached));

            Files.writeString(Files.createDirectory(cached).resolve("blocker"), "occupied");
            assertThrows(IOException.class, () -> cache.cacheFile(source, CacheRepository.SHA1, hash));
            try (var paths = Files.walk(directory)) {
                assertFalse(paths.anyMatch(path -> path.toString().endsWith(".tmp")));
            }
        } finally {
            assertTrue(source.toFile().setWritable(true));
        }
    }

    /// Replacing a link does not need write access to the linked file.
    @Test
    void replacesLinkToReadOnlyFile(@TempDir Path directory) throws IOException {
        Path target = Files.writeString(directory.resolve("target"), "original");
        Path link = directory.resolve("link");
        try {
            Files.createSymbolicLink(link, target);
        } catch (IOException | UnsupportedOperationException e) {
            abort("Symbolic links unavailable: " + e);
        }
        assertTrue(target.toFile().setReadOnly());
        try {
            FileUtils.replaceFile(link, staged -> Files.writeString(staged, "replacement"));
            assertTrue(Files.isRegularFile(link, LinkOption.NOFOLLOW_LINKS));
            assertEquals("replacement", Files.readString(link));
            assertEquals("original", Files.readString(target));
        } finally {
            assertTrue(target.toFile().setWritable(true));
        }
    }

    /// Reusing content must preserve the file while still publishing new index entries.
    @Test
    void reusesVerifiedContentAndRepairsCorruption(@TempDir Path directory) throws IOException {
        var cache = new CacheRepository(directory);
        var library = new Library("example", "library", "1");
        var info = response("file");
        Path source = Files.writeString(directory.resolve("source"), "original");
        String hash = DigestUtils.digestToString(CacheRepository.SHA1, source);
        Path cached = cache.cacheFile(source, CacheRepository.SHA1, hash);
        FileTime timestamp = FileTime.fromMillis(1_600_000_000_000L);
        Files.setLastModifiedTime(cached, timestamp);

        assertEquals(cached, cache.cacheFile(source, CacheRepository.SHA1, hash));
        assertEquals(cached, cache.cacheLibrary(library, source, true));
        assertEquals(cached, cache.cacheText(info, "original"));
        assertEquals(timestamp, Files.getLastModifiedTime(cached));
        var reloaded = new CacheRepository(directory);
        assertEquals(cached, reloaded.getLibrary(library).orElseThrow());
        assertEquals(cached, reloaded.getCachedRemoteFile(info.url(), true));

        Files.writeString(cached, "modified");
        assertEquals(cached, cache.cacheFile(source, CacheRepository.SHA1, hash));
        assertEquals(-1L, Files.mismatch(source, cached));
    }

    /// Simulates Windows denying replacement after another writer installed a copy.
    @Test
    void verifiesConcurrentWinner(@TempDir Path directory) throws IOException {
        Path target = directory.resolve("target");
        String hash = DigestUtils.digestToString(CacheRepository.SHA1, "original".getBytes(UTF_8));
        CacheRepository.store(target, CacheRepository.SHA1, hash, () -> {
            Files.writeString(target, "original");
            throw new AccessDeniedException(target.toString());
        });
        assertEquals("original", Files.readString(target));

        Files.writeString(target, "modified");
        var denied = new AccessDeniedException(target.toString());
        assertSame(denied, assertThrows(AccessDeniedException.class,
                () -> CacheRepository.store(target, CacheRepository.SHA1, hash, () -> {
                    throw denied;
                })));
        try (var files = Files.list(directory)) {
            assertEquals(List.of(target), files.toList());
        }
    }

    /// Multiple writers can install the same content without truncating the
    /// visible file or sharing a staging path.
    @Test
    void publishesConcurrentCopies(@TempDir Path directory) throws Exception {
        var repository = new CacheRepository(directory);
        Path source = Files.writeString(directory.resolve("source"), "contents".repeat(8192));
        String hash = DigestUtils.digestToString(CacheRepository.SHA1, source);
        var start = new CountDownLatch(1);
        var writes = new ArrayList<Future<Path>>();
        for (int i = 0; i < 8; i++) {
            writes.add(Schedulers.io().submit(() -> {
                assertTrue(start.await(5, TimeUnit.SECONDS));
                Path result = repository.cacheFile(source, CacheRepository.SHA1, hash);
                assertEquals(-1L, Files.mismatch(source, result));
                return result;
            }));
        }
        start.countDown();
        Path cached = writes.get(0).get(10, TimeUnit.SECONDS);
        for (var write : writes)
            assertEquals(cached, write.get(10, TimeUnit.SECONDS));
        try (var files = Files.list(Objects.requireNonNull(cached.getParent()))) {
            assertEquals(List.of(cached), files.toList());
        }
    }
}
