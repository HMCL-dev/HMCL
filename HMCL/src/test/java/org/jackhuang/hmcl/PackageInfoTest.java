// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl;

import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.*;

/// Unit tests for [PackageInfo] schema validation and update policies.
@NotNullByDefault
public final class PackageInfoTest {

    /// Writes a minimal managed package descriptor to the given installation data directory.
    private static Path writePackageInfo(Path home) throws IOException {
        Path config = Files.createDirectories(home.resolve("config"));
        return Files.writeString(config.resolve("package-info.json"), """
                { "$schema": "https://schemas.glavo.site/hmcl/package-info/1.0.0", "format": "deb" }
                """);
    }

    /// Checks the real target independently of the updater's directory and any previous lookup.
    @Test
    public void loadForJarFollowsTargetLinks() throws IOException {
        try (var fs = Jimfs.newFileSystem(Configuration.unix())) {
            Path install = Files.createDirectory(fs.getPath("/install"));
            Path target = Files.createFile(install.resolve("HMCL.jar"));
            Path temp = Files.createDirectory(fs.getPath("/temp"));
            Path updater = Files.createFile(temp.resolve("update.jar"));
            Path link = Files.createSymbolicLink(temp.resolve("HMCL.jar"), target);

            Path updaterInfo = writePackageInfo(temp.resolve(".hmcl"));
            assertEquals("deb", Objects.requireNonNull(PackageInfo.loadForJar(updater)).format());
            assertNull(PackageInfo.loadForJar(link));

            Files.delete(updaterInfo);
            Path file = writePackageInfo(install.resolve(".hmcl"));
            assertNull(PackageInfo.loadForJar(updater));
            assertEquals("deb", Objects.requireNonNull(PackageInfo.loadForJar(link)).format());
            Files.writeString(file, "{}");
            assertTrue(Objects.requireNonNull(PackageInfo.loadForJar(link)).isFallback());
        }
    }

    /// Checks that invalid directory overrides select the fallback while an explicit file still takes precedence.
    @Test
    public void invalidInstallDataHomeUsesConservativePolicy(@TempDir Path directory) throws IOException {
        Path jar = directory.resolve("HMCL.jar");
        @Nullable Path invalidHome = Metadata.resolveInstallDataHome(jar, "invalid\0path");
        assertNull(invalidHome);
        PackageInfo fallback = Objects.requireNonNull(PackageInfo.load(invalidHome, null));
        assertTrue(fallback.isFallback());
        assertFalse(fallback.update().check());

        Path home = directory.resolve("custom");
        Path file = writePackageInfo(home);
        assertEquals(home, Metadata.resolveInstallDataHome(jar, home.toString()));
        assertEquals("deb", Objects.requireNonNull(PackageInfo.load(invalidHome, file.toString())).format());
        String missingFile = directory.resolve("missing.json").toString();
        assertTrue(Objects.requireNonNull(PackageInfo.load(home, missingFile)).isFallback());
    }

    /// Verifies parsing of an official Debian package descriptor using manual external downloads.
    @Test
    public void parseOfficialDebManualPolicy() {
        String json = """
                {
                  "$schema": "https://schemas.glavo.site/hmcl/package-info/1.0.0",
                  "format": "deb",
                  "packageName": "hmcl",
                  "packageVersion": "3.7.0",
                  "distributor": "HMCL",
                  "update": {
                    "mode": "manual",
                    "channelLocked": true,
                    "downloadUrl": "https://hmcl.huangyuhui.net/download/"
                  }
                }
                """;

        PackageInfo info = PackageInfo.parse(JsonParser.parseString(json).getAsJsonObject());
        assertFalse(info.isFallback());
        assertEquals("deb", info.format());
        assertEquals("hmcl", info.packageName());
        assertEquals("3.7.0", info.packageVersion());
        assertEquals("HMCL", info.distributor());
        assertTrue(info.update().channelLocked());
        assertEquals(PackageInfo.UpdateMode.MANUAL, info.update().mode());
        assertTrue(info.update().check());
        assertTrue(info.update().autoPrompt());
        assertEquals("https://hmcl.huangyuhui.net/download/", info.update().downloadUrl());
        assertEquals("https://hmcl.huangyuhui.net/download/", info.update().resolveDownloadUrl());
        assertNull(info.update().command());
        assertEquals(
                "deb (package=hmcl, version=3.7.0, distributor=HMCL, channelLocked=true, update=manual)",
                info.toLogSummary()
        );
    }

    /// Verifies that omitting optional fields defaults to a locked-channel, package-manager-managed policy.
    @Test
    public void parseMinimalManagedDefaults() {
        String json = """
                {
                  "$schema": "https://schemas.glavo.site/hmcl/package-info/1.0",
                  "format": "pacman",
                  "unknownFutureField": { "nested": true }
                }
                """;

        PackageInfo info = PackageInfo.parse(JsonParser.parseString(json).getAsJsonObject());
        assertFalse(info.isFallback());
        assertEquals("pacman", info.format());
        assertNull(info.packageName());
        assertNull(info.packageVersion());
        assertNull(info.distributor());
        assertTrue(info.update().channelLocked());
        assertEquals(PackageInfo.UpdateMode.MANAGED, info.update().mode());
        assertFalse(info.update().check());
        assertFalse(info.update().autoPrompt());
        assertEquals(Metadata.DOWNLOAD_URL, info.update().resolveDownloadUrl());
    }

    /// Verifies that only the nested update policy can unlock the build's update channel.
    @Test
    public void ignoresTopLevelChannelLock() {
        String json = """
                {
                  "$schema": "https://schemas.glavo.site/hmcl/package-info/1.0.0",
                  "format": "deb",
                  "channelLocked": false,
                  "update": { "mode": "manual" }
                }
                """;

        PackageInfo info = PackageInfo.parse(JsonParser.parseString(json).getAsJsonObject());
        assertTrue(info.update().channelLocked());
    }

    /// Verifies that forward-compatible newer minor schema versions remain readable and preserve passive check settings.
    @Test
    public void parseNewerMinorSchemaAndManagedOptions() {
        String json = """
                {
                  "$schema": "https://schemas.glavo.site/hmcl/package-info/1.2.0",
                  "format": "scoop",
                  "packageName": "hmcl",
                  "distributor": "Scoop",
                  "update": {
                    "mode": "managed",
                    "check": true,
                    "channelLocked": false,
                    "command": "scoop update hmcl"
                  }
                }
                """;

        PackageInfo info = PackageInfo.parse(JsonParser.parseString(json).getAsJsonObject());
        assertEquals("scoop", info.format());
        assertFalse(info.update().channelLocked());
        assertEquals(PackageInfo.UpdateMode.MANAGED, info.update().mode());
        assertTrue(info.update().check());
        assertFalse(info.update().autoPrompt());
        assertEquals("scoop update hmcl", info.update().command());
    }

    /// Verifies that `disabled` update mode forces `check` and `autoPrompt` off even when set in JSON.
    @Test
    public void disabledModeForcesChecksAndPromptsOff() {
        String json = """
                {
                  "$schema": "https://schemas.glavo.site/hmcl/package-info/1.0.0",
                  "format": "custom",
                  "update": {
                    "mode": "disabled",
                    "check": true,
                    "autoPrompt": true
                  }
                }
                """;

        PackageInfo info = PackageInfo.parse(JsonParser.parseString(json).getAsJsonObject());
        assertEquals(PackageInfo.UpdateMode.DISABLED, info.update().mode());
        assertFalse(info.update().check());
        assertFalse(info.update().autoPrompt());
    }

    /// Verifies rejection of incompatible schemas, non-HTTP(S) download URLs, multiline commands, and invalid types.
    @Test
    public void rejectsInvalidSchemasAndUnsafeFields() {
        String @Unmodifiable [] invalidPayloads = {
                """
                { "format": "deb" }
                """,
                """
                {
                  "$schema": "https://schemas.glavo.site/hmcl/launcher-settings/1.0.0",
                  "format": "deb"
                }
                """,
                """
                {
                  "$schema": "https://schemas.glavo.site/hmcl/package-info/2.0.0",
                  "format": "deb"
                }
                """,
                """
                {
                  "$schema": "https://schemas.glavo.site/hmcl/package-info/1.0.0",
                  "format": "   "
                }
                """,
                """
                {
                  "$schema": "https://schemas.glavo.site/hmcl/package-info/1.0.0",
                  "format": "unknown"
                }
                """,
                """
                {
                  "$schema": "https://schemas.glavo.site/hmcl/package-info/1.0.0",
                  "format": "deb",
                  "update": { "channelLocked": "true" }
                }
                """,
                """
                {
                  "$schema": "https://schemas.glavo.site/hmcl/package-info/1.0.0",
                  "format": "deb",
                  "update": {
                    "mode": "disabled",
                    "check": "true"
                  }
                }
                """,
                """
                {
                  "$schema": "https://schemas.glavo.site/hmcl/package-info/1.0.0",
                  "format": "deb",
                  "update": {
                    "mode": "disabled",
                    "autoPrompt": 1
                  }
                }
                """,
                """
                {
                  "$schema": "https://schemas.glavo.site/hmcl/package-info/1.0.0",
                  "format": "deb",
                  "update": {
                    "mode": "managed",
                    "autoPrompt": "true"
                  }
                }
                """,
                """
                {
                  "$schema": "https://schemas.glavo.site/hmcl/package-info/1.0.0",
                  "format": "deb",
                  "update": {
                    "mode": "manual",
                    "downloadUrl": "https://example.com/download\\nfoo"
                  }
                }
                """,
                """
                {
                  "$schema": "https://schemas.glavo.site/hmcl/package-info/1.0.0",
                  "format": "deb",
                  "update": {
                    "mode": "manual",
                    "downloadUrl": "file:///etc/passwd"
                  }
                }
                """,
                """
                {
                  "$schema": "https://schemas.glavo.site/hmcl/package-info/1.0.0",
                  "format": "deb",
                  "update": {
                    "mode": "managed",
                    "command": "apt update\\nrm -rf /"
                  }
                }
                """
        };

        for (String payload : invalidPayloads) {
            assertThrows(
                    JsonParseException.class,
                    () -> PackageInfo.parse(JsonParser.parseString(payload).getAsJsonObject()),
                    payload
            );
        }
    }

    /// Verifies that uppercase hosts and default ports in `downloadUrl` are canonicalized.
    @Test
    public void normalizesDownloadUrl() {
        String json = """
                {
                  "$schema": "https://schemas.glavo.site/hmcl/package-info/1.0.0",
                  "format": "deb",
                  "update": {
                    "mode": "manual",
                    "downloadUrl": "HTTPS://EXAMPLE.COM:443/download/"
                  }
                }
                """;

        PackageInfo info = PackageInfo.parse(JsonParser.parseString(json).getAsJsonObject());
        assertEquals("https://example.com/download/", info.update().downloadUrl());
        assertEquals("https://example.com/download/", info.update().resolveDownloadUrl());
    }
}
