// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.i18n;

import org.jackhuang.hmcl.addon.RemoteAddon;
import org.jackhuang.hmcl.download.fabriclike.FabricAPILikeInstallTask;
import org.jackhuang.hmcl.download.fabriclike.FabricAPILikeRemoteVersion;
import org.jackhuang.hmcl.game.GameComponentType;
import org.jackhuang.hmcl.util.versioning.GameVersionNumber;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/// Tests for task-name localization in [I18n].
@NotNullByDefault
public final class I18nTest {

    /// Verifies that Fabric API, Legacy Fabric API and Quilt API install tasks all receive
    /// localized task names.
    @Test
    public void testTranslateFabricApiLikeInstallTaskNames() {
        assertEquals(
                I18n.i18n("install.installer.install", I18n.i18n("install.installer.fabric-api")),
                I18n.translateTaskName(apiInstallTask(GameComponentType.FABRIC_API)));
        assertEquals(
                I18n.i18n("install.installer.install", I18n.i18n("install.installer.legacyfabric-api")),
                I18n.translateTaskName(apiInstallTask(GameComponentType.LEGACY_FABRIC_API)));
        assertEquals(
                I18n.i18n("install.installer.install", I18n.i18n("install.installer.quilt-api")),
                I18n.translateTaskName(apiInstallTask(GameComponentType.QUILT_API)));
    }

    /// Creates a synthetic [FabricAPILikeInstallTask] for the supplied component type.
    private static FabricAPILikeInstallTask apiInstallTask(GameComponentType type) {
        RemoteAddon.File file = new RemoteAddon.File(Map.of(), "https://example.invalid/api.jar", "api.jar");
        RemoteAddon.Version version = new RemoteAddon.Version(
                RemoteAddon.Source.MODRINTH,
                "ver-1",
                "proj",
                "1.0.0",
                "1.0.0",
                Instant.parse("2025-01-01T00:00:00Z"),
                RemoteAddon.VersionType.Release,
                file,
                List.of(),
                List.of("1.21.1"),
                List.of());
        FabricAPILikeRemoteVersion remoteVersion = new FabricAPILikeRemoteVersion(
                type,
                GameVersionNumber.asGameVersion("1.21.1"),
                "1.0.0",
                "1.0.0",
                version.datePublished(),
                version,
                List.of(file.url()));
        return new FabricAPILikeInstallTask(remoteVersion, Path.of("mods"));
    }
}
