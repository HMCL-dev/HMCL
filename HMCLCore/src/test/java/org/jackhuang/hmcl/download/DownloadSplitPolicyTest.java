// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download;

import org.glavo.url.WebURL;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;

import static org.jackhuang.hmcl.download.DownloadSplitPolicy.*;
import static org.junit.jupiter.api.Assertions.*;

/// Checks source classification and the restrictions applied during redirects.
@NotNullByDefault
final class DownloadSplitPolicyTest {
    /// Uses the parsed host and scheme, including for candidates constructed without a provider.
    @Test
    void candidateDefaults() {
        assertEquals(NORMAL, DownloadCandidate.of("https://resources.download.minecraft.net/aa/file").splitPolicy());
        assertEquals(NORMAL, DownloadCandidate.of(WebURL.parse("https://libraries.minecraft.net/lib.jar")).splitPolicy());
        assertEquals(AGGRESSIVE, DownloadCandidate.of("https://CDN.MODRINTH.COM/data/file").splitPolicy());
        assertEquals(NEVER, DownloadCandidate.of("https://cdn.modrinth.com.example.org/data/file").splitPolicy());
        assertEquals(NEVER, DownloadCandidate.of("https://cdn.modrinth.com@example.org/data/file").splitPolicy());
        assertEquals(NEVER, DownloadCandidate.of("ftp://cdn.modrinth.com/data/file").splitPolicy());
        assertEquals(NEVER, DownloadCandidate.of("https://api.modrinth.com/v2/search").splitPolicy());
        assertEquals(NEVER, DownloadCandidate.of("https://maven.neoforged.net/api/maven/versions").splitPolicy());
        assertEquals(NEVER, DownloadCandidate.of("https://mod.mcimirror.top/modrinth/v2/search").splitPolicy());
        assertEquals(NEVER, DownloadCandidate.of("invalid URL").splitPolicy());
        assertEquals(NEVER, new DownloadProvider().getVersionListCandidates("https://cdn.modrinth.com/data/list")
                .getPrimaryCandidate().splitPolicy());
    }

    /// Explicit limits can opt into parallel downloads except on BMCLAPI endpoints.
    @Test
    void explicitPolicies() {
        WebURL url = WebURL.parse("https://example.org/file");
        DownloadCandidate source = new DownloadCandidate(url, null, 0, null, null, NORMAL);
        assertEquals(NORMAL, source.splitPolicy());
        assertEquals(NEVER, source.withoutSplitting().splitPolicy());
        WebURL mirror = WebURL.parse("https://bmclapi2.bangbang93.com./assets/aa/file");
        assertEquals(NEVER, new DownloadCandidate(mirror, null, 0, null, null, AGGRESSIVE).splitPolicy());
        assertEquals(NEVER, forUrl(DownloadProvider.BMCLAPI_ROOT));
        assertEquals(512L * 1024, AGGRESSIVE.minSplitSize());
    }

    /// An override on a shared host is restricted to the given port and path.
    @Test
    void customMirrorBoundary() {
        WebURL root = WebURL.parse("https://cdn.modrinth.com:9876/bmcl/");
        WebURL dotted = WebURL.parse("https://cdn.modrinth.com.:9876/bmcl/");
        assertTrue(matchesRoot(dotted.resolve("assets/aa/file"), root));
        assertTrue(matchesRoot(root.resolve("assets/aa/file"), dotted));
        assertTrue(matchesRoot(root.resolve("assets/aa/file?key=value"), root));
        assertTrue(matchesRoot(root.resolve("/bmcl"), root));
        assertTrue(matchesRoot(root.resolve("assets/aa/file"), WebURL.parse("https://cdn.modrinth.com:9876/bmcl///")));
        assertFalse(matchesRoot(root.resolve("/bmcl-alt/file"), root));
        assertFalse(matchesRoot(WebURL.parse("https://cdn.modrinth.com/bmcl/file"), root));
        assertFalse(matchesRoot(WebURL.parse("https://another.example.org:9876/bmcl/file"), root));
    }

    /// A more permissive target cannot reverse any restriction from a previous hop.
    @Test
    void redirectLimits() {
        assertEquals(NEVER, NEVER.restrict(AGGRESSIVE));
        assertEquals(NEVER, NORMAL.restrict(NEVER).restrict(NORMAL));
        assertEquals(NORMAL, AGGRESSIVE.restrict(NORMAL).restrict(AGGRESSIVE));
        assertEquals(new DownloadSplitPolicy(2, NORMAL.minSplitSize()),
                NORMAL.restrict(new DownloadSplitPolicy(2, 1000)));
    }

    /// Rejects unusable limits before a download starts.
    @Test
    void invalidLimits() {
        assertThrows(IllegalArgumentException.class, () -> new DownloadSplitPolicy(0, 1));
        assertThrows(IllegalArgumentException.class, () -> new DownloadSplitPolicy(1, -1));
        assertThrows(IllegalArgumentException.class, () -> new DownloadSplitPolicy(2, 0));
    }
}
