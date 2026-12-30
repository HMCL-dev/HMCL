// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.repository;

import org.jackhuang.hmcl.addon.repository.ModrinthRemoteAddonRepository.ProjectVersion;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;

import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests file selection for Modrinth versions with multiple downloads.
@NotNullByDefault
public final class ModrinthRemoteAddonRepositoryTest {

    /// One release provides separate files for different Minecraft versions.
    private final ProjectVersion version = Objects.requireNonNull(JsonUtils.fromJson("""
            {
              "id": "3F0EV29D", "version_number": "2.4.5", "version_type": "release",
              "dependencies": [], "loaders": ["fabric"], "game_versions": ["1.18", "1.18.1", "1.18.2"],
              "files": [
                {
                  "filename": "entity-texture-features-[1.18.0-1]-2.4.5.jar",
                  "url": "https://example.org/first.jar", "primary": false, "hashes": {"sha1": "abcd"}
                },
                {
                  "filename": "entity-texture-features-[1.18.2]-2.4.5.jar",
                  "url": "https://example.org/second.jar", "primary": true, "hashes": {"sha1": "ef12"}
                }
              ]
            }
            """, ProjectVersion.class));

    /// Keeps the download URL, filename and hashes of the matching second file together.
    @Test
    public void selectsSecondFileByHash() {
        var file = version.toVersion("ef12").orElseThrow().file();
        assertEquals("https://example.org/second.jar", file.url());
        assertEquals("entity-texture-features-[1.18.2]-2.4.5.jar", file.filename());
        assertEquals("ef12", file.hashes().get("sha1"));
    }

    /// Selects the non-primary file when its hash matches.
    @Test
    public void selectsFirstFileByHash() {
        assertEquals("https://example.org/first.jar", version.toVersion("abcd").orElseThrow().file().url());
    }

    /// Accepts uppercase hexadecimal digits in the requested hash.
    @Test
    public void matchesHashIgnoringCase() {
        assertEquals("https://example.org/second.jar", version.toVersion("EF12").orElseThrow().file().url());
    }

    /// Does not substitute the first file for an unknown hash.
    @Test
    public void rejectsUnknownHash() {
        assertTrue(version.toVersion("0000").isEmpty());
    }

    /// Selects the primary file for version listings even when it appears second.
    @Test
    public void selectsPrimaryFileWithoutHash() {
        assertEquals("https://example.org/second.jar", version.toVersion().orElseThrow().file().url());
    }
}
