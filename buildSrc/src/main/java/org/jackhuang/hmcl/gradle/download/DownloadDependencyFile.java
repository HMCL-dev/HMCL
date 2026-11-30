// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.gradle.download;

import com.ibm.icu.util.TimeZone;
import org.gradle.api.DefaultTask;
import org.gradle.api.file.RegularFile;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.CacheableTask;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.TaskAction;
import org.jetbrains.annotations.NotNullByDefault;

import java.io.File;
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
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.List;

/// Produces a verified dependency file in the project build directory, reusing downloads across builds.
@NotNullByDefault
@CacheableTask
public abstract class DownloadDependencyFile extends DefaultTask {
    /// Whether this build must use an existing verified file without network access.
    private final boolean offline = getProject().getGradle().getStartParameter().isOffline();

    /// The download cache entry shared by builds using the same Gradle user home.
    private final Provider<File> cacheFile;

    /// The project-local file that Gradle can restore from its build cache.
    private final Provider<RegularFile> outputFile;

    /// Locates the shared download and the project-local output for this task.
    public DownloadDependencyFile() {
        Path cacheDirectory = getProject().getGradle().getGradleUserHomeDir().toPath().resolve("hmcl/dependencies");
        cacheFile = getCachePath().map(name -> {
            Path relative = Path.of(name).normalize();
            if (name.isBlank() || relative.getRoot() != null || relative.toString().isEmpty() || relative.startsWith("..")) {
                throw new IllegalArgumentException("Expected a file path relative to the dependency cache: " + name);
            }
            return cacheDirectory.resolve(relative).toFile();
        });
        String outputDirectory = "downloads/" + getName() + "/";
        RegularFileProperty localFile = getProject().getObjects().fileProperty();
        localFile.set(getProject().getLayout().getBuildDirectory().file(cacheFile.map(file -> outputDirectory + file.getName())));
        localFile.disallowChanges();
        outputFile = localFile;
    }

    /// Returns the expected hexadecimal SHA-256 digest of the file.
    @Input
    public abstract Property<String> getSha256();

    /// Returns the source URLs in the order they should be tried.
    @Internal("The SHA-256 digest determines the contents regardless of the mirror")
    public abstract ListProperty<String> getUrls();

    /// Sets both sources in fallback order, preferring the mainland China URL for JVM time zones
    /// associated with region CN. Identical URLs are tried only once.
    public void setRegionalUrls(String globalUrl, String mainlandChinaUrl) {
        getUrls().set(getProject().getProviders().provider(() -> {
            if (globalUrl.equals(mainlandChinaUrl)) {
                return List.of(globalUrl);
            }
            boolean inMainlandChina = TimeZone.getAvailableIDs(TimeZone.SystemTimeZoneType.ANY, "CN", null)
                    .contains(ZoneId.systemDefault().getId());
            return inMainlandChina ? List.of(mainlandChinaUrl, globalUrl) : List.of(globalUrl, mainlandChinaUrl);
        }));
    }

    /// Returns the required path relative to the dependency cache. Each path should identify one immutable file.
    @Input
    public abstract Property<String> getCachePath();

    /// Returns the project-local dependency file consumed by downstream tasks.
    @OutputFile
    public Provider<RegularFile> getOutputFile() {
        return outputFile;
    }

    /// Publishes a verified copy from the shared cache or downloads it and populates both locations.
    @TaskAction
    public void download() throws IOException {
        Path output = getOutputFile().get().getAsFile().toPath().toAbsolutePath();
        String expected = getSha256().get();
        if (!expected.matches("[0-9a-fA-F]{64}")) {
            throw new IllegalArgumentException("Expected a 64-digit hexadecimal SHA-256 digest: " + expected);
        }
        Path cache = cacheFile.get().toPath();
        Files.createDirectories(output.getParent());
        Path temporary = Files.createTempFile(output.getParent(), ".download-", ".tmp");
        try {
            boolean cached = Files.isRegularFile(cache);
            if (cached) {
                Files.copy(cache, temporary, StandardCopyOption.REPLACE_EXISTING);
            }
            if (!cached || !expected.equalsIgnoreCase(sha256(temporary))) {
                if (offline) {
                    throw new IOException("Cannot download in offline mode: " + cache
                            + (cached ? " has an incorrect SHA-256 digest" : " is missing"));
                }
                downloadFromMirrors(temporary, expected);
                storeInCache(temporary, cache, expected);
            }
            Files.move(temporary, output, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /// Publishes verified bytes atomically when multiple builds share the same download cache.
    private static void storeInCache(Path verified, Path cache, String expected) throws IOException {
        Files.createDirectories(cache.getParent());
        Path temporary = Files.createTempFile(cache.getParent(), ".download-", ".tmp");
        try {
            Files.copy(verified, temporary, StandardCopyOption.REPLACE_EXISTING);
            try {
                Files.move(temporary, cache, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                // Another build may already have published the file and opened it on Windows.
                if (!Files.isRegularFile(cache) || !expected.equalsIgnoreCase(sha256(cache))) {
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
