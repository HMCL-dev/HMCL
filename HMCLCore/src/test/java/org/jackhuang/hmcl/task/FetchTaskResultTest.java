// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import com.sun.net.httpserver.HttpServer;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.download.CacheRepository;
import org.jackhuang.hmcl.download.DownloadCandidate;
import org.jackhuang.hmcl.download.DownloadCandidates;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.io.ChecksumMismatchException;
import org.jackhuang.hmcl.util.io.UrlResponseInfo;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/// Verifies result publication and cleanup for streamed downloads and cache hits.
@NotNullByDefault
class FetchTaskResultTest {
    /// Redirects requests without accepting validators belonging to the target.
    private static AtomicInteger redirect(HttpServer server, String target) {
        var redirects = new AtomicInteger();
        server.createContext("/start", exchange -> {
            try (exchange) {
                redirects.incrementAndGet();
                var headers = exchange.getRequestHeaders();
                if (headers.containsKey("Range") || headers.containsKey("If-Range") || headers.containsKey("If-None-Match")) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                exchange.getResponseHeaders().set("Location", target);
                exchange.sendResponseHeaders(302, -1);
            }
        });
        return redirects;
    }

    /// A full response may roll back the original entry, including after a range retry, but not a concurrent refresh.
    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void handlesServerRollback(boolean resume, boolean concurrent, @TempDir Path directory) throws Exception {
        var repository = new CacheRepository(directory);
        var requests = new AtomicInteger();
        var resumed = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        cacheVersion(repository, url, "initial", "Tue, 02 Jan 2024 12:00:00 GMT", "no-cache");
        redirect(server, "/");
        server.createContext("/", exchange -> {
            try (exchange) {
                boolean first = requests.incrementAndGet() == 1;
                if (first && concurrent)
                    cacheVersion(repository, url, "newer", "Wed, 03 Jan 2024 12:00:00 GMT", "max-age=3600");
                if (first && resume) {
                    exchange.getResponseHeaders().set("ETag", "\"old\"");
                    exchange.getResponseHeaders().set("Connection", "close");
                    exchange.sendResponseHeaders(200, 10);
                    exchange.getResponseBody().write("old".getBytes(StandardCharsets.UTF_8));
                    exchange.getResponseBody().flush();
                    return;
                }
                if ("bytes=3-".equals(exchange.getRequestHeaders().getFirst("Range"))
                        && !exchange.getRequestHeaders().containsKey("If-None-Match")
                        && "\"old\"".equals(exchange.getRequestHeaders().getFirst("If-Range")))
                    resumed.incrementAndGet();
                exchange.getResponseHeaders().set("ETag", "\"new\"");
                exchange.getResponseHeaders().set("Last-Modified", "Mon, 01 Jan 2024 12:00:00 GMT");
                exchange.getResponseHeaders().set("Cache-Control", "max-age=3600");
                exchange.sendResponseHeaders(200, 3);
                exchange.getResponseBody().write("new".getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        try {
            assertEquals("new", runWithCache(new GetTask(resume ? url.resolve("/start") : url), repository));
            assertEquals(concurrent ? "newer" : "new", runWithCache(new GetTask(url), new CacheRepository(directory)));
            assertEquals(resume ? 1 : 0, resumed.get());
            assertEquals(resume ? 2 : 1, requests.get());
        } finally {
            server.stop(0);
        }
    }

    /// Both the initial request and a fresh retry must see updates published by another repository.
    @Test
    void refreshesValidatorsBeforeRequest(@TempDir Path directory) throws Exception {
        var first = new CacheRepository(directory);
        var second = new CacheRepository(directory);
        var validators = new ConcurrentLinkedQueue<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        var headers = HttpHeaders.of(Map.of("ETag", List.of("\"v1\""), "Cache-Control", List.of("max-age=3600")),
                (name, value) -> true);
        first.cacheText(new UrlResponseInfo(200, url, headers), "v1");
        server.createContext("/", exchange -> {
            try (exchange) {
                validators.add(Objects.toString(exchange.getRequestHeaders().getFirst("If-None-Match"), ""));
                if (validators.size() == 1) {
                    var updated = HttpHeaders.of(Map.of("ETag", List.of("\"v2\"")), (name, value) -> true);
                    first.cacheText(new UrlResponseInfo(200, url, updated), "v2");
                    exchange.sendResponseHeaders(500, -1);
                    return;
                }
                exchange.getResponseHeaders().set("ETag", "\"v3\"");
                exchange.getResponseHeaders().set("Cache-Control", "max-age=3600");
                exchange.sendResponseHeaders(200, 2);
                exchange.getResponseBody().write("v3".getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        try {
            assertEquals("v3", runWithCache(new GetTask(url), second));
            assertEquals("v3", runWithCache(new GetTask(url), second));
            assertEquals("v3", runWithCache(new GetTask(url), new CacheRepository(directory)));
            assertEquals(List.of("\"v1\"", "\"v2\""), List.copyOf(validators));
        } finally {
            server.stop(0);
        }
    }

    /// Stores a response with a distinct ETag and the specified freshness.
    private static void cacheVersion(CacheRepository cache, WebURL url, String version, String modified, String policy) throws IOException {
        var headers = HttpHeaders.of(Map.of("ETag", List.of("\"" + version + "\""),
                "Last-Modified", List.of(modified), "Cache-Control", List.of(policy)), (key, value) -> true);
        cache.cacheText(new UrlResponseInfo(200, url, headers), version);
    }

    /// Runs a fresh task against the test's cache repository.
    private static <T extends @Nullable Object> T runWithCache(FetchTask<T> task, CacheRepository repository) throws Exception {
        task.setCacheRepository(repository);
        return task.run();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void conditionalRequestWithoutETag(boolean hasLastModified, @TempDir Path directory) throws Exception {
        String timestamp = "Thu, 27 Oct 2022 07:23:58 GMT";
        byte[] body = "cached content".getBytes(StandardCharsets.UTF_8);
        var conditionalRequests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                if (timestamp.equals(exchange.getRequestHeaders().getFirst("If-Modified-Since"))) {
                    conditionalRequests.incrementAndGet();
                    exchange.sendResponseHeaders(304, -1);
                } else {
                    exchange.getResponseHeaders().set("Cache-Control", "no-cache, max-age=3600");
                    if (hasLastModified)
                        exchange.getResponseHeaders().set("Last-Modified", timestamp);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            }
        });
        server.start();
        try {
            WebURL url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            var repository = new CacheRepository();
            repository.changeDirectory(directory);
            assertEquals("cached content", runWithCache(new GetTask(url), repository));
            var reloaded = new CacheRepository();
            reloaded.changeDirectory(directory);
            assertEquals("cached content", runWithCache(new GetTask(url), reloaded));
            assertEquals(hasLastModified ? 1 : 0, conditionalRequests.get());
        } finally {
            server.stop(0);
        }
    }

    /// A redirected 304 and its unconditional retry must preserve a concurrent refresh.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void retriesChangedRedirectTarget(boolean switchDirectory, @TempDir Path directory) throws Exception {
        var cache = new CacheRepository(directory);
        Path active = switchDirectory ? directory.resolve("other") : directory;
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var target = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/target");
        cacheVersion(cache, target, "v2", "Tue, 02 Jan 2024 12:00:00 GMT", "no-cache");
        var requests = new AtomicInteger();
        var redirects = redirect(server, "/target");
        server.createContext("/target", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                if ("\"v2\"".equals(exchange.getRequestHeaders().getFirst("If-None-Match"))) {
                    if (switchDirectory)
                        cache.changeDirectory(active);
                    cacheVersion(cache, target, "v3", "Wed, 03 Jan 2024 12:00:00 GMT", "max-age=3600");
                    exchange.sendResponseHeaders(304, -1);
                } else if (!exchange.getRequestHeaders().containsKey("If-None-Match")) {
                    exchange.getResponseHeaders().set("ETag", "\"v2\"");
                    if (switchDirectory)
                        exchange.getResponseHeaders().set("Last-Modified", "Tue, 02 Jan 2024 12:00:00 GMT");
                    exchange.getResponseHeaders().set("Cache-Control", "max-age=3600");
                    exchange.sendResponseHeaders(200, 2);
                    exchange.getResponseBody().write("v2".getBytes(StandardCharsets.UTF_8));
                } else {
                    exchange.sendResponseHeaders(400, -1);
                }
            }
        });
        server.start();
        try {
            assertEquals("v2", runWithCache(new GetTask(target.resolve("/start")), cache));
            assertEquals("v3", runWithCache(new GetTask(target), new CacheRepository(active)));
            assertEquals(1, redirects.get());
            assertEquals(2, requests.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void maxAgeWithoutValidators(@TempDir Path directory) throws Exception {
        var requests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                byte[] body = Integer.toString(requests.incrementAndGet()).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Cache-Control", "max-age=2");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            WebURL url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/?distribution=temurin");
            var repository = new CacheRepository();
            repository.changeDirectory(directory);
            assertEquals("1", runWithCache(new GetTask(url), repository));
            assertEquals("1", runWithCache(new GetTask(url), repository));
            assertEquals(1, requests.get());

            WebURL other = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/?distribution=zulu");
            assertEquals("2", runWithCache(new GetTask(other), repository));
            assertEquals("1", runWithCache(new GetTask(url), repository));
            assertEquals(2, requests.get());

            Thread.sleep(2100);
            assertEquals("3", runWithCache(new GetTask(url), repository));
            assertEquals(3, requests.get());
        } finally {
            server.stop(0);
        }
    }

    /// A redirected 304 updates freshness while preserving the original bytes and charset.
    @Test
    void streamedAndCachedResults(@TempDir Path directory) throws Exception {
        var repository = new CacheRepository(directory);
        String text = "caf\u00e9";
        byte @Unmodifiable [] bytes = text.getBytes(StandardCharsets.ISO_8859_1);
        String sha1 = DigestUtils.digestToString(CacheRepository.SHA1, bytes);
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        redirect(server, "/artifact");
        server.createContext("/artifact", exchange -> {
            try (exchange) {
                int request = requests.incrementAndGet();
                if (request > 1) {
                    exchange.getResponseHeaders().set("Cache-Control", request == 2 ? "no-cache" : "max-age=3600");
                    exchange.getResponseHeaders().set("X-BMCLAPI-Hash", sha1);
                    boolean conditional = "\"revision\"".equals(exchange.getRequestHeaders().getFirst("If-None-Match"));
                    exchange.sendResponseHeaders(conditional ? 304 : 400, -1);
                    return;
                }
                exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=ISO-8859-1");
                exchange.getResponseHeaders().set("ETag", "\"revision\"");
                exchange.getResponseHeaders().set("Cache-Control", "max-age=3600");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            WebURL url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/artifact");
            WebURL start = url.resolve("/start");
            assertEquals(text, runWithCache(new GetTask(start), repository));
            var reloaded = new CacheRepository(directory);
            assertEquals(text, runWithCache(new GetTask(url), reloaded));
            Path file = Objects.requireNonNull(runWithCache(new CacheFileTask(url), reloaded));
            assertArrayEquals(bytes, Files.readAllBytes(file));
            assertEquals(file, runWithCache(new CacheFileTask(DownloadCandidates.of(url), sha1), reloaded));
            assertEquals(1, requests.get());

            Path destination = directory.resolve("downloaded");
            runWithCache(new FileDownloadTask(DownloadCandidates.of(start), destination), reloaded);
            assertArrayEquals(bytes, Files.readAllBytes(destination));
            assertEquals(text, runWithCache(new GetTask(url), new CacheRepository(directory)));
            assertEquals(text, runWithCache(new GetTask(url), new CacheRepository(directory)));
            assertEquals(3, requests.get());
        } finally {
            server.stop(0);
        }
    }

    /// A server-supplied SHA-1 must not override the caller's checksum, even for a cache hit.
    @Test
    void bmclapiCacheRespectsExpectedChecksum(@TempDir Path directory) throws Exception {
        CacheRepository repository = new CacheRepository();
        repository.changeDirectory(directory);
        Path stale = Files.writeString(directory.resolve("stale"), "old");
        String staleSha1 = DigestUtils.digestToString(CacheRepository.SHA1, stale);
        repository.cacheFile(stale, CacheRepository.SHA1, staleSha1);
        byte[] body = "new".getBytes(StandardCharsets.UTF_8);
        String sha1 = DigestUtils.digestToString(CacheRepository.SHA1, body);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("X-BMCLAPI-Hash", staleSha1);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            WebURL url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/artifact");
            var candidates = DownloadCandidates.of(new DownloadCandidate(url, null, 0, null, null));
            Path destination = directory.resolve("destination");
            // The response body differs from the cache. Only the cached copy matches this SHA-256.
            var matching = new FileDownloadTask.IntegrityCheck("SHA-256", DigestUtils.digestToString("SHA-256", stale));
            runWithCache(new FileDownloadTask(candidates, destination, matching), repository);
            assertEquals("old", Files.readString(destination));

            var download = new FileDownloadTask(candidates, destination, new FileDownloadTask.IntegrityCheck(CacheRepository.SHA1, sha1));
            download.setCaching(true);
            runWithCache(download, repository);
            assertArrayEquals(body, Files.readAllBytes(destination));

            Files.writeString(destination, "previous");
            var mismatch = new FileDownloadTask(candidates, destination, new FileDownloadTask.IntegrityCheck("SHA-256", "0".repeat(64)));
            DownloadException failure = assertThrows(DownloadException.class, () -> runWithCache(mismatch, repository));
            assertInstanceOf(ChecksumMismatchException.class, failure.getCause());
            assertEquals("previous", Files.readString(destination));

            // Use a separate repository so the preceding download cannot satisfy the initial lookup.
            CacheRepository other = new CacheRepository();
            other.changeDirectory(directory.resolve("other"));
            other.cacheFile(stale, CacheRepository.SHA1, staleSha1);
            Path cached = Objects.requireNonNull(runWithCache(new CacheFileTask(candidates, sha1), other));
            assertArrayEquals(body, Files.readAllBytes(cached));
        } finally {
            server.stop(0);
        }
    }

    /// Rejects mismatched URL cache entries both before the request and after a 304 response.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void remoteCacheRespectsExpectedChecksum(boolean fresh, @TempDir Path directory) throws Exception {
        CacheRepository repository = new CacheRepository();
        repository.changeDirectory(directory);
        AtomicInteger requests = new AtomicInteger();
        byte[] body = "new".getBytes(StandardCharsets.UTF_8);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                int request = requests.incrementAndGet();
                if (fresh || request > 1)
                    exchange.getResponseHeaders().set("Cache-Control", "max-age=3600");
                if (exchange.getRequestHeaders().containsKey("If-None-Match")) {
                    exchange.sendResponseHeaders(304, -1);
                    return;
                }
                byte[] bytes = request == 1 ? "old".getBytes(StandardCharsets.UTF_8) : body;
                exchange.getResponseHeaders().set("ETag", request == 1 ? "\"old\"" : "\"new\"");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            WebURL url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/artifact");
            assertEquals("old", runWithCache(new GetTask(url), repository));
            var candidates = DownloadCandidates.of(new DownloadCandidate(url, null, 0, null, null));
            var check = new FileDownloadTask.IntegrityCheck("SHA-256", DigestUtils.digestToString("SHA-256", body));
            Path destination = directory.resolve("destination");
            runWithCache(new FileDownloadTask(candidates, destination, check), repository);
            assertArrayEquals(body, Files.readAllBytes(destination));
            assertEquals("new", runWithCache(new GetTask(url), new CacheRepository(directory)));
            assertEquals(fresh ? 2 : 3, requests.get());
        } finally {
            server.stop(0);
        }
    }

    /// Registered checks can reject a checksum-matched entry before it replaces the destination.
    @Test
    void rejectedLocalCachePreservesDestination(@TempDir Path directory) throws Exception {
        CacheRepository repository = new CacheRepository();
        repository.changeDirectory(directory);
        Path source = Files.writeString(directory.resolve("source"), "invalid");
        String sha1 = DigestUtils.digestToString(CacheRepository.SHA1, source);
        Path cached = repository.cacheFile(source, CacheRepository.SHA1, sha1);
        Path destination = Files.writeString(directory.resolve("destination"), "previous");
        // An unusable candidate prevents a fallback download from replacing the destination.
        var task = new FileDownloadTask(DownloadCandidates.of("invalid URL"), destination,
                new FileDownloadTask.IntegrityCheck(CacheRepository.SHA1, sha1));
        task.setCaching(true);
        List<Path> checked = new ArrayList<>();
        task.addIntegrityCheckHandler((file, target) -> {
            checked.add(file);
            assertEquals(destination, target);
            assertFalse(Files.isSameFile(cached, file));
            assertEquals("invalid", Files.readString(file));
            throw new IOException("Rejected cached contents");
        });

        assertThrows(DownloadException.class, () -> runWithCache(task, repository));
        assertEquals(1, checked.size());
        assertFalse(Files.exists(checked.get(0)));
        assertEquals("previous", Files.readString(destination));
    }

    /// An invalid record or a truncated UTF-8 sequence is replaced by the next cacheable response.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rebuildsMalformedIndex(boolean truncated, @TempDir Path directory) throws Exception {
        Path index = Files.createDirectory(directory.resolve("cache")).resolve("etag.json");
        if (truncated)
            Files.write(index, new byte[]{(byte) 0xC3});
        else
            Files.writeString(index, "{\"eTag\":[{\"expires\":null}]}");
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = startFileServer(requests);
        try {
            WebURL url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            assertEquals("x", runWithCache(new GetTask(url), new CacheRepository(directory)));
            assertEquals(1, requests.get());
            assertNotNull(new CacheRepository(directory).snapshot(url).hash());
        } finally {
            server.stop(0);
        }
    }

    /// Starts a server returning a cacheable one-byte file and counting each request.
    private static HttpServer startFileServer(AtomicInteger requests) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                exchange.getResponseHeaders().set("ETag", "\"revision\"");
                exchange.sendResponseHeaders(200, 1);
                exchange.getResponseBody().write('x');
            }
        });
        server.start();
        return server;
    }

    /// Cache writes must not consume installation space, and a failed download must preserve the old file.
    @ParameterizedTest
    @CsvSource({"false, 12", "true, 12", "true, 8"})
    void reservesSpaceForInstallationBeforeCaching(boolean caching, int capacityKiB, @TempDir Path directory) throws Exception {
        Path source = Files.writeString(directory.resolve("source"), "x".repeat(8192));
        String hash = DigestUtils.digestToString(CacheRepository.SHA1, source);
        var config = Configuration.unix().toBuilder().setBlockSize(4096).setMaxSize(capacityKiB * 1024).build();
        try (var fs = Jimfs.newFileSystem(config)) {
            Path root = fs.getPath("/");
            Path destination = Files.writeString(root.resolve("destination"), "previous");
            var task = new FileDownloadTask(source.toUri().toString(), destination,
                    new FileDownloadTask.IntegrityCheck(CacheRepository.SHA1, hash));
            task.setCaching(caching);
            var cache = new CacheRepository(root);
            if (capacityKiB == 8) {
                assertThrows(DownloadException.class, () -> runWithCache(task, cache));
                assertEquals("previous", Files.readString(destination));
            } else {
                runWithCache(task, cache);
                assertEquals(-1L, Files.mismatch(source, destination));
            }
            try (var files = Files.walk(root)) {
                assertEquals(List.of(destination), files.filter(Files::isRegularFile).toList());
            }
        }
    }

    /// A candidate fits if installed first. A failed cache restore must leave the old file intact.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void installsLocalFilesWithLimitedSpace(boolean cached) throws Exception {
        var config = Configuration.unix().toBuilder().setBlockSize(4096).setMaxSize(20 * 1024).build();
        try (var fs = Jimfs.newFileSystem(config)) {
            Path root = fs.getPath("/");
            var cache = new CacheRepository(root);
            Path source = Files.writeString(root.resolve("source"), "x".repeat(8192));
            Path destination = Files.writeString(root.resolve("destination"), "previous");
            String hash = DigestUtils.digestToString(CacheRepository.SHA1, source);
            var task = new FileDownloadTask(DownloadCandidates.of("invalid URL"), destination,
                    new FileDownloadTask.IntegrityCheck(CacheRepository.SHA1, hash));
            task.setCaching(true);
            if (cached) {
                cache.cacheFile(source, CacheRepository.SHA1, hash);
                assertThrows(DownloadException.class, () -> runWithCache(task, cache));
                assertEquals("previous", Files.readString(destination));
            } else {
                task.setCandidate(source);
                runWithCache(task, cache);
                assertEquals(-1L, Files.mismatch(source, destination));
            }
        }
    }

    /// A cache write failure must not trigger another download.
    @Test
    void remoteCacheFailureKeepsPublishedFile(@TempDir Path directory) throws Exception {
        CacheRepository repository = new CacheRepository();
        repository.changeDirectory(directory);
        // A file system error is not a corrupt document that can be overwritten.
        Path index = Files.createDirectories(directory.resolve("cache/etag.json"));
        Path marker = Files.writeString(index.resolve("marker"), "preserve");
        Path destination = Files.writeString(directory.resolve("destination"), "previous");
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = startFileServer(requests);
        try {
            WebURL url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            var candidate = new DownloadCandidate(url, null, 1, null, null);
            runWithCache(new FileDownloadTask(DownloadCandidates.of(candidate), destination), repository);
            assertEquals("x", Files.readString(destination));
            assertEquals("preserve", Files.readString(marker));
            assertEquals(1, requests.get());
        } finally {
            server.stop(0);
        }
    }

    /// Cancellation during completion aborts retries and fallback for both HTTP and file URLs.
    @Test
    void cancellationDuringFinishStopsRetries(@TempDir Path directory) throws IOException {
        CacheRepository repository = new CacheRepository();
        repository.changeDirectory(directory);
        Path source = Files.writeString(directory.resolve("source"), "x");
        Path destination = Files.writeString(directory.resolve("destination"), "previous");
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = startFileServer(requests);
        try {
            WebURL http = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            WebURL local = WebURL.parse(source.toUri().toString());
            for (WebURL url : List.of(local, http)) {
                var candidate = new DownloadCandidate(url, null, 1, null, null);
                var task = new FileDownloadTask(DownloadCandidates.of(candidate, DownloadCandidate.of(local)), destination);
                List<Path> temporaryFiles = new ArrayList<>();
                task.addIntegrityCheckHandler((temporary, target) -> {
                    temporaryFiles.add(temporary);
                    throw new CancellationException();
                });

                assertThrows(CancellationException.class, () -> runWithCache(task, repository));
                assertEquals(1, temporaryFiles.size());
                assertFalse(Files.exists(temporaryFiles.get(0)));
                assertEquals("previous", Files.readString(destination));
            }
            assertEquals(1, requests.get());
        } finally {
            server.stop(0);
        }
    }

    /// Checks that a rejected file never replaces the destination and its temporary sink is removed.
    @Test
    void failedIntegrityCheckDiscardsTemporaryFile(@TempDir Path directory) throws Exception {
        Path source = Files.writeString(directory.resolve("source"), "invalid");
        Path destination = Files.writeString(directory.resolve("destination"), "previous");
        DownloadCandidate candidate = new DownloadCandidate(WebURL.parse(source.toUri().toString()), null, 0, null, null);
        var task = new FileDownloadTask(DownloadCandidates.of(candidate), destination);
        List<Path> temporaryFiles = new ArrayList<>();
        task.addIntegrityCheckHandler((temporary, target) -> {
            temporaryFiles.add(temporary);
            assertEquals("invalid", Files.readString(temporary));
            throw new IOException("Invalid contents");
        });

        CacheRepository repository = new CacheRepository();
        repository.changeDirectory(directory);
        task.setCacheRepository(repository);
        assertThrows(DownloadException.class, task::run);
        assertThrows(IllegalStateException.class, task::resultNow);
        assertEquals("previous", Files.readString(destination));
        assertEquals(1, temporaryFiles.size());
        assertFalse(Files.exists(temporaryFiles.get(0)));
    }

    /// Cancelling during a transfer preserves the destination and skips the remaining attempts.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cancellationDuringTransferStopsRetries(boolean runDirectly, @TempDir Path directory) throws IOException {
        Path source = Files.writeString(directory.resolve("source"), "new contents");
        Path destination = Files.writeString(directory.resolve("destination"), "previous");
        var candidate = new DownloadCandidate(WebURL.parse(source.toUri().toString()), null, 2, null, null);
        AtomicInteger attempts = new AtomicInteger();
        var download = new FileDownloadTask(DownloadCandidates.of(candidate), destination) {
            /// Counts each attempt independently of progress delivery.
            @Override
            protected void beforeDownload(WebURL url) {
                attempts.incrementAndGet();
            }
        };
        download.addTaskListener(new TaskListener() {
            /// Cancels the transfer after bytes have reached the sink.
            @Override
            public void onTaskProgress(Task<?> task, double fraction) {
                if (task == download && fraction > 0)
                    download.cancel();
            }
        });

        if (runDirectly)
            assertThrows(CancellationException.class, download::run);
        else
            assertFalse(download.test());
        assertInstanceOf(CancellationException.class, download.exceptionNow());
        assertEquals(1, attempts.get());
        assertEquals("previous", Files.readString(destination));
    }
}
