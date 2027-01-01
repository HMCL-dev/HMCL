// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.relation;

import org.jackhuang.hmcl.addon.mod.relation.VersionRangeMatcher.Match;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/// Verifies reading the version ranges that mods declare.
@NotNullByDefault
final class VersionRangeMatcherTest {

    /// Checks the semver predicates the Fabric family declares.
    @Test
    void readsSemverPredicates() {
        assertEquals(Match.SATISFIED, check(">=1.20 <1.21", "1.20.1"));
        assertEquals(Match.NOT_SATISFIED, check(">=1.20 <1.21", "1.21"));
        assertEquals(Match.SATISFIED, check("~1.2.3", "1.2.9"));
        assertEquals(Match.NOT_SATISFIED, check("~1.2.3", "1.3.0"));
        assertEquals(Match.SATISFIED, check("~1.2", "1.2.9"));
        assertEquals(Match.SATISFIED, check("^1.2.3", "1.9.0"));
        assertEquals(Match.NOT_SATISFIED, check("^0.2.3", "0.3.0"));
        assertEquals(Match.SATISFIED, check("1.2.x", "1.2.9"));
        assertEquals(Match.NOT_SATISFIED, check("1.2.x", "1.3.0"));
        assertEquals(Match.SATISFIED, check("1.2.3", "1.2.3"));
        assertEquals(Match.NOT_SATISFIED, check("1.2.3", "1.2.4"));
        assertEquals(Match.SATISFIED, check("1.2", "1.2.0"));
        assertEquals(Match.SATISFIED, check("*", "0.0.1-alpha"));
    }

    /// A prerelease only matches when the range asks for prereleases, as Fabric decides it.
    @Test
    void gatesPrereleases() {
        assertEquals(Match.NOT_SATISFIED, check(">=1.0.0", "1.1.0-beta"));
        assertEquals(Match.SATISFIED, check(">=1.0.0-", "1.1.0-beta"));
        assertEquals(Match.SATISFIED, check(">=1.0.0-beta", "1.1.0-rc1"));
        assertEquals(Match.SATISFIED, check("1.2.x", "1.2.9-beta"));
    }

    /// Checks the Maven ranges the Forge family declares.
    @Test
    void readsMavenRanges() {
        assertEquals(Match.SATISFIED, check("[1.20,1.21)", "1.20.1"));
        assertEquals(Match.NOT_SATISFIED, check("[1.20,1.21)", "1.21"));
        assertEquals(Match.SATISFIED, check("[1.21,)", "1.21.5"));
        assertEquals(Match.NOT_SATISFIED, check("[1.21,)", "1.20.9"));
        assertEquals(Match.SATISFIED, check("(,1.0]", "0.9"));
        assertEquals(Match.SATISFIED, check("[1.0]", "1.0.0"));
        assertEquals(Match.NOT_SATISFIED, check("[1.0]", "1.0.1"));
        assertEquals(Match.SATISFIED, check("[1.0,2.0),[3.0,4.0)", "3.5"));
        assertEquals(Match.NOT_SATISFIED, check("[1.0,2.0),[3.0,4.0)", "2.5"));
    }

    /// Fabric and Quilt separate alternatives with `||`, and any satisfied one accepts the version.
    @Test
    void readsAlternatives() {
        assertEquals(Match.SATISFIED, check("1.20.1 || 1.20.2", "1.20.2"));
        assertEquals(Match.SATISFIED, check(">=1.19 <1.20 || >=1.21", "1.21.5"));
        assertEquals(Match.NOT_SATISFIED, check("1.20.1 || 1.20.2", "1.20.3"));
        assertEquals(Match.SATISFIED, check("[1.0,2.0) || >=3.0", "3.5"));
        assertEquals(Match.SATISFIED, check("1.20.1 || *", "1.21"));
        assertEquals(Match.SATISFIED, check(">=1.19 <1.20 || latest", "1.19.5"));
        // An unreadable declaration beside a rejecting one stays undecided instead of a false alarm.
        assertEquals(Match.UNKNOWN, check(">=1.19 <1.20 || latest", "1.18"));
        assertEquals(Match.UNKNOWN, check("1.20.1 || ", "1.20.3"));
    }

    /// A Forge build number after a dash orders above the plain version, as Maven orders it.
    @Test
    void readsForgeBuildNumbers() {
        assertEquals(Match.SATISFIED, check("[1.12.2,1.13)", "1.12.2-14.23.5.2859"));
    }

    /// A declaration neither syntax reads is left undecided instead of being called a mismatch.
    @Test
    void leavesUnknownDeclarationsUndecided() {
        assertEquals(Match.UNKNOWN, check("latest", "1.0"));
        assertEquals(Match.UNKNOWN, check("[1.0", "1.0"));
        assertEquals(Match.UNKNOWN, check("(1.0)", "1.0"));
        assertEquals(Match.UNKNOWN, check(">=1.0", "unknown-version-core"));
        assertEquals(Match.SATISFIED, check(null, "1.0"));
        assertEquals(Match.SATISFIED, check("  ", "1.0"));
    }

    /// Compares versions across the syntaxes, leaving unreadable ones undecided.
    @Test
    void comparesVersions() {
        Integer comparison = VersionRangeMatcher.compare("1.10.0", "1.9.0");
        assertEquals(1, comparison);
        assertEquals(0, VersionRangeMatcher.compare("1.0", "1.0.0"));
        assertNull(VersionRangeMatcher.compare("alpha", "1.0"));
        assertNull(VersionRangeMatcher.compare(null, "1.0"));
    }

    /// Checks one range against one version.
    private static Match check(String range, String version) {
        return VersionRangeMatcher.check(range, version);
    }
}
