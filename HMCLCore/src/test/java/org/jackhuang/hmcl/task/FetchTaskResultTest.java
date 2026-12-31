// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.download.CacheRepository;
import org.jackhuang.hmcl.download.DownloadCandidate;
import org.jackhuang.hmcl.download.DownloadCandidates;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.io.ChecksumMismatchException;
import org.jackhuang.hmcl.util.io.NetworkUtils;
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
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/// Verifies result publication and cleanup for streamed downloads and cache hits.
@NotNullByDefault
class FetchTaskResultTest {
    /// Uses a full fallback body and requests ranges only with a usable If-Range validator.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "\"old\" |                              | false | \"old\"",
            "        | Thu, 27 Oct 2022 07:23:58 GMT | false | Thu, 27 Oct 2022 07:23:58 GMT",
            "0x123   | Thu, 27 Oct 2022 07:23:58 GMT | false | Thu, 27 Oct 2022 07:23:58 GMT",
            "W/\"v1\"| Thu, 27 Oct 2022 07:23:58 GMT | false |",
            "        | Thu, 27 Oct 2022 07:23:58 GMT | true  |",
            "        | Thu, 1 Jan 2099 00:00:00 GMT  | false |"
    })
    void reuseFullResponseOnResume(@Nullable String tag, @Nullable String modified, boolean vary,
                                   @Nullable String expectedRange, @TempDir Path directory) throws Exception {
        var requests = new AtomicInteger();
        var ranges = new ArrayList<@Nullable String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                if (requests.incrementAndGet() == 1) {
                    if (tag != null)
                        exchange.getResponseHeaders().set("ETag", tag);
                    if (modified != null)
                        exchange.getResponseHeaders().set("Last-Modified", modified);
                    if (vary)
                        exchange.getResponseHeaders().set("Vary", "Accept-Language");
                    exchange.getResponseHeaders().set("Connection", "close");
                    exchange.sendResponseHeaders(200, 10);
                    exchange.getResponseBody().write("old".getBytes(StandardCharsets.UTF_8));
                    exchange.getResponseBody().flush();
                    return;
                }
                if ("bytes=3-".equals(exchange.getRequestHeaders().getFirst("Range")))
                    ranges.add(exchange.getRequestHeaders().getFirst("If-Range"));
                exchange.getResponseHeaders().set("ETag", "\"new\"");
                exchange.sendResponseHeaders(200, 3);
                exchange.getResponseBody().write("new".getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        try {
            var repository = new CacheRepository(directory);
            var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            assertEquals("new", runWithCache(new GetTask(url), repository));
            assertEquals(expectedRange == null ? List.of() : List.of(expectedRange), ranges);
            assertEquals(2, requests.get());
        } finally {
            server.stop(0);
        }
    }

    /// Only the original response URL can supply the remainder of an interrupted transfer.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void resumeFollowsRedirectsWithoutForwardingRange(boolean changed, @TempDir Path directory) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var source = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/source");
        var redirects = new AtomicInteger();
        var ranges = new AtomicInteger();
        server.createContext("/source", exchange -> {
            try (exchange) {
                if (exchange.getRequestHeaders().containsKey("Range") || exchange.getRequestHeaders().containsKey("If-Range"))
                    ranges.incrementAndGet();
                String location = redirects.incrementAndGet() == 1 || !changed ? "/original" : "/other";
                exchange.getResponseHeaders().set("Location", location);
                exchange.sendResponseHeaders(302, -1);
            }
        });
        server.createContext("/", exchange -> {
            try (exchange) {
                var headers = exchange.getResponseHeaders();
                // These distinct resources happen to use the same tag and content length.
                headers.set("ETag", "\"revision\"");
                headers.set("Cache-Control", "max-age=3600");
                if (redirects.get() == 1) {
                    headers.set("Connection", "close");
                    exchange.sendResponseHeaders(200, 6);
                    exchange.getResponseBody().write("old".getBytes(StandardCharsets.UTF_8));
                    exchange.getResponseBody().flush();
                } else if ("bytes=3-".equals(exchange.getRequestHeaders().getFirst("Range"))
                        && "\"revision\"".equals(exchange.getRequestHeaders().getFirst("If-Range"))) {
                    ranges.incrementAndGet();
                    headers.set("Content-Range", "bytes 3-5/6");
                    exchange.sendResponseHeaders(206, 3);
                    exchange.getResponseBody().write("end".getBytes(StandardCharsets.UTF_8));
                } else {
                    exchange.sendResponseHeaders(200, 6);
                    exchange.getResponseBody().write("newend".getBytes(StandardCharsets.UTF_8));
                }
            }
        });
        server.start();
        try {
            var repository = new CacheRepository(directory);
            var candidates = DownloadCandidates.of(new DownloadCandidate(source, null, 1, null, null));
            String expected = changed ? "newend" : "oldend";
            assertEquals(expected, runWithCache(new GetTask(candidates), repository));
            assertEquals(2, redirects.get());
            assertEquals(changed ? 0 : 1, ranges.get());
            var target = source.resolve(changed ? "/other" : "/original");
            assertEquals(expected, cachedText(repository, target));
        } finally {
            server.stop(0);
        }
    }

    /// The completed download honors storage restrictions on every range and the final cache policy.
    @ParameterizedTest
    @CsvSource({"max-age=3600, no-store, false", "max-age=3600, no-cache, true", "no-store, max-age=3600, false"})
    void resumedDownloadUsesLatestPolicy(String initial, String policy, boolean retained, @TempDir Path directory) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new AtomicInteger();
        server.createContext("/", exchange -> {
            try (exchange) {
                var headers = exchange.getResponseHeaders();
                headers.set("ETag", "\"v1\"");
                if (requests.incrementAndGet() == 1) {
                    headers.set("Connection", "close");
                    headers.set("Cache-Control", initial);
                    exchange.sendResponseHeaders(200, 6);
                    exchange.getResponseBody().write("abc".getBytes(StandardCharsets.UTF_8));
                    exchange.getResponseBody().flush();
                } else if ("bytes=3-".equals(exchange.getRequestHeaders().getFirst("Range"))) {
                    headers.set("Cache-Control", policy);
                    headers.set("Content-Range", "bytes 3-5/6");
                    exchange.sendResponseHeaders(206, 3);
                    exchange.getResponseBody().write("def".getBytes(StandardCharsets.UTF_8));
                } else {
                    exchange.sendResponseHeaders(500, -1);
                }
            }
        });
        server.start();
        try {
            var repository = new CacheRepository(directory);
            var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            var candidates = DownloadCandidates.of(new DownloadCandidate(url, null, 1, null, null));
            assertEquals("abcdef", runWithCache(new GetTask(candidates), repository));
            assertEquals(2, requests.get());
            repository.changeDirectory(directory);
            assertNull(repository.getCachedResponse(url));
            assertEquals(retained, !repository.snapshot(url).validators().isEmpty());
        } finally {
            server.stop(0);
        }
    }

    /// An unsolicited partial response or an error with a cached hash cannot complete a full download.
    @ParameterizedTest
    @ValueSource(ints = {206, 404, 503})
    void invalidResponseCannotPublishContent(int status, @TempDir Path directory) throws Exception {
        var repository = new CacheRepository(directory);
        Path body = Files.writeString(directory.resolve("cached"), "old");
        String hash = DigestUtils.digestToString(CacheRepository.SHA1, body);
        repository.cacheFile(body, CacheRepository.SHA1, hash);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Cache-Control", "max-age=3600");
                if (status == 206)
                    exchange.getResponseHeaders().set("Content-Range", "bytes 3-5/6");
                else
                    exchange.getResponseHeaders().set("X-BMCLAPI-Hash", hash);
                exchange.sendResponseHeaders(status, 3);
                exchange.getResponseBody().write("end".getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        try {
            var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            var candidates = DownloadCandidates.of(new DownloadCandidate(url, null, 0, null, null));
            Path destination = Files.writeString(directory.resolve("destination"), "previous");
            var task = new FileDownloadTask(candidates, destination);
            assertThrows(DownloadException.class, () -> runWithCache(task, repository));
            assertEquals("previous", Files.readString(destination));
            assertNull(repository.snapshot(url).hash());
        } finally {
            server.stop(0);
        }
    }

    /// Reads the bytes of a fresh cache entry as UTF-8.
    private static String cachedText(CacheRepository repository, WebURL url) throws IOException {
        return Files.readString(Objects.requireNonNull(repository.getCachedResponse(url)).file());
    }

    /// Runs a fresh task against the test's cache repository.
    private static <T extends @Nullable Object> T runWithCache(FetchTask<T> task, CacheRepository repository) throws Exception {
        task.setCacheRepository(repository);
        return task.run();
    }

    /// Last-Modified allows revalidation without an ETag.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void conditionalRequestWithoutETag(boolean hasLastModified, @TempDir Path directory) throws Exception {
        String timestamp = "Thu, 27 Oct 2022 07:23:58 GMT";
        byte @Unmodifiable [] body = "cached content".getBytes(StandardCharsets.UTF_8);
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
            var repository = new CacheRepository(directory);
            assertEquals("cached content", runWithCache(new GetTask(url), repository));
            assertEquals("cached content", runWithCache(new GetTask(url), new CacheRepository(directory)));
            assertEquals(hasLastModified ? 1 : 0, conditionalRequests.get());
        } finally {
            server.stop(0);
        }
    }

    /// Checks whether a conditional response permits reuse after reopening the on-disk index.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "max-age=3600                              | 0    | false | true  | true",
            "max-age=3600                              | 0    | true  | true  | true",
            "Max-Age=3600                              | 0    | false | true  | true",
            "max-age=3600                              | 3600 | false | false | true",
            "s-maxage=3600, max-age=0                  | 0    | false | false | true",
            "foo-max-age=3600, max-age=0               | 0    | false | false | true",
            "No-Store, max-age=3600                    | 0    | false | false | false",
            "no-cache, max-age=3600                    | 0    | false | false | true",
            "ext=\"a, no-store, max-age=0\", max-age=3600 | 0    | false | true  | true"
    })
    void revalidatedCache(String policy, long age, boolean bmclapi, boolean fresh, boolean retained,
                          @TempDir Path directory) throws Exception {
        var requests = new AtomicInteger();
        byte @Unmodifiable [] body = "old".getBytes(StandardCharsets.UTF_8);
        String hash = DigestUtils.digestToString(CacheRepository.SHA1, body);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                int request = requests.incrementAndGet();
                var headers = exchange.getResponseHeaders();
                if (request == 2 && "\"old\"".equals(exchange.getRequestHeaders().getFirst("If-None-Match"))) {
                    headers.set("ETag", "\"old\"");
                    headers.set("Cache-Control", policy);
                    headers.set("Age", Long.toString(age));
                    if (bmclapi)
                        headers.set("X-BMCLAPI-Hash", hash);
                    exchange.sendResponseHeaders(304, -1);
                    return;
                }
                headers.set("Cache-Control", "no-cache");
                headers.set("ETag", request == 1 ? "\"old\"" : "\"new\"");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(request == 1 ? body : "new".getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        try {
            var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            var repository = new CacheRepository(directory);
            assertEquals("old", runWithCache(new GetTask(url), repository));
            assertEquals("old", runWithCache(new GetTask(url), repository));
            var reloaded = new CacheRepository(directory);
            assertEquals(retained, !reloaded.snapshot(url).validators().isEmpty());
            assertEquals(fresh ? "old" : "new", runWithCache(new GetTask(url), reloaded));
            assertEquals(fresh ? 2 : 3, requests.get());
        } finally {
            server.stop(0);
        }
    }

    /// Both HTTP paths follow exactly twenty redirects and reject the next hop.
    @ParameterizedTest
    @ValueSource(ints = {20, 21})
    void redirectLimit(int hops, @TempDir Path directory) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                int hop = Integer.parseInt(exchange.getRequestURI().getPath().substring(1));
                if (hop < hops) {
                    exchange.getResponseHeaders().set("Location", "/" + (hop + 1));
                    exchange.sendResponseHeaders(302, -1);
                } else {
                    exchange.sendResponseHeaders(200, 1);
                    exchange.getResponseBody().write('x');
                }
            }
        });
        server.start();
        try {
            var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/0");
            var repository = new CacheRepository(directory);
            var task = new GetTask(DownloadCandidates.of(new DownloadCandidate(url, null, 0, null, null)));
            if (hops == 20) {
                assertEquals("x", runWithCache(task, repository));
                assertEquals("x", NetworkUtils.doGet(url));
            } else {
                assertThrows(DownloadException.class, () -> runWithCache(task, repository));
                assertThrows(IOException.class, () -> NetworkUtils.doGet(url));
            }
        } finally {
            server.stop(0);
        }
    }

    /// A redirect selects the target's validator and refreshes only the target's cached response.
    @Test
    void redirectRevalidatesTarget(@TempDir Path directory) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var sourceRequests = new AtomicInteger();
        var targetRequests = new AtomicInteger();
        var source = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/source");
        var target = source.resolve("/target");
        var repository = new CacheRepository(directory);
        var sourceHeaders = HttpHeaders.of(Map.of("ETag", List.of("\"source\"")), (k, v) -> true);
        var targetHeaders = HttpHeaders.of(Map.of("ETag", List.of("\"target\"")), (k, v) -> true);
        repository.cacheText(new UrlResponseInfo(200, source, sourceHeaders), "source");
        repository.cacheText(new UrlResponseInfo(200, target, targetHeaders), "target");
        server.createContext("/source", exchange -> {
            try (exchange) {
                sourceRequests.incrementAndGet();
                exchange.getResponseHeaders().set("Location", "/target");
                exchange.sendResponseHeaders(302, -1);
            }
        });
        server.createContext("/target", exchange -> {
            try (exchange) {
                targetRequests.incrementAndGet();
                if (!"\"target\"".equals(exchange.getRequestHeaders().getFirst("If-None-Match"))) {
                    exchange.sendResponseHeaders(503, -1);
                    return;
                }
                exchange.getResponseHeaders().set("ETag", "\"target\"");
                exchange.getResponseHeaders().set("Cache-Control", "max-age=3600");
                exchange.sendResponseHeaders(304, -1);
            }
        });
        server.start();
        try {
            var candidates = DownloadCandidates.of(new DownloadCandidate(source, null, 0, null, null));
            assertEquals("target", runWithCache(new GetTask(candidates), repository));
            repository.changeDirectory(directory);
            assertEquals("target", cachedText(repository, target));
            assertNull(repository.getCachedResponse(source));
            assertEquals(Map.of("if-none-match", "\"source\""), repository.snapshot(source).validators());
            assertEquals("target", runWithCache(new GetTask(candidates), repository));
            assertEquals(2, sourceRequests.get());
            assertEquals(1, targetRequests.get());
        } finally {
            server.stop(0);
        }
    }

    /// Equal modification times cannot distinguish variants when the original request fields are unknown.
    @ParameterizedTest
    @ValueSource(ints = {200, 304})
    void redirectDoesNotReuseAnotherLanguage(int firstVary, @TempDir Path directory) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var source = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/source");
        var target = source.resolve("/target");
        var repository = new CacheRepository(directory);
        String modified = "Thu, 27 Oct 2022 07:23:58 GMT";
        var initial = HttpHeaders.of(Map.of("Last-Modified", List.of(modified), "Vary", List.of("Accept-Language")),
                (name, value) -> firstVary == 200 || !name.equalsIgnoreCase("vary"));
        repository.cacheText(new UrlResponseInfo(200, target, initial), "other language");
        repository.changeDirectory(directory);
        var requests = new AtomicInteger();
        server.createContext("/source", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Location", "/target");
                exchange.sendResponseHeaders(302, -1);
            }
        });
        server.createContext("/target", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                exchange.getResponseHeaders().set("Vary", "Accept-Language");
                exchange.getResponseHeaders().set("Last-Modified", modified);
                if (modified.equals(exchange.getRequestHeaders().getFirst("If-Modified-Since"))) {
                    exchange.sendResponseHeaders(304, -1);
                } else {
                    byte @Unmodifiable [] body = "current language".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            }
        });
        server.start();
        try {
            var candidates = DownloadCandidates.of(new DownloadCandidate(source, null, 0, null, null));
            assertEquals("current language", runWithCache(new GetTask(candidates), repository));
            assertEquals(firstVary == 200 ? 1 : 2, requests.get());
            repository.changeDirectory(directory);
            assertTrue(repository.snapshot(target).validators().isEmpty());
        } finally {
            server.stop(0);
        }
    }

    /// A completed 200 may only change the URL mapping seen before the request was sent.
    @ParameterizedTest
    @CsvSource({
            "miss, no-store", "unvalidated, no-store", "conditional, no-store",
            "miss, max-age=3600", "conditional, max-age=3600"
    })
    void lateFullResponsePreservesConcurrentUpdate(String initial, String policy, @TempDir Path directory) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        var repository = new CacheRepository(directory);
        if (!initial.equals("miss")) {
            var headers = HttpHeaders.of(Map.of("Cache-Control", List.of("max-age=1"), "ETag", List.of("\"old\"")),
                    (k, v) -> initial.equals("conditional") || !k.equalsIgnoreCase("etag"));
            repository.cacheText(new UrlResponseInfo(200, url, headers, System.currentTimeMillis() - 2_000), "old");
        }
        var newer = HttpHeaders.of(Map.of("Cache-Control", List.of("max-age=3600"), "ETag", List.of("\"new\"")),
                (k, v) -> true);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Cache-Control", policy);
                exchange.sendResponseHeaders(200, 2);
                exchange.getResponseBody().write('v');
                exchange.getResponseBody().flush();
                repository.cacheText(new UrlResponseInfo(200, url, newer), "new");
                exchange.getResponseBody().write('1');
            }
        });
        server.start();
        try {
            assertEquals("v1", runWithCache(new GetTask(url), repository));
            assertEquals("new", cachedText(repository, url));
            repository.changeDirectory(directory);
            assertEquals("new", cachedText(repository, url));
        } finally {
            server.stop(0);
        }
    }

    /// Contention with a second index writer cannot invalidate a file already installed by the task.
    @ParameterizedTest
    @ValueSource(ints = {200, 304})
    void overlappingIndexLockKeepsDownload(int status, @TempDir Path directory) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        var repository = new CacheRepository(directory);
        var headers = HttpHeaders.of(Map.of("ETag", List.of("\"v1\"")), (k, v) -> true);
        var cached = Objects.requireNonNull(repository.cacheText(new UrlResponseInfo(200, url, headers), "old"));
        var snapshot = repository.snapshot(url);
        var requests = new AtomicInteger();
        server.createContext("/", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                exchange.getResponseHeaders().set("Cache-Control", "max-age=3600");
                exchange.getResponseHeaders().set("ETag", status == 304 ? "\"v1\"" : "\"v2\"");
                exchange.sendResponseHeaders(status, status == 304 ? -1 : 3);
                if (status == 200)
                    exchange.getResponseBody().write("new".getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        try (var channel = FileChannel.open(directory.resolve("cache/etag.json.lock"), StandardOpenOption.WRITE);
             var ignored = channel.lock()) {
            var destination = directory.resolve("destination");
            var candidates = DownloadCandidates.of(new DownloadCandidate(url, null, 0, null, null));
            runWithCache(new FileDownloadTask(candidates, destination), repository);
            assertEquals(status == 304 ? "old" : "new", Files.readString(destination));
            assertEquals(1, requests.get());
        } finally {
            server.stop(0);
        }
        repository.changeDirectory(directory);
        assertNull(repository.getCachedResponse(url));
        assertEquals(snapshot.hash(), repository.snapshot(url).hash());
        assertEquals(snapshot.validators(), repository.snapshot(url).validators());
        assertEquals("old", Files.readString(cached));
    }

    /// An in-flight 304 must not overwrite a concurrent policy change or evict a new representation.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void lateRevalidationPreservesConcurrentUpdate(boolean sameTag, @TempDir Path directory) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        var repository = new CacheRepository(directory);
        var initial = HttpHeaders.of(Map.of("ETag", List.of("\"v1\""),
                "Cache-Control", List.of("max-age=0")), (k, v) -> true);
        repository.cacheText(new UrlResponseInfo(200, url, initial), "old");
        String tag = sameTag ? "\"v1\"" : "\"v2\"";
        String body = sameTag ? "old" : "new";
        var replacement = HttpHeaders.of(Map.of("ETag", List.of(tag),
                "Cache-Control", List.of(sameTag ? "no-cache" : "max-age=3600")), (k, v) -> true);
        var requests = new AtomicInteger();
        server.createContext("/", exchange -> {
            try (exchange) {
                if (requests.incrementAndGet() != 1 || !"\"v1\"".equals(exchange.getRequestHeaders().getFirst("If-None-Match"))) {
                    exchange.sendResponseHeaders(503, -1);
                    return;
                }
                repository.cacheText(new UrlResponseInfo(200, url, replacement), body);
                exchange.getResponseHeaders().set("ETag", "\"v1\"");
                exchange.getResponseHeaders().set("Cache-Control", "max-age=3600");
                exchange.sendResponseHeaders(304, -1);
            }
        });
        server.start();
        try {
            var candidates = DownloadCandidates.of(new DownloadCandidate(url, null, 0, null, null));
            assertEquals(body, runWithCache(new GetTask(candidates), repository));
            assertEquals(1, requests.get());
            repository.changeDirectory(directory);
            assertEquals(Map.of("if-none-match", tag), repository.snapshot(url).validators());
            if (sameTag)
                assertNull(repository.getCachedResponse(url));
            else
                assertEquals(body, cachedText(repository, url));
        } finally {
            server.stop(0);
        }
    }

    /// A 304 with a different SHA-1 must use the identified file or retry unconditionally
    /// in the cache directory selected before the request.
    @ParameterizedTest
    @CsvSource({"true, false", "false, false", "true, true", "false, true"})
    void revalidationChecksBmclapiHash(boolean cached, boolean switchDirectory, @TempDir Path directory) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        var repository = new CacheRepository(directory);
        String tag = "W/\"v1\"";
        var initial = HttpHeaders.of(Map.of("ETag", List.of(tag)), (k, v) -> true);
        repository.cacheText(new UrlResponseInfo(200, url, initial), "old");
        byte @Unmodifiable [] body = "new".getBytes(StandardCharsets.UTF_8);
        String hash = DigestUtils.digestToString(CacheRepository.SHA1, body);
        if (cached)
            repository.cacheFile(Files.write(directory.resolve("other"), body), CacheRepository.SHA1, hash);
        var requests = new AtomicInteger();
        server.createContext("/", exchange -> {
            try (exchange) {
                int request = requests.incrementAndGet();
                if (request == 1 && tag.equals(exchange.getRequestHeaders().getFirst("If-None-Match"))) {
                    if (switchDirectory)
                        repository.changeDirectory(directory.resolve("second"));
                    exchange.getResponseHeaders().set("ETag", tag);
                    exchange.getResponseHeaders().set("X-BMCLAPI-Hash", hash);
                    exchange.getResponseHeaders().set("Cache-Control", "max-age=3600");
                    exchange.sendResponseHeaders(304, -1);
                } else if (request == 2 && !exchange.getRequestHeaders().containsKey("If-None-Match")) {
                    exchange.getResponseHeaders().set("Cache-Control", "max-age=3600");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                } else {
                    exchange.sendResponseHeaders(503, -1);
                }
            }
        });
        server.start();
        try {
            var candidates = DownloadCandidates.of(new DownloadCandidate(url, null, 0, null, null));
            Path file = Objects.requireNonNull(runWithCache(new CacheFileTask(candidates), repository));
            assertArrayEquals(body, Files.readAllBytes(file));
            assertTrue(file.startsWith(directory.resolve("cache")));
            assertEquals(cached ? 1 : 2, requests.get());
            repository.changeDirectory(directory);
            assertTrue(repository.snapshot(url).validators().isEmpty());
        } finally {
            server.stop(0);
        }
    }

    /// Retries without a condition when the 304 identifies a different representation.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void conflictingResponseValidator(boolean useETag, @TempDir Path directory) throws Exception {
        var requests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                int request = requests.incrementAndGet();
                var headers = exchange.getResponseHeaders();
                if (useETag)
                    headers.set("ETag", request == 1 ? "\"old\"" : "\"new\"");
                else
                    headers.set("Last-Modified", request == 1 ? "Thu, 27 Oct 2022 07:23:58 GMT" : "Fri, 28 Oct 2022 07:23:58 GMT");
                if (exchange.getRequestHeaders().containsKey(useETag ? "If-None-Match" : "If-Modified-Since")) {
                    headers.set("Cache-Control", "max-age=3600");
                    exchange.sendResponseHeaders(304, -1);
                    return;
                }
                byte @Unmodifiable [] body = (request == 1 ? "old" : "new").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            var repository = new CacheRepository(directory);
            assertEquals("old", runWithCache(new GetTask(url), repository));
            assertEquals("new", runWithCache(new GetTask(url), repository));
            assertEquals(3, requests.get());
        } finally {
            server.stop(0);
        }
    }

    /// Retains the stored max-age directive when a 304 omits Cache-Control and Expires.
    @Test
    void revalidatedCacheWithoutFreshnessHeaders(@TempDir Path directory) throws Exception {
        var requests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                int request = requests.incrementAndGet();
                var headers = exchange.getResponseHeaders();
                if (request == 2 && "\"old\"".equals(exchange.getRequestHeaders().getFirst("If-None-Match"))) {
                    headers.set("ETag", "\"old\"");
                    exchange.sendResponseHeaders(304, -1);
                    return;
                }
                // Make the initial response immediately stale while preserving max-age=3600; HttpServer overwrites Date.
                headers.set("Age", "3601");
                headers.set("Cache-Control", "max-age=3600");
                headers.set("ETag", "\"old\"");
                byte @Unmodifiable [] body = "old".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            var repository = new CacheRepository(directory);
            assertEquals("old", runWithCache(new GetTask(url), repository));
            assertEquals("old", runWithCache(new GetTask(url), repository));
            var reloaded = new CacheRepository(directory);
            assertEquals("old", runWithCache(new GetTask(url), reloaded));
            assertEquals(2, requests.get());
        } finally {
            server.stop(0);
        }
    }

    /// Reuses the response once without adopting a new strong validator or extending freshness.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void revalidationWithoutMatchingStrongETagDoesNotRefresh(boolean weakETag, @TempDir Path directory) throws Exception {
        var requests = new AtomicInteger();
        String lastModified = "Thu, 27 Oct 2022 07:23:58 GMT";
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                int request = requests.incrementAndGet();
                var headers = exchange.getResponseHeaders();
                if (request == 2) {
                    if (weakETag && "W/\"v1\"".equals(exchange.getRequestHeaders().getFirst("If-None-Match"))) {
                        headers.set("ETag", "\"v1\"");
                        headers.set("Cache-Control", "max-age=3600");
                        exchange.sendResponseHeaders(304, -1);
                        return;
                    }
                    if (!weakETag && lastModified.equals(exchange.getRequestHeaders().getFirst("If-Modified-Since"))) {
                        headers.set("ETag", "\"added\"");
                        headers.set("Cache-Control", "no-cache");
                        exchange.sendResponseHeaders(304, -1);
                        return;
                    }
                }
                if (weakETag) {
                    headers.set("ETag", "W/\"v1\"");
                    headers.set("Cache-Control", "no-cache");
                } else {
                    headers.set("Last-Modified", lastModified);
                }
                byte @Unmodifiable [] body = (request == 1 ? "old" : "new").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            var repository = new CacheRepository(directory);
            assertEquals("old", runWithCache(new GetTask(url), repository));
            assertEquals("old", runWithCache(new GetTask(url), repository));
            var reloaded = new CacheRepository(directory);
            assertEquals(weakETag ? Map.of("if-none-match", "W/\"v1\"") : Map.of("if-modified-since", lastModified),
                    reloaded.snapshot(url).validators());
            assertEquals("new", runWithCache(new GetTask(url), reloaded));
            assertEquals(3, requests.get());
        } finally {
            server.stop(0);
        }
    }

    /// Evicts a previously fresh entry when a subsequent 200 response is no-store or lacks cacheability metadata.
    @ParameterizedTest
    @CsvSource({"true, false", "false, false", "true, true", "false, true"})
    void nonCacheableResponseEvictsExistingEntry(boolean noStore, boolean hashHit, @TempDir Path directory) throws Exception {
        var requests = new AtomicInteger();
        byte @Unmodifiable [] updated = "new".getBytes(StandardCharsets.UTF_8);
        String hash = DigestUtils.digestToString(CacheRepository.SHA1, updated);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                int request = requests.incrementAndGet();
                var headers = exchange.getResponseHeaders();
                byte @Unmodifiable [] body = request == 1 ? "old".getBytes(StandardCharsets.UTF_8) : updated;
                if (request == 1) {
                    headers.set("ETag", "\"old\"");
                    headers.set("Cache-Control", "max-age=3600");
                } else if (noStore) {
                    headers.set("ETag", "\"new\"");
                    headers.set("Cache-Control", "no-store");
                }
                if (hashHit && request == 2)
                    headers.set("X-BMCLAPI-Hash", hash);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            var repository = new CacheRepository(directory);
            assertEquals("old", runWithCache(new GetTask(url), repository));

            if (hashHit)
                repository.cacheFile(Files.write(directory.resolve("other"), updated), CacheRepository.SHA1, hash);
            var candidates = DownloadCandidates.of(new DownloadCandidate(url, null, 0, null, null));
            var check = new FileDownloadTask.IntegrityCheck("SHA-256", DigestUtils.digestToString("SHA-256", updated));
            Path destination = directory.resolve("destination");
            runWithCache(new FileDownloadTask(candidates, destination, check), repository);
            assertArrayEquals(updated, Files.readAllBytes(destination));

            var reloaded = new CacheRepository(directory);
            assertTrue(reloaded.snapshot(url).validators().isEmpty());
            assertEquals("new", runWithCache(new GetTask(url), reloaded));
            assertEquals(3, requests.get());
        } finally {
            server.stop(0);
        }
    }

    /// Handles legacy index entries that do not record Cache-Control or Expires headers.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "none         | false | true",
            "max-age=3600 | true  | true",
            "no-store     | false | false"
    })
    void legacyIndexWithoutCacheControlOn304(String policy, boolean fresh, boolean retained,
                                             @TempDir Path directory) throws Exception {
        var requests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                int request = requests.incrementAndGet();
                var headers = exchange.getResponseHeaders();
                if (request == 2 && "\"old\"".equals(exchange.getRequestHeaders().getFirst("If-None-Match"))) {
                    headers.set("ETag", "\"old\"");
                    if ("none".equals(policy))
                        headers.set("Expires", "Wed, 1 Jan 2099 00:00:00 GMT");
                    else
                        headers.set("Cache-Control", policy);
                    exchange.sendResponseHeaders(304, -1);
                    return;
                }
                headers.set("ETag", request == 1 ? "\"old\"" : "\"new\"");
                headers.set("Cache-Control", "no-cache");
                byte @Unmodifiable [] body = (request == 1 ? "old" : "new").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            var writer = new CacheRepository(directory);
            assertEquals("old", runWithCache(new GetTask(url), writer));

            Path indexFile = directory.resolve("cache/etag.json");
            JsonObject root = JsonParser.parseString(Files.readString(indexFile)).getAsJsonObject();
            for (JsonElement element : root.getAsJsonArray("eTag")) {
                JsonObject entry = element.getAsJsonObject();
                entry.remove("cacheControl");
                entry.remove("expiresHeader");
            }
            Files.writeString(indexFile, JsonUtils.GSON.toJson(root));

            var repository = new CacheRepository(directory);
            assertEquals("old", runWithCache(new GetTask(url), repository));

            var reloaded = new CacheRepository(directory);
            assertEquals(retained, !reloaded.snapshot(url).validators().isEmpty());
            assertEquals(fresh ? "old" : "new", runWithCache(new GetTask(url), reloaded));
            assertEquals(fresh ? 2 : 3, requests.get());
        } finally {
            server.stop(0);
        }
    }

    /// Query strings distinguish cache entries, and only a positive max-age permits reuse without validators.
    @Test
    void maxAgeWithoutValidators(@TempDir Path directory) throws Exception {
        var requests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                byte @Unmodifiable [] body = Integer.toString(requests.incrementAndGet()).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Cache-Control", exchange.getRequestURI().getQuery());
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var repository = new CacheRepository(directory);
            var fresh = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/?max-age=3600");
            var stale = fresh.resolve("/?max-age=0");
            assertEquals("1", runWithCache(new GetTask(fresh), repository));
            assertEquals("2", runWithCache(new GetTask(stale), repository));
            assertEquals("1", runWithCache(new GetTask(fresh), repository));
            assertEquals("3", runWithCache(new GetTask(stale), repository));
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
        server.createContext("/start", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Location", "/artifact");
                exchange.sendResponseHeaders(302, -1);
            }
        });
        server.createContext("/artifact", exchange -> {
            try (exchange) {
                int request = requests.incrementAndGet();
                exchange.getResponseHeaders().set("Cache-Control", request <= 2 ? "no-cache" : "max-age=3600");
                exchange.getResponseHeaders().set("ETag", "\"revision\"");
                if (request > 1) {
                    boolean conditional = "\"revision\"".equals(exchange.getRequestHeaders().getFirst("If-None-Match"));
                    exchange.sendResponseHeaders(conditional ? 304 : 400, -1);
                    return;
                }
                exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=ISO-8859-1");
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
            Path file = Objects.requireNonNull(runWithCache(new CacheFileTask(DownloadCandidates.of(url), sha1), reloaded));
            assertArrayEquals(bytes, Files.readAllBytes(file));
            assertEquals(1, requests.get());

            Path destination = directory.resolve("downloaded");
            runWithCache(new FileDownloadTask(DownloadCandidates.of(start), destination), reloaded);
            assertArrayEquals(bytes, Files.readAllBytes(destination));
            assertEquals(2, requests.get());
            assertEquals(text, runWithCache(new GetTask(start), new CacheRepository(directory)));
            assertEquals(text, runWithCache(new GetTask(url), reloaded));
            assertEquals(file, runWithCache(new CacheFileTask(url), reloaded));
            assertEquals(3, requests.get());
        } finally {
            server.stop(0);
        }
    }

    /// Text and file consumers share the original bytes and decode them only when needed.
    @ParameterizedTest
    @CsvSource({"true, charset=ISO-8859-1", "false, charset=ISO-8859-1", "true, 'x-charset=UTF-8; Charset=\"ISO-8859-1\"'"})
    void cachedTextPreservesOriginalFileBytes(boolean fresh, String parameters, @TempDir Path directory) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // The same bytes also form a valid UTF-8 sequence with a different meaning.
        byte @Unmodifiable [] bytes = {(byte) 0xc3, (byte) 0xa9};
        String text = new String(bytes, StandardCharsets.ISO_8859_1);
        server.createContext("/", exchange -> {
            try (exchange) {
                var headers = exchange.getResponseHeaders();
                headers.set("Content-Type", "text/plain; " + parameters);
                headers.set("Cache-Control", fresh ? "max-age=3600" : "no-cache");
                headers.set("ETag", "\"v1\"");
                if ("\"v1\"".equals(exchange.getRequestHeaders().getFirst("If-None-Match"))) {
                    exchange.sendResponseHeaders(304, -1);
                } else {
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            }
        });
        server.start();
        try {
            var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            var repository = new CacheRepository(directory);
            assertEquals(text, runWithCache(new GetTask(url), repository));
            repository.changeDirectory(directory);
            Path file = Objects.requireNonNull(runWithCache(new CacheFileTask(url), repository));
            assertArrayEquals(bytes, Files.readAllBytes(file));
            repository.changeDirectory(directory);
            assertEquals(text, runWithCache(new GetTask(url), repository));
        } finally {
            server.stop(0);
        }
    }

    /// A text cache hit must use the same replacement decoding as the initial download
    /// without rewriting the bytes available to file consumers.
    @Test
    void cachedMalformedUtf8(@TempDir Path directory) throws Exception {
        byte @Unmodifiable [] bytes = {'a', (byte) 0xc3, 'b'};
        var requests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                exchange.getResponseHeaders().set("Cache-Control", "max-age=3600");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            var repository = new CacheRepository(directory);
            String text = new String(bytes, StandardCharsets.UTF_8);
            assertEquals(text, runWithCache(new GetTask(url), repository));
            repository.changeDirectory(directory);
            assertEquals(text, runWithCache(new GetTask(url), repository));
            assertArrayEquals(bytes, Files.readAllBytes(Objects.requireNonNull(repository.getCachedResponse(url)).file()));
            assertEquals(1, requests.get());
        } finally {
            server.stop(0);
        }
    }

    /// A server-supplied SHA-1 must not override the caller's checksum, even for a cache hit.
    @Test
    void bmclapiCacheRespectsExpectedChecksum(@TempDir Path directory) throws Exception {
        CacheRepository repository = new CacheRepository(directory);
        Path stale = Files.writeString(directory.resolve("stale"), "old");
        String staleSha1 = DigestUtils.digestToString(CacheRepository.SHA1, stale);
        repository.cacheFile(stale, CacheRepository.SHA1, staleSha1);
        byte @Unmodifiable [] body = "new".getBytes(StandardCharsets.UTF_8);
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
            CacheRepository other = new CacheRepository(directory.resolve("other"));
            other.cacheFile(stale, CacheRepository.SHA1, staleSha1);
            Path cached = Objects.requireNonNull(runWithCache(new CacheFileTask(candidates, sha1), other));
            assertArrayEquals(body, Files.readAllBytes(cached));
        } finally {
            server.stop(0);
        }
    }

    /// Rejects mismatched URL cache entries both before the request and after a 304 response.
    @ParameterizedTest
    @CsvSource({"true, false", "false, false", "false, true"})
    void remoteCacheRespectsExpectedChecksum(boolean fresh, boolean noStore, @TempDir Path directory) throws Exception {
        CacheRepository repository = new CacheRepository(directory);
        AtomicInteger requests = new AtomicInteger();
        byte @Unmodifiable [] body = "new".getBytes(StandardCharsets.UTF_8);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                int request = requests.incrementAndGet();
                if (exchange.getRequestHeaders().containsKey("If-None-Match")) {
                    exchange.getResponseHeaders().set("ETag", "\"old\"");
                    exchange.getResponseHeaders().set("Cache-Control", "max-age=3600");
                    exchange.sendResponseHeaders(304, -1);
                    return;
                }
                byte @Unmodifiable [] bytes = request == 1 ? "old".getBytes(StandardCharsets.UTF_8) : body;
                exchange.getResponseHeaders().set("ETag", request == 1 ? "\"old\"" : "\"new\"");
                if (fresh || request > 1)
                    exchange.getResponseHeaders().set("Cache-Control", noStore ? "no-store" : "max-age=3600");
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
            int downloadRequests = fresh ? 2 : 3;
            assertEquals(downloadRequests, requests.get());
            var reloaded = new CacheRepository(directory);
            if (noStore)
                assertNull(reloaded.snapshot(url).hash());
            assertEquals("new", runWithCache(new GetTask(url), reloaded));
            assertEquals(downloadRequests + (noStore ? 1 : 0), requests.get());
        } finally {
            server.stop(0);
        }
    }

    /// Registered checks can reject a checksum-matched entry before it replaces the destination.
    @Test
    void rejectedLocalCachePreservesDestination(@TempDir Path directory) throws Exception {
        CacheRepository repository = new CacheRepository(directory);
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

    /// A failed cache write prevents publication of a cached path but leaves downloaded text usable.
    @Test
    void cacheWriteFailurePreservesTextButNotPath(@TempDir Path directory) throws Exception {
        CacheRepository repository = new CacheRepository(directory);
        Files.createFile(directory.resolve("cache"));
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = startFileServer(requests);
        try {
            WebURL url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            var candidates = DownloadCandidates.of(new DownloadCandidate(url, null, 0, null, null));
            assertEquals("x", runWithCache(new GetTask(candidates), repository));
            assertEquals(1, requests.get());

            var task = new CacheFileTask(candidates);
            DownloadException exception = assertThrows(DownloadException.class, () -> runWithCache(task, repository));
            assertInstanceOf(IOException.class, exception.getCause());
            assertThrows(IllegalStateException.class, task::resultNow);
            assertEquals(2, requests.get());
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

    /// A matching local candidate can be installed and cached without downloading it.
    @Test
    void installsLocalCandidate(@TempDir Path directory) throws Exception {
        var cache = new CacheRepository(directory);
        Path source = Files.writeString(directory.resolve("source"), "contents");
        Path destination = directory.resolve("destination");
        String hash = DigestUtils.digestToString(CacheRepository.SHA1, source);
        var task = new FileDownloadTask(DownloadCandidates.of("invalid URL"), destination,
                new FileDownloadTask.IntegrityCheck(CacheRepository.SHA1, hash));
        task.setCandidate(source);
        task.setCaching(true);

        runWithCache(task, cache);
        assertEquals("contents", Files.readString(destination));
        assertNotNull(cache.findCachedFile(CacheRepository.SHA1, hash));
    }

    /// A cache write failure must not trigger another download.
    @Test
    void remoteCacheFailureKeepsPublishedFile(@TempDir Path directory) throws Exception {
        CacheRepository repository = new CacheRepository(directory);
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
        CacheRepository repository = new CacheRepository(directory);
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

        CacheRepository repository = new CacheRepository(directory);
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
