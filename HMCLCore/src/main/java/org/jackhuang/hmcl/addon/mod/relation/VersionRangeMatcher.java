// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.relation;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.util.ArrayList;
import java.util.List;

/// Checks whether a version satisfies the range a mod declares.
///
/// Two syntaxes are accepted: the semver predicates Fabric, Legacy Fabric and Quilt declare, such as
/// `>=1.2 <2.0.0`, `~1.2` or `1.2.x`; and the Maven ranges Forge, Cleanroom and NeoForge declare,
/// such as `[1.2,1.21)`. Anything neither syntax reads is reported as [#Match.UNKNOWN] instead of a
/// mismatch, so an unrecognized declaration never turns into a false alarm.
@NotNullByDefault
final class VersionRangeMatcher {

    /// The outcome of checking a version against a range.
    enum Match {
        /// The version lies inside the range.
        SATISFIED,

        /// The version lies outside the range.
        NOT_SATISFIED,

        /// The range or the version cannot be read.
        UNKNOWN
    }

    private VersionRangeMatcher() {
    }

    /// Checks the version against the range.
    ///
    /// `||` separates alternatives, as Fabric and Quilt declare them: the version satisfies the
    /// range when it satisfies any alternative.
    ///
    /// A missing or wildcard range accepts every version; a missing version cannot be judged.
    static Match check(@Nullable String range, @Nullable String version) {
        if (isAny(range))
            return Match.SATISFIED;
        if (version == null || version.isBlank())
            return Match.UNKNOWN;
        if (range.indexOf('|') < 0)
            return checkAlternative(range.trim(), version);

        // An empty alternative declares nothing, so the version cannot be judged from it.
        Match result = Match.NOT_SATISFIED;
        for (String alternative : range.split("\\|\\|", -1)) {
            String text = alternative.trim();
            if (text.isEmpty())
                return Match.UNKNOWN;

            Match match = checkAlternative(text, version);
            if (match == Match.SATISFIED)
                return Match.SATISFIED;
            if (match == Match.UNKNOWN)
                result = Match.UNKNOWN;
        }
        return result;
    }

    /// Checks the version against one alternative of a range.
    private static Match checkAlternative(String text, String version) {
        if (isAny(text))
            return Match.SATISFIED;

        boolean mavenSyntax = text.charAt(0) == '[' || text.charAt(0) == '(';
        Match result = mavenSyntax ? maven(text, version) : semverPredicates(text, version);
        if (result == Match.UNKNOWN)
            result = mavenSyntax ? semverPredicates(text, version) : maven(text, version);
        return result;
    }

    /// Compares two versions, returning the sign of their order, or `null` when either is unreadable.
    static @Nullable Integer compare(@Nullable String first, @Nullable String second) {
        if (first == null || second == null)
            return null;

        SemverVersion left = SemverVersion.parse(first);
        SemverVersion right = SemverVersion.parse(second);
        if (left != null && right != null)
            return left.compareTo(right);

        MavenVersion leftMaven = MavenVersion.parse(first);
        MavenVersion rightMaven = MavenVersion.parse(second);
        if (leftMaven != null && rightMaven != null)
            return leftMaven.compareTo(rightMaven);
        return null;
    }

    /// Returns whether the range is absent or accepts every version.
    private static boolean isAny(@Nullable String range) {
        if (range == null)
            return true;

        String text = range.trim();
        return text.isEmpty() || "*".equals(text) || "x".equalsIgnoreCase(text);
    }

    /// Checks a version against the space-separated predicates of the semver syntax.
    private static Match semverPredicates(String range, String version) {
        SemverVersion target = SemverVersion.parse(version);
        if (target == null)
            return Match.UNKNOWN;

        boolean allowsPrerelease = false;
        Match result = Match.SATISFIED;
        for (String predicate : range.trim().split("\\s+")) {
            String text = predicate.trim();
            if (text.isEmpty())
                continue;

            if (isAny(text) || containsWildcard(text))
                allowsPrerelease = true;
            if (!text.isEmpty() && text.indexOf('-', operatorLength(text)) >= 0)
                allowsPrerelease = true;

            Match match = semverPredicate(text, target);
            if (match == Match.NOT_SATISFIED)
                return Match.NOT_SATISFIED;
            if (match == Match.UNKNOWN)
                result = Match.UNKNOWN;
        }

        // A prerelease only matches when a bound asks for prereleases, as Fabric decides it.
        if (result == Match.SATISFIED && target.isPrerelease() && !allowsPrerelease)
            return Match.NOT_SATISFIED;
        return result;
    }

    /// Evaluates one semver predicate against the target version.
    private static Match semverPredicate(String predicate, SemverVersion target) {
        if (predicate.startsWith(">="))
            return bound(predicate.substring(2), target, true, true);
        if (predicate.startsWith("<="))
            return bound(predicate.substring(2), target, true, false);
        if (predicate.startsWith(">"))
            return bound(predicate.substring(1), target, false, true);
        if (predicate.startsWith("<"))
            return bound(predicate.substring(1), target, false, false);
        if (predicate.startsWith("="))
            return exact(predicate.substring(1), target);
        if (predicate.startsWith("~"))
            return tilde(predicate.substring(1), target);
        if (predicate.startsWith("^"))
            return caret(predicate.substring(1), target);
        return wildcardOrExact(predicate, target);
    }

    /// Compares the target against one bound of a range.
    private static Match bound(String text, SemverVersion target, boolean inclusive, boolean lower) {
        SemverVersion limit = SemverVersion.parse(text);
        if (limit == null)
            return Match.UNKNOWN;

        int comparison = target.compareTo(limit);
        boolean matched = lower
                ? (inclusive ? comparison >= 0 : comparison > 0)
                : (inclusive ? comparison <= 0 : comparison < 0);
        return matched ? Match.SATISFIED : Match.NOT_SATISFIED;
    }

    /// Checks an exact version, ignoring build metadata.
    private static Match exact(String text, SemverVersion target) {
        SemverVersion limit = SemverVersion.parse(text);
        if (limit == null)
            return Match.UNKNOWN;
        return target.compareTo(limit) == 0 ? Match.SATISFIED : Match.NOT_SATISFIED;
    }

    /// Checks a tilde range: `~1.2.3` accepts `1.2.x`, and `~1.2` accepts `1.x`.
    private static Match tilde(String text, SemverVersion target) {
        SemverVersion base = SemverVersion.parse(text);
        if (base == null)
            return Match.UNKNOWN;

        int index = base.components() >= 2 ? 1 : 0;
        return within(target, base, base.bumpedAt(index));
    }

    /// Checks a caret range: `^1.2.3` accepts `1.x`, and `^0.2.3` accepts `0.2.x`.
    private static Match caret(String text, SemverVersion target) {
        SemverVersion base = SemverVersion.parse(text);
        if (base == null)
            return Match.UNKNOWN;

        int index = -1;
        for (int i = 0; i < base.components(); i++) {
            if (base.component(i) != 0) {
                index = i;
                break;
            }
        }
        if (index < 0)
            index = Math.max(0, base.components() - 1);

        return within(target, base, base.bumpedAt(index));
    }

    /// Checks a wildcard range such as `1.2.x`, or an exact version when it has no wildcard.
    private static Match wildcardOrExact(String text, SemverVersion target) {
        String[] parts = text.split("\\.", -1);
        List<Integer> prefix = new ArrayList<>(parts.length);
        boolean wildcard = false;

        for (String part : parts) {
            if (isWildcardComponent(part)) {
                wildcard = true;
                break;
            }
            if (!isDigits(part))
                return Match.UNKNOWN;
            prefix.add(Integer.parseInt(part));
        }

        if (!wildcard)
            return exact(text, target);
        if (prefix.isEmpty())
            return Match.SATISFIED;

        SemverVersion lower = new SemverVersion(prefix, List.of(""));
        return within(target, lower, lower.bumpedAt(prefix.size() - 1));
    }

    /// Checks whether the target lies in the half-open interval between the two versions.
    private static Match within(SemverVersion target, SemverVersion lower, SemverVersion upper) {
        boolean matched = target.compareTo(lower) >= 0 && target.compareTo(upper) < 0;
        return matched ? Match.SATISFIED : Match.NOT_SATISFIED;
    }

    /// Returns the length of the comparison operator the predicate starts with.
    private static int operatorLength(String predicate) {
        if (predicate.startsWith(">=") || predicate.startsWith("<="))
            return 2;
        if (predicate.startsWith(">") || predicate.startsWith("<")
                || predicate.startsWith("=") || predicate.startsWith("~") || predicate.startsWith("^"))
            return 1;
        return 0;
    }

    /// Returns whether the predicate contains a wildcard component.
    private static boolean containsWildcard(String predicate) {
        for (String part : predicate.split("[.\\s]")) {
            if (isWildcardComponent(part))
                return true;
        }
        return false;
    }

    /// Returns whether the text is one wildcard component.
    private static boolean isWildcardComponent(String text) {
        return "*".equals(text) || "x".equalsIgnoreCase(text);
    }

    /// Returns whether the text is a non-empty run of decimal digits.
    private static boolean isDigits(String text) {
        if (text.isEmpty())
            return false;
        for (int i = 0; i < text.length(); i++) {
            if (!Character.isDigit(text.charAt(i)))
                return false;
        }
        return true;
    }

    /// Compares two unsigned decimal strings of any length.
    private static int compareNumbers(String first, String second) {
        String left = stripLeadingZeros(first);
        String right = stripLeadingZeros(second);
        int comparison = Integer.compare(left.length(), right.length());
        return comparison != 0 ? comparison : left.compareTo(right);
    }

    /// Removes the leading zeros of an unsigned decimal string, keeping one digit.
    private static String stripLeadingZeros(String text) {
        int index = 0;
        while (index < text.length() - 1 && text.charAt(index) == '0')
            index++;
        return text.substring(index);
    }

    /// Checks a version against the comma-separated Maven ranges Forge declares.
    private static Match maven(String range, String version) {
        MavenVersion target = MavenVersion.parse(version);
        if (target == null)
            return Match.UNKNOWN;

        int index = 0;
        boolean parsed = false;
        while (index < range.length()) {
            char open = range.charAt(index);
            if (open != '[' && open != '(')
                return Match.UNKNOWN;

            int close = index + 1;
            while (close < range.length() && range.charAt(close) != ']' && range.charAt(close) != ')')
                close++;
            if (close >= range.length())
                return Match.UNKNOWN;

            Match match = mavenRange(open == '[', range.charAt(close) == ']',
                    range.substring(index + 1, close), target);
            if (match == Match.UNKNOWN)
                return Match.UNKNOWN;
            if (match == Match.SATISFIED)
                return Match.SATISFIED;

            parsed = true;
            index = close + 1;
            while (index < range.length() && Character.isWhitespace(range.charAt(index)))
                index++;
            if (index < range.length()) {
                if (range.charAt(index) != ',')
                    return Match.UNKNOWN;
                index++;
            }
        }
        return parsed ? Match.NOT_SATISFIED : Match.UNKNOWN;
    }

    /// Checks one Maven range, whose bounds are parts of the bracket body.
    private static Match mavenRange(boolean lowerInclusive, boolean upperInclusive, String body, MavenVersion target) {
        int comma = body.indexOf(',');
        if (comma < 0) {
            // `[1.0]` pins one version; `(1.0)` declares nothing.
            if (!lowerInclusive || !upperInclusive)
                return Match.UNKNOWN;

            String value = body.trim();
            MavenVersion exact = value.isEmpty() ? null : MavenVersion.parse(value);
            if (exact == null)
                return Match.UNKNOWN;
            return target.compareTo(exact) == 0 ? Match.SATISFIED : Match.NOT_SATISFIED;
        }

        String lowerText = body.substring(0, comma).trim();
        if (!lowerText.isEmpty()) {
            MavenVersion lower = MavenVersion.parse(lowerText);
            if (lower == null)
                return Match.UNKNOWN;
            int comparison = target.compareTo(lower);
            if (lowerInclusive ? comparison < 0 : comparison <= 0)
                return Match.NOT_SATISFIED;
        }

        String upperText = body.substring(comma + 1).trim();
        if (!upperText.isEmpty()) {
            MavenVersion upper = MavenVersion.parse(upperText);
            if (upper == null)
                return Match.UNKNOWN;
            int comparison = target.compareTo(upper);
            if (upperInclusive ? comparison > 0 : comparison >= 0)
                return Match.NOT_SATISFIED;
        }

        return Match.SATISFIED;
    }

    /// A version read by the semver rules of the Fabric family.
    ///
    /// Build metadata is ignored and missing numeric components count as zero, so `1.2` equals
    /// `1.2.0`. A prerelease sorts below its release, and an empty prerelease, written as a trailing
    /// dash, sorts below every other prerelease.
    @NotNullByDefault
    private static final class SemverVersion implements Comparable<SemverVersion> {
        /// The declared numeric components, without padding.
        private final @Unmodifiable List<Integer> numbers;
        /// The prerelease identifiers, empty for a release.
        private final @Unmodifiable List<String> prerelease;

        /// Creates a version from its parsed parts.
        private SemverVersion(List<Integer> numbers, List<String> prerelease) {
            this.numbers = List.copyOf(numbers);
            this.prerelease = List.copyOf(prerelease);
        }

        /// Reads a version, returning `null` when it is not made of numeric components.
        static @Nullable SemverVersion parse(String text) {
            String value = text.trim();
            if (value.length() > 1 && (value.charAt(0) == 'v' || value.charAt(0) == 'V')
                    && Character.isDigit(value.charAt(1)))
                value = value.substring(1);

            int plus = value.indexOf('+');
            if (plus >= 0)
                value = value.substring(0, plus);

            List<String> prerelease = List.of();
            int dash = value.indexOf('-');
            if (dash >= 0) {
                String qualifier = value.substring(dash + 1);
                value = value.substring(0, dash);
                prerelease = qualifier.isEmpty() ? List.of("") : List.of(qualifier.split("\\.", -1));
            }

            if (value.isEmpty())
                return null;

            String[] parts = value.split("\\.", -1);
            List<Integer> numbers = new ArrayList<>(parts.length);
            for (String part : parts) {
                if (!isDigits(part))
                    return null;
                try {
                    numbers.add(Integer.parseInt(part));
                } catch (NumberFormatException e) {
                    return null;
                }
            }
            return new SemverVersion(numbers, prerelease);
        }

        /// Returns the number of declared components.
        int components() {
            return numbers.size();
        }

        /// Returns the declared component at the given index, or zero when the version is shorter.
        int component(int index) {
            return index < numbers.size() ? numbers.get(index) : 0;
        }

        /// Returns whether the version declares a prerelease.
        boolean isPrerelease() {
            return !prerelease.isEmpty();
        }

        /// Returns the version with the component at the given index incremented and later ones
        /// dropped, as the exclusive upper bound of a range uses.
        SemverVersion bumpedAt(int index) {
            List<Integer> bumped = new ArrayList<>(index + 1);
            for (int i = 0; i <= index; i++)
                bumped.add(i == index ? component(i) + 1 : component(i));
            return new SemverVersion(bumped, List.of(""));
        }

        @Override
        public int compareTo(SemverVersion other) {
            int length = Math.max(numbers.size(), other.numbers.size());
            for (int i = 0; i < length; i++) {
                int comparison = Integer.compare(component(i), other.component(i));
                if (comparison != 0)
                    return comparison;
            }

            if (prerelease.isEmpty() != other.prerelease.isEmpty())
                return prerelease.isEmpty() ? 1 : -1;

            int shared = Math.min(prerelease.size(), other.prerelease.size());
            for (int i = 0; i < shared; i++) {
                int comparison = compareIdentifier(prerelease.get(i), other.prerelease.get(i));
                if (comparison != 0)
                    return comparison;
            }
            return Integer.compare(prerelease.size(), other.prerelease.size());
        }

        /// Compares one prerelease identifier; numeric ones sort below alphanumeric ones.
        private static int compareIdentifier(String first, String second) {
            if (first.equals(second))
                return 0;
            if (first.isEmpty() || second.isEmpty())
                return first.isEmpty() ? -1 : 1;

            boolean firstNumeric = isDigits(first);
            boolean secondNumeric = isDigits(second);
            if (firstNumeric && secondNumeric)
                return compareNumbers(first, second);
            if (firstNumeric != secondNumeric)
                return firstNumeric ? -1 : 1;
            return first.compareToIgnoreCase(second);
        }

        @Override
        public String toString() {
            StringBuilder builder = new StringBuilder();
            for (int i = 0; i < numbers.size(); i++) {
                if (i > 0)
                    builder.append('.');
                builder.append(numbers.get(i));
            }
            if (!prerelease.isEmpty())
                builder.append('-').append(String.join(".", prerelease));
            return builder.toString();
        }
    }

    /// A version read by the Maven rules of the Forge family.
    ///
    /// Dots, dashes, underscores and plus signs all separate components, numeric components sort
    /// above textual ones, and missing components count as zero. This keeps Forge versions such as
    /// `1.12.2-14.23.5.2859` above `1.12.2`, as the loader itself orders them.
    @NotNullByDefault
    private static final class MavenVersion implements Comparable<MavenVersion> {
        /// The components in declaration order.
        private final @Unmodifiable List<String> tokens;

        /// Creates a version from its parsed components.
        private MavenVersion(List<String> tokens) {
            this.tokens = List.copyOf(tokens);
        }

        /// Reads a version, returning `null` when it declares no numeric component.
        static @Nullable MavenVersion parse(String text) {
            String value = text.trim();
            if (value.length() > 1 && (value.charAt(0) == 'v' || value.charAt(0) == 'V')
                    && Character.isDigit(value.charAt(1)))
                value = value.substring(1);

            int plus = value.indexOf('+');
            if (plus >= 0)
                value = value.substring(0, plus);

            List<String> tokens = new ArrayList<>(4);
            boolean numeric = false;
            for (String token : value.split("[.\\-_]")) {
                if (token.isEmpty())
                    continue;
                tokens.add(token);
                numeric |= isDigits(token);
            }
            return !numeric || tokens.isEmpty() ? null : new MavenVersion(tokens);
        }

        @Override
        public int compareTo(MavenVersion other) {
            int length = Math.max(tokens.size(), other.tokens.size());
            for (int i = 0; i < length; i++) {
                String left = i < tokens.size() ? tokens.get(i) : "0";
                String right = i < other.tokens.size() ? other.tokens.get(i) : "0";

                int comparison = compareToken(left, right);
                if (comparison != 0)
                    return comparison;
            }
            return 0;
        }

        /// Compares one component; numeric ones sort above textual ones.
        private static int compareToken(String first, String second) {
            if (first.equals(second))
                return 0;

            boolean firstNumeric = isDigits(first);
            boolean secondNumeric = isDigits(second);
            if (firstNumeric && secondNumeric)
                return compareNumbers(first, second);
            if (firstNumeric != secondNumeric)
                return firstNumeric ? 1 : -1;
            return first.compareToIgnoreCase(second);
        }

        @Override
        public String toString() {
            return String.join(".", tokens);
        }
    }
}
