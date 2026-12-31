// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.download;

import org.jackhuang.hmcl.addon.RemoteAddon;
import org.jackhuang.hmcl.addon.repository.ModrinthRemoteAddonRepository;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/// Checks installation destinations without starting the JavaFX toolkit or a download.
@NotNullByDefault
final class DownloadPageTest {
    /// A resource pack listed among shaders must still go into the resource pack directory.
    @Test
    void usesModrinthProjectTypeForReShaded() {
        var result = new ModrinthRemoteAddonRepository.ProjectSearchResult(
                "re-shaded", "ReShaded", "", List.of(), List.of("iris"), "resourcepack",
                0, "", "project", "", List.of(), Instant.EPOCH, Instant.EPOCH, "version");

        assertEquals("resourcepacks", DownloadPage.getDownloadDirectory(result.toAddon()));
    }

    /// Verifies the remaining file destinations and the separate modpack installation path.
    @Test
    void distinguishesFilesFromModpackInstallations() {
        assertEquals("mods", DownloadPage.getDownloadDirectory(addon(RemoteAddon.Type.MOD)));
        assertEquals("shaderpacks", DownloadPage.getDownloadDirectory(addon(RemoteAddon.Type.SHADER_PACK)));

        RemoteAddon modpack = addon(RemoteAddon.Type.MODPACK);
        assertTrue(DownloadPage.canDownload(modpack));
        assertNull(DownloadPage.getDownloadDirectory(modpack));
    }

    /// Unknown projects, worlds, and customizations require a user-selected destination.
    @Test
    void keepsSaveOnlyProjectsOutOfInstanceDirectories() {
        assertFalse(DownloadPage.canDownload(addon(null)));
        assertFalse(DownloadPage.canDownload(addon(RemoteAddon.Type.WORLD)));
        assertFalse(DownloadPage.canDownload(addon(RemoteAddon.Type.CUSTOMIZATION)));
    }

    /// Creates a project with no usable remote data so the test cannot query the network.
    private static RemoteAddon addon(RemoteAddon.@Nullable Type type) {
        return new RemoteAddon("", "", "", "", List.of(), "", "", RemoteAddon.BROKEN.data(), type);
    }
}
