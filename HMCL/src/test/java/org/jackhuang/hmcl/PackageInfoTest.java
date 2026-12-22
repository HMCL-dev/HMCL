// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl;

import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/// Unit tests for [PackageInfo] schema validation, update policy defaults, lookup precedence, and fallbacks.
@NotNullByDefault
public final class PackageInfoTest {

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

    /// Verifies the configured directory or local fallback when running from a classes directory.
    @Test
    public void installDataHome() {
        @Nullable String override = System.getProperty("hmcl.install.data.home", System.getenv("HMCL_INSTALL_DATA_HOME"));
        if (override == null || override.isBlank()) {
            assertEquals(Metadata.HMCL_LOCAL_HOME, Metadata.HMCL_INSTALL_DATA_HOME);
        } else {
            assertEquals(Path.of(override).toAbsolutePath().normalize(), Metadata.HMCL_INSTALL_DATA_HOME);
        }
    }

    /// Verifies lookup precedence (system property > environment variable > `<jarDir>/.hmcl/config/package-info.json`) and standalone absence.
    @Test
    public void loadPrecedenceAndStandaloneAbsence(@TempDir Path tempDir) throws IOException {
        Path jarDir = Files.createDirectories(tempDir.resolve("app"));
        Path installDataHome = jarDir.resolve(".hmcl");

        // No .hmcl/config/package-info.json and no overrides -> standalone build (null).
        assertNull(PackageInfo.load(null, null, installDataHome));
        assertNull(PackageInfo.load("   ", "", installDataHome));
        assertTrue(Files.notExists(installDataHome));

        // A file directly in jarDir (outside .hmcl/config/) is not auto-discovered.
        Files.writeString(jarDir.resolve(PackageInfo.FILE_NAME), minimalJson("ignored"));
        assertNull(PackageInfo.load(null, null, installDataHome));

        // <jarDir>/.hmcl/config/package-info.json is discovered automatically.
        Path adjacentFile = jarDir.resolve(PackageInfo.DEFAULT_RELATIVE_PATH);
        Files.createDirectories(adjacentFile.getParent());
        Files.writeString(adjacentFile, minimalJson("deb"));
        @Nullable PackageInfo fromAdjacent = PackageInfo.load(null, null, installDataHome);
        assertNotNull(fromAdjacent);
        assertEquals("deb", fromAdjacent.format());

        // Environment variable overrides the adjacent file.
        Path envFile = Files.writeString(tempDir.resolve("env-package.json"), minimalJson("nix"));
        @Nullable PackageInfo fromEnv = PackageInfo.load(null, envFile.toString(), installDataHome);
        assertNotNull(fromEnv);
        assertEquals("nix", fromEnv.format());

        // System property overrides both the environment variable and the adjacent file.
        Path propFile = Files.writeString(tempDir.resolve("prop-package.json"), minimalJson("flatpak"));
        @Nullable PackageInfo fromProp = PackageInfo.load(propFile.toString(), envFile.toString(), installDataHome);
        assertNotNull(fromProp);
        assertEquals("flatpak", fromProp.format());
    }

    /// Verifies that a missing explicit override or corrupted adjacent file falls back to a safe non-overwriting policy.
    @Test
    public void loadReturnsSafeFallbackWhenDetectedFileIsBroken(@TempDir Path tempDir) throws IOException {
        Path installDataHome = tempDir.resolve(".hmcl");

        // Explicit missing path must still block in-place self-updates.
        @Nullable PackageInfo missingExplicit = PackageInfo.load(tempDir.resolve("missing.json").toString(), null, installDataHome);
        assertNotNull(missingExplicit);
        assertTrue(missingExplicit.isFallback());
        assertEquals(PackageInfo.UpdateMode.MANAGED, missingExplicit.update().mode());
        assertFalse(missingExplicit.update().check());

        // Corrupted <jarDir>/.hmcl/config/package-info.json must also fall back safely rather than returning null.
        Path adjacentFile = tempDir.resolve(PackageInfo.DEFAULT_RELATIVE_PATH);
        Files.createDirectories(adjacentFile.getParent());
        Files.writeString(adjacentFile, "{ broken json");
        @Nullable PackageInfo brokenAdjacent = PackageInfo.load(null, null, installDataHome);
        assertNotNull(brokenAdjacent);
        assertTrue(brokenAdjacent.isFallback());
        assertTrue(brokenAdjacent.update().channelLocked());
        assertEquals(PackageInfo.UpdateMode.MANAGED, brokenAdjacent.update().mode());
        assertFalse(brokenAdjacent.update().check());
        assertFalse(brokenAdjacent.update().autoPrompt());
    }

    /// Keeps the package marker when the target of a previously readable metadata link disappears.
    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "Creating symbolic links may require elevated privileges")
    public void danglingMetadataLinkKeepsPackageProtection(@TempDir Path tempDir) throws IOException {
        Path jar = tempDir.resolve("HMCL.jar");
        Path installDataHome = tempDir.resolve(".hmcl");
        Path link = tempDir.resolve(PackageInfo.DEFAULT_RELATIVE_PATH);
        Files.createDirectories(link.getParent());
        Path target = Files.writeString(tempDir.resolve("metadata.json"), minimalJson("deb"));
        Files.createSymbolicLink(link, target);
        @Nullable PackageInfo readable = PackageInfo.load(null, null, installDataHome);
        assertNotNull(readable);
        assertEquals("deb", readable.format());

        Files.delete(target);
        assertEquals(link, PackageInfo.findAdjacentFile(jar));
        assertEquals(PackageInfo.fallback(), PackageInfo.load(null, null, installDataHome));
    }

    /// Builds a minimal valid `package-info.json` document for the given package `format`.
    private static String minimalJson(String format) {
        return """
                {
                  "$schema": "https://schemas.glavo.site/hmcl/package-info/1.0.0",
                  "format": "%s"
                }
                """.formatted(format);
    }
}
