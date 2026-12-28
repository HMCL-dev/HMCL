// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.download.DownloadCandidate;
import org.jackhuang.hmcl.download.DownloadCandidates;
import org.jackhuang.hmcl.util.CacheRepository;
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
            var repository = new CacheRepository();
            repository.changeDirectory(directory);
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
            var repository = new CacheRepository();
            repository.changeDirectory(directory);
            var candidates = DownloadCandidates.of(new DownloadCandidate(source, null, 1, null, null));
            String expected = changed ? "newend" : "oldend";
            assertEquals(expected, runWithCache(new GetTask(candidates), repository));
            assertEquals(2, redirects.get());
            assertEquals(changed ? 0 : 1, ranges.get());
            var target = source.resolve(changed ? "/other" : "/original");
            assertEquals(expected, Files.readString(repository.getCachedRemoteFile(target, true)));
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
            var repository = new CacheRepository();
            repository.changeDirectory(directory);
            var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            var candidates = DownloadCandidates.of(new DownloadCandidate(url, null, 1, null, null));
            assertEquals("abcdef", runWithCache(new GetTask(candidates), repository));
            assertEquals(2, requests.get());
            repository.changeDirectory(directory);
            assertThrows(IOException.class, () -> repository.getCachedRemoteFile(url, true));
            assertEquals(retained, !repository.injectConnection(url).isEmpty());
        } finally {
            server.stop(0);
        }
    }

    /// An unsolicited partial response or an error with a cached hash cannot complete a full download.
    @ParameterizedTest
    @ValueSource(ints = {206, 404, 503})
    void invalidResponseCannotPublishContent(int status, @TempDir Path directory) throws Exception {
        var repository = new CacheRepository();
        repository.changeDirectory(directory);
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
            assertThrows(IOException.class, () -> repository.getCachedRemoteFile(url, false));
        } finally {
            server.stop(0);
        }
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
            var repository = new CacheRepository();
            repository.changeDirectory(directory);
            assertEquals("old", runWithCache(new GetTask(url), repository));
            assertEquals("old", runWithCache(new GetTask(url), repository));
            var reloaded = new CacheRepository();
            reloaded.changeDirectory(directory);
            assertEquals(retained, !reloaded.injectConnection(url).isEmpty());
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
            var repository = new CacheRepository();
            repository.changeDirectory(directory);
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
        var repository = new CacheRepository();
        repository.changeDirectory(directory);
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
            assertEquals("target", Files.readString(repository.getCachedRemoteFile(target, true)));
            assertThrows(CacheRepository.CacheExpiredException.class, () -> repository.getCachedRemoteFile(source, true));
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
        var repository = new CacheRepository();
        repository.changeDirectory(directory);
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
            assertTrue(repository.injectConnection(target).isEmpty());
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
        var repository = new CacheRepository();
        repository.changeDirectory(directory);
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
            assertEquals("new", Files.readString(repository.getCachedRemoteFile(url, true)));
            repository.changeDirectory(directory);
            assertEquals("new", Files.readString(repository.getCachedRemoteFile(url, true)));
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
        var repository = new CacheRepository();
        repository.changeDirectory(directory);
        var headers = HttpHeaders.of(Map.of("ETag", List.of("\"v1\"")), (k, v) -> true);
        repository.cacheText(new UrlResponseInfo(200, url, headers), "old");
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
        try (var channel = FileChannel.open(directory.resolve("cache/etag.json"), StandardOpenOption.WRITE);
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
        assertEquals("old", Files.readString(repository.getCachedRemoteFile(url, false)));
    }

    /// An in-flight 304 must not overwrite a concurrent policy change or evict a new representation.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void lateRevalidationPreservesConcurrentUpdate(boolean sameTag, @TempDir Path directory) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        var repository = new CacheRepository();
        repository.changeDirectory(directory);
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
            assertEquals(Map.of("if-none-match", tag), repository.injectConnection(url));
            if (sameTag)
                assertThrows(CacheRepository.CacheExpiredException.class, () -> repository.getCachedRemoteFile(url, true));
            else
                assertEquals(body, Files.readString(repository.getCachedRemoteFile(url, true)));
        } finally {
            server.stop(0);
        }
    }

    /// A 304 with a different SHA-1 must use the identified file or retry unconditionally.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void revalidationChecksBmclapiHash(boolean cached, @TempDir Path directory) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        var repository = new CacheRepository();
        repository.changeDirectory(directory);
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
            assertEquals(cached ? 1 : 2, requests.get());
            repository.changeDirectory(directory);
            assertTrue(repository.injectConnection(url).isEmpty());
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
            var repository = new CacheRepository();
            repository.changeDirectory(directory);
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
            var repository = new CacheRepository();
            repository.changeDirectory(directory);
            assertEquals("old", runWithCache(new GetTask(url), repository));
            assertEquals("old", runWithCache(new GetTask(url), repository));
            var reloaded = new CacheRepository();
            reloaded.changeDirectory(directory);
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
            var repository = new CacheRepository();
            repository.changeDirectory(directory);
            assertEquals("old", runWithCache(new GetTask(url), repository));
            assertEquals("old", runWithCache(new GetTask(url), repository));
            var reloaded = new CacheRepository();
            reloaded.changeDirectory(directory);
            assertEquals(weakETag ? Map.of("if-none-match", "W/\"v1\"") : Map.of("if-modified-since", lastModified),
                    reloaded.injectConnection(url));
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
            var repository = new CacheRepository();
            repository.changeDirectory(directory);
            assertEquals("old", runWithCache(new GetTask(url), repository));

            if (hashHit)
                repository.cacheFile(Files.write(directory.resolve("other"), updated), CacheRepository.SHA1, hash);
            var candidates = DownloadCandidates.of(new DownloadCandidate(url, null, 0, null, null));
            var check = new FileDownloadTask.IntegrityCheck("SHA-256", DigestUtils.digestToString("SHA-256", updated));
            Path destination = directory.resolve("destination");
            runWithCache(new FileDownloadTask(candidates, destination, check), repository);
            assertArrayEquals(updated, Files.readAllBytes(destination));

            var reloaded = new CacheRepository();
            reloaded.changeDirectory(directory);
            assertTrue(reloaded.injectConnection(url).isEmpty());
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
            var writer = new CacheRepository();
            writer.changeDirectory(directory);
            assertEquals("old", runWithCache(new GetTask(url), writer));

            Path indexFile = directory.resolve("cache/etag.json");
            JsonObject root = JsonParser.parseString(Files.readString(indexFile)).getAsJsonObject();
            for (JsonElement element : root.getAsJsonArray("eTag")) {
                JsonObject entry = element.getAsJsonObject();
                entry.remove("cacheControl");
                entry.remove("expiresHeader");
            }
            Files.writeString(indexFile, JsonUtils.GSON.toJson(root));

            var repository = new CacheRepository();
            repository.changeDirectory(directory);
            assertEquals("old", runWithCache(new GetTask(url), repository));

            var reloaded = new CacheRepository();
            reloaded.changeDirectory(directory);
            assertEquals(retained, !reloaded.injectConnection(url).isEmpty());
            assertEquals(fresh ? "old" : "new", runWithCache(new GetTask(url), reloaded));
            assertEquals(fresh ? 2 : 3, requests.get());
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

    /// Checks HTTP decoding, verified file publication, and reuse of both cache representations.
    @Test
    void streamedAndCachedResults(@TempDir Path directory) throws Exception {
        CacheRepository repository = new CacheRepository();
        repository.changeDirectory(directory);
        String text = "caf\u00e9";
        byte[] bytes = text.getBytes(StandardCharsets.ISO_8859_1);
        String sha1 = DigestUtils.digestToString(CacheRepository.SHA1, bytes);
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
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
            assertEquals(text, runWithCache(new GetTask(url), repository));
            assertEquals(text, runWithCache(new GetTask(url), repository));
            assertEquals(1, requests.get());

            DownloadCandidates candidates = DownloadCandidates.of(url);
            Path streamedFile = Objects.requireNonNull(runWithCache(new CacheFileTask(candidates, sha1), repository));
            assertArrayEquals(bytes, Files.readAllBytes(streamedFile));
            assertEquals(streamedFile, runWithCache(new CacheFileTask(candidates, sha1), repository));
            Path destination = directory.resolve("downloaded");
            var download = new FileDownloadTask(candidates, destination, new FileDownloadTask.IntegrityCheck(CacheRepository.SHA1, sha1));
            download.setCaching(true);
            runWithCache(download, repository);
            assertArrayEquals(bytes, Files.readAllBytes(destination));
            assertEquals(2, requests.get());
        } finally {
            server.stop(0);
        }
    }

    /// Raw files and UTF-8 copies of non-UTF-8 text must not satisfy each other's requests.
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
            var repository = new CacheRepository();
            repository.changeDirectory(directory);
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
            var repository = new CacheRepository();
            repository.changeDirectory(directory);
            String text = new String(bytes, StandardCharsets.UTF_8);
            assertEquals(text, runWithCache(new GetTask(url), repository));
            repository.changeDirectory(directory);
            assertEquals(text, runWithCache(new GetTask(url), repository));
            assertArrayEquals(bytes, Files.readAllBytes(repository.getCachedRemoteFile(url, true)));
            assertEquals(1, requests.get());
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
                if (exchange.getRequestHeaders().containsKey("If-None-Match")) {
                    exchange.getResponseHeaders().set("Cache-Control", "max-age=3600");
                    exchange.sendResponseHeaders(304, -1);
                    return;
                }
                byte[] bytes = request == 1 ? "old".getBytes(StandardCharsets.UTF_8) : body;
                exchange.getResponseHeaders().set("ETag", request == 1 ? "\"old\"" : "\"new\"");
                if (fresh)
                    exchange.getResponseHeaders().set("Cache-Control", "max-age=3600");
                else if (request > 1)
                    exchange.getResponseHeaders().set("Cache-Control", "no-store");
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
            assertEquals(fresh ? 2 : 3, requests.get());
            var reloaded = new CacheRepository();
            reloaded.changeDirectory(directory);
            if (!fresh)
                assertTrue(reloaded.injectConnection(url).isEmpty());
            assertEquals("new", runWithCache(new GetTask(url), reloaded));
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
            throw new IOException("Rejected cached contents");
        });

        assertThrows(DownloadException.class, () -> runWithCache(task, repository));
        assertEquals(List.of(cached), checked);
        assertEquals("previous", Files.readString(destination));
    }

    /// A decoded result must remain unpublished if caching fails during completion.
    @Test
    void failedFinishDoesNotPublishResult(@TempDir Path directory) throws IOException {
        CacheRepository repository = new CacheRepository();
        repository.changeDirectory(directory);
        // Fail the body write after decoding, before publishing the result.
        Files.createFile(repository.getCacheDirectory());
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = startFileServer(requests);
        try {
            WebURL url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            var task = new GetTask(DownloadCandidates.of(new DownloadCandidate(url, null, 0, null, null)));
            DownloadException exception = assertThrows(DownloadException.class, () -> runWithCache(task, repository));
            assertInstanceOf(IOException.class, exception.getCause());
            assertThrows(IllegalStateException.class, task::resultNow);
            assertEquals(1, requests.get());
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

    /// A cache write failure after publication must not trigger another download.
    @Test
    void remoteCacheFailureKeepsPublishedFile(@TempDir Path directory) throws Exception {
        CacheRepository repository = new CacheRepository();
        repository.changeDirectory(directory);
        // Block creation of the cache directory without affecting the destination.
        Files.createFile(repository.getCacheDirectory());
        Path destination = Files.writeString(directory.resolve("destination"), "previous");
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = startFileServer(requests);
        try {
            WebURL url = WebURL.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            var candidate = new DownloadCandidate(url, null, 1, null, null);
            runWithCache(new FileDownloadTask(DownloadCandidates.of(candidate), destination), repository);
            assertEquals("x", Files.readString(destination));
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
