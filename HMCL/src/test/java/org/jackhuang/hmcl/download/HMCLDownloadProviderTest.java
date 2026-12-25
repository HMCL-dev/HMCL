// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download;

import org.jackhuang.hmcl.game.AssetObject;
import org.jackhuang.hmcl.setting.DownloadSource;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Unmodifiable;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.jackhuang.hmcl.download.DownloadSplitPolicy.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

/// Verifies that each source has its own limits independent of candidate ordering.
@NotNullByDefault
final class HMCLDownloadProviderTest {
    /// Uses a normally splittable host to ensure the provider recognizes its own BMCLAPI root.
    private static HMCLDownloadProvider mirrorFirst() {
        var provider = new HMCLDownloadProvider("https://cdn.modrinth.com/bmcl");
        provider.setFileSource(DownloadSource.MIRROR);
        return provider;
    }

    /// Assets and rewritten file URLs use parallel requests only on the official source.
    @Test
    void bmclapiOverrides() {
        var provider = mirrorFirst();
        var asset = new AssetObject("0123456789abcdef0123456789abcdef01234567", 64L * 1024 * 1024);
        for (DownloadCandidates candidates : List.of(
                provider.getAssetObjectCandidates(asset),
                provider.getDownloadCandidates("https://piston-data.mojang.com/client.jar"),
                provider.getDownloadCandidates("https://maven.neoforged.net/releases/installer.jar"))) {
            assertEquals(NEVER, candidates.getCandidates().get(0).splitPolicy());
            assertEquals(NORMAL, candidates.getCandidates().get(1).splitPolicy());
        }
        assertEquals(NEVER, provider.getDownloadCandidates("https://cdn.modrinth.com/bmcl/optifine/file")
                .getPrimaryCandidate().splitPolicy());
    }

    /// The mirror of a Modrinth file has independent limits. Metadata remains sequential.
    @Test
    void modrinthCdnAndMirror() {
        var provider = mirrorFirst();
        @Unmodifiable List<DownloadCandidate> files = provider.getDownloadCandidates("https://cdn.modrinth.com/data/addon.jar").getCandidates();
        assertEquals(AGGRESSIVE, files.get(0).splitPolicy());
        assertEquals(NORMAL, files.get(1).splitPolicy());
        assertEquals(NEVER, provider.getVersionListCandidates("https://cdn.modrinth.com/data/list.json")
                .getPrimaryCandidate().splitPolicy());
    }
}
