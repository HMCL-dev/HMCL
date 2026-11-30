// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.gradle.download;

import org.gradle.api.DefaultTask;
import org.gradle.api.file.RegularFile;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.TaskAction;
import org.gradle.api.tasks.UntrackedTask;
import org.jetbrains.annotations.NotNullByDefault;

import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/// Downloads a build dependency from ordered HTTP(S) sources into a shared cache and verifies its SHA-256.
@NotNullByDefault
@UntrackedTask(because = "Verifies the existing output on every invocation")
public abstract class DownloadDependencyFile extends DefaultTask {
    /// Whether this build must use an existing verified file without network access.
    private final boolean offline = getProject().getGradle().getStartParameter().isOffline();

    /// The verified file shared by builds using the same Gradle user home.
    private final Provider<RegularFile> outputFile;

    /// Locates cached dependencies under the current Gradle user home.
    public DownloadDependencyFile() {
        Path cacheDirectory = getProject().getGradle().getGradleUserHomeDir().toPath().resolve("hmcl/dependencies");
        RegularFileProperty cachedFile = getProject().getObjects().fileProperty();
        cachedFile.fileProvider(getCachePath().map(name -> {
            Path relative = Path.of(name).normalize();
            if (name.isBlank() || relative.getRoot() != null || relative.toString().isEmpty() || relative.startsWith("..")) {
                throw new IllegalArgumentException("Expected a file path relative to the dependency cache: " + name);
            }
            return cacheDirectory.resolve(relative).toFile();
        }));
        cachedFile.disallowChanges();
        outputFile = cachedFile;
    }

    /// Returns the expected hexadecimal SHA-256 digest of the file.
    @Input
    public abstract Property<String> getSha256();

    /// Returns the source URLs in the order they should be tried.
    @Input
    public abstract ListProperty<String> getUrls();

    /// Returns the required path relative to the dependency cache. Each path should identify one immutable file.
    @Input
    public abstract Property<String> getCachePath();

    /// Returns the cache entry consumed by downstream tasks.
    @OutputFile
    public Provider<RegularFile> getOutputFile() {
        return outputFile;
    }

    /// Reuses a verified cache entry or downloads and atomically publishes a verified copy.
    @TaskAction
    public void download() throws IOException {
        Path output = getOutputFile().get().getAsFile().toPath().toAbsolutePath();
        String expected = getSha256().get();
        if (!expected.matches("[0-9a-fA-F]{64}")) {
            throw new IllegalArgumentException("Expected a 64-digit hexadecimal SHA-256 digest: " + expected);
        }
        boolean cached = Files.isRegularFile(output);
        if (cached && expected.equalsIgnoreCase(sha256(output))) {
            return;
        }

        if (offline) {
            throw new IOException("Cannot download in offline mode: " + output
                    + (cached ? " has an incorrect SHA-256 digest" : " is missing"));
        }

        Files.createDirectories(output.getParent());
        Path temporary = Files.createTempFile(output.getParent(), ".download-", ".tmp");
        try {
            downloadFromMirrors(temporary, expected);

            try {
                Files.move(temporary, output, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                // Another build may already have published the file and opened it on Windows.
                if (!Files.isRegularFile(output) || !expected.equalsIgnoreCase(sha256(output))) {
                    throw e;
                }
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /// Downloads the first response that matches the expected digest.
    private void downloadFromMirrors(Path temporary, String expected) throws IOException {
        IOException failures = new IOException("Failed to download " + getOutputFile().get().getAsFile());
        for (String url : getUrls().get()) {
            try {
                fetch(url, temporary);
                String actual = sha256(temporary);
                if (!expected.equalsIgnoreCase(actual)) {
                    throw new IOException("Expected SHA-256 " + expected + ", got " + actual);
                }
                return;
            } catch (IOException e) {
                getLogger().warn("Failed to download from {}: {}", url, e.getMessage());
                failures.addSuppressed(new IOException(url, e));
            }
        }
        throw failures;
    }

    /// Downloads an HTTP asset with finite connection and read timeouts.
    private static void fetch(String url, Path temporary) throws IOException {
        if (!(new URL(url).openConnection() instanceof HttpURLConnection connection)) {
            throw new IOException("Expected an HTTP or HTTPS download URL");
        }
        connection.setConnectTimeout(10_000);
        connection.setReadTimeout(15_000);
        try {
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                throw new IOException("HTTP " + status);
            }
            try (var input = connection.getInputStream(); var output = Files.newOutputStream(temporary)) {
                input.transferTo(output);
            }
        } finally {
            connection.disconnect();
        }
    }

    /// Returns the lowercase hexadecimal SHA-256 digest of a file.
    private static String sha256(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var input = new DigestInputStream(Files.newInputStream(file), digest)) {
                input.transferTo(OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }
}
