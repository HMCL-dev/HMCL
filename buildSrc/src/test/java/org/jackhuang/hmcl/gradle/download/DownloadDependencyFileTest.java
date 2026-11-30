// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.gradle.download;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.gradle.testfixtures.ProjectBuilder;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Unmodifiable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/// Checks mirror fallback and sharing a verified download between builds.
@NotNullByDefault
final class DownloadDependencyFileTest {
    /// SHA-256 of the fixture payload `abc`.
    private static final String ABC_SHA256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";

    /// Cache entry shared by projects using the fixture dependency.
    private static final String CACHE_PATH = "example/1.0/file.bin";

    /// Creates a new project sharing the given Gradle user home.
    private static DownloadDependencyFile createTask(Path gradleUserHome, String sha256, List<String> urls, boolean offline) {
        var project = ProjectBuilder.builder().withGradleUserHomeDir(gradleUserHome.toFile()).build();
        project.getGradle().getStartParameter().setOffline(offline);
        var task = project.getTasks().register("downloadDependencyFile", DownloadDependencyFile.class).get();
        task.getCachePath().set(CACHE_PATH);
        task.getSha256().set(sha256);
        task.getUrls().set(urls);
        return task;
    }

    /// Sends a fixed body with the selected HTTP status.
    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte @Unmodifiable [] bytes = body.getBytes(StandardCharsets.UTF_8);
        try {
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        } finally {
            exchange.close();
        }
    }

    /// Falls through failed and corrupt responses, then reuses the verified file without another request.
    @Test
    void fallsBackAndReusesCache(@TempDir Path directory) throws IOException {
        var requests = new CopyOnWriteArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            requests.add(path);
            switch (path) {
                case "/unavailable" -> respond(exchange, 503, "unavailable");
                case "/corrupt" -> respond(exchange, 200, "wrong bytes");
                case "/mirror" -> respond(exchange, 200, "abc");
                default -> respond(exchange, 404, "not found");
            }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            @Unmodifiable List<String> urls = List.of(base + "/unavailable", base + "/corrupt", base + "/mirror");
            var first = createTask(directory, ABC_SHA256, urls, false);
            Path file = directory.resolve("hmcl/dependencies").resolve(CACHE_PATH);
            assertEquals(file, first.getOutputFile().get().getAsFile().toPath());
            first.download();
            assertEquals("abc", Files.readString(file));
            @Unmodifiable List<String> otherSources = List.of(base + "/other-mirror");
            var second = createTask(directory, ABC_SHA256.toUpperCase(Locale.ROOT), otherSources, false);
            assertEquals(file, second.getOutputFile().get().getAsFile().toPath());
            second.download();
            createTask(directory, ABC_SHA256, otherSources, true).download();
            assertEquals(List.of("/unavailable", "/corrupt", "/mirror"), requests);
        } finally {
            server.stop(0);
        }
    }

    /// Requires an explicit path before a verified file can be resolved.
    @Test
    void requiresCachePath(@TempDir Path directory) {
        var task = createTask(directory, ABC_SHA256, List.of(), true);
        task.getCachePath().unset();
        assertFalse(task.getOutputFile().isPresent());
        assertThrows(RuntimeException.class, task::download);
    }

    /// Rejects a malformed expected SHA-256 before attempting a download.
    @ParameterizedTest
    @ValueSource(strings = {"", "../other-file", "abc", "za7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"})
    void rejectsInvalidDigests(String digest, @TempDir Path directory) {
        var task = createTask(directory, digest, List.of(), true);
        assertThrows(IllegalArgumentException.class, task::download);
    }

    /// A digest-addressed file cannot satisfy a missing named cache entry in offline mode.
    @Test
    void ignoresLegacyDigestEntry(@TempDir Path directory) throws IOException {
        Path cache = directory.resolve("hmcl/dependencies");
        Path source = cache.resolve("sha256").resolve(ABC_SHA256);
        Files.createDirectories(source.getParent());
        Files.writeString(source, "abc");

        var task = createTask(directory, ABC_SHA256, List.of(), true);
        assertThrows(IOException.class, task::download);
        assertFalse(Files.exists(cache.resolve(CACHE_PATH)));
    }

    /// Rejects blank paths and paths that would escape the shared cache.
    @Test
    void rejectsInvalidCustomCachePaths(@TempDir Path directory) {
        for (String path : List.of(" ", "../escape", directory.resolve("absolute").toAbsolutePath().toString())) {
            var task = createTask(directory, ABC_SHA256, List.of(), true);
            task.getCachePath().set(path);
            assertInvalidOutputPath(task);
        }
    }

    /// Checks the validation failure independently of Gradle's provider exception wrapping.
    private static void assertInvalidOutputPath(DownloadDependencyFile task) {
        Throwable cause = assertThrows(RuntimeException.class, () -> task.getOutputFile().get());
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        assertInstanceOf(IllegalArgumentException.class, cause);
    }

    /// Refuses missing or corrupted offline entries without contacting an available source.
    @Test
    void rejectsUnusableOfflineCache(@TempDir Path directory) throws IOException {
        var requests = new CopyOnWriteArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.add(exchange.getRequestURI().getPath());
            respond(exchange, 200, "abc");
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/fixture.bin";
            var task = createTask(directory, ABC_SHA256, List.of(url), true);
            Path file = task.getOutputFile().get().getAsFile().toPath();
            assertThrows(IOException.class, task::download);
            Files.createDirectories(file.getParent());
            Files.writeString(file, "damaged");
            assertThrows(IOException.class, task::download);
            assertTrue(requests.isEmpty());
        } finally {
            server.stop(0);
        }
    }
}
