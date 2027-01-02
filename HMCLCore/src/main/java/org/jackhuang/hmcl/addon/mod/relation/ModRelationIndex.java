// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.relation;

import org.jackhuang.hmcl.addon.mod.parse.DependencyKind;
import org.jackhuang.hmcl.addon.mod.parse.DependencySide;
import org.jackhuang.hmcl.addon.mod.parse.JarNode;
import org.jackhuang.hmcl.addon.mod.parse.LoaderFamily;
import org.jackhuang.hmcl.addon.mod.parse.ModDependency;
import org.jackhuang.hmcl.addon.mod.parse.ModInfo;
import org.jackhuang.hmcl.addon.mod.relation.ProviderIndex.Provider;
import org.jackhuang.hmcl.addon.mod.relation.VersionRangeMatcher.Match;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/// What the installed mods of an instance provide and what they still require.
///
/// The index is an immutable snapshot built after a scan finishes, so it can be read from any thread
/// and stays consistent while the mods directory changes. It answers three questions: whether each
/// declared dependency is satisfied, which installed mods conflict, and which files embed several
/// copies of one mod.
///
/// Only what the launcher can verify is reported as a problem. Dependencies on the game version are
/// checked against it; dependencies on a loader or on the Java runtime stay
/// [DependencyStatus#UNCHECKED], as do declarations whose range uses an unknown syntax. Disabled
/// files, and copies that the game version does not select, provide nothing and declare nothing.
@NotNullByDefault
public final class ModRelationIndex {
    /// The ids the game and its loaders answer to instead of mods.
    private static final Set<String> PLATFORM_IDS = Set.of(
            "java", "forge", "neoforge", "cleanroom", "javafml", "lowcodefml", "mcp",
            "fabricloader", "fabric-loader", "quilt_loader", "quilt-loader", "liteloader");

    /// The id the game version answers to.
    private static final String MINECRAFT = "minecraft";

    /// The index of a scan that found no mod.
    private static final ModRelationIndex EMPTY = builder().build();

    /// The game version dependencies are checked against, or `null` when unknown.
    private final @Nullable String gameVersion;
    /// Whether every scanned file could be read.
    private final boolean complete;
    /// The active files that were parsed, in scan order.
    private final @Unmodifiable List<Path> files;
    /// The mods those files provide.
    private final ProviderIndex providers;
    /// Every dependency of every installed mod.
    private final @Unmodifiable List<DependencyIssue> issues;
    /// The required dependencies the instance cannot satisfy.
    private final @Unmodifiable List<DependencyIssue> problems;
    /// The mods installed together that refuse or discourage the combination.
    private final @Unmodifiable List<ModConflict> conflicts;
    /// The mods that one file embeds several times.
    private final @Unmodifiable List<MultiVersionBundle> bundles;

    /// Builds the snapshot from the collected files.
    private ModRelationIndex(Builder builder) {
        this.gameVersion = builder.gameVersion;

        Map<Path, JarNode> active = new LinkedHashMap<>();
        boolean complete = true;
        for (Entry entry : builder.entries) {
            if (entry.jar() == null) {
                complete = false;
            } else if (entry.active()) {
                active.putIfAbsent(entry.file(), entry.jar());
            }
        }

        this.complete = complete;
        this.files = List.copyOf(active.keySet());
        this.providers = ProviderIndex.of(active);

        // Remember the copies that do not load, so only the selected one serves dependencies.
        List<MultiVersionBundle> bundles = new ArrayList<>(0);
        Set<JarNode> superseded = newIdentitySet();
        Set<JarNode> ambiguous = newIdentitySet();
        for (Map.Entry<Path, JarNode> file : active.entrySet()) {
            for (MultiVersionBundle bundle : MultiVersionBundleSelector.detect(file.getKey(), file.getValue(), gameVersion)) {
                bundles.add(bundle);
                if (bundle.selected() == null) {
                    ambiguous.addAll(bundle.copies());
                } else {
                    for (JarNode copy : bundle.copies()) {
                        if (copy != bundle.selected())
                            superseded.add(copy);
                    }
                }
            }
        }
        this.bundles = List.copyOf(bundles);

        List<DependencyIssue> issues = new ArrayList<>();
        List<ModConflict> conflicts = new ArrayList<>(0);
        Map<String, Integer> conflictIndices = new HashMap<>();

        for (Map.Entry<Path, JarNode> file : active.entrySet()) {
            for (JarNode node : file.getValue().descendantsAndSelf()) {
                // A copy that does not load, or whose selection is undecided, speaks for nothing.
                if (superseded.contains(node) || ambiguous.contains(node))
                    continue;

                for (ModInfo mod : node.getMods()) {
                    for (ModDependency dependency : mod.getDependencies()) {
                        // The launcher runs the client, so server-only declarations do not apply.
                        if (dependency.side() == DependencySide.SERVER)
                            continue;

                        switch (dependency.kind()) {
                            case INCOMPATIBLE, DISCOURAGED -> addConflict(
                                    conflicts, conflictIndices, file.getKey(), mod, dependency, superseded,
                                    ambiguous);
                            default -> issues.add(evaluate(file.getKey(), node, mod, dependency, superseded, ambiguous));
                        }
                    }
                }
            }
        }

        this.issues = List.copyOf(issues);
        this.problems = issues.stream().filter(DependencyIssue::isProblem).toList();
        this.conflicts = List.copyOf(conflicts);
    }

    /// Returns the index of a scan that found no mod.
    public static ModRelationIndex empty() {
        return EMPTY;
    }

    /// Returns a builder that checks dependencies against the given game version.
    public static Builder builder(@Nullable String gameVersion) {
        return new Builder(gameVersion);
    }

    /// Returns a builder that checks dependencies against no game version.
    public static Builder builder() {
        return builder(null);
    }

    /// Returns the game version the index was built for, or `null` when it is unknown.
    public @Nullable String getGameVersion() {
        return gameVersion;
    }

    /// Returns whether every scanned file could be read.
    ///
    /// A false value means the index may be missing mods, so callers should present its verdicts as
    /// provisional.
    public boolean isComplete() {
        return complete;
    }

    /// Returns the active files that were parsed, in scan order.
    public @Unmodifiable List<Path> getFiles() {
        return files;
    }

    /// Returns every dependency of every installed mod, satisfied or not.
    public @Unmodifiable List<DependencyIssue> getIssues() {
        return issues;
    }

    /// Returns the required dependencies the instance cannot satisfy.
    public @Unmodifiable List<DependencyIssue> getProblems() {
        return problems;
    }

    /// Returns the mods installed together that refuse or discourage the combination.
    public @Unmodifiable List<ModConflict> getConflicts() {
        return conflicts;
    }

    /// Returns the mods that one installed file embeds several times.
    public @Unmodifiable List<MultiVersionBundle> getBundles() {
        return bundles;
    }

    /// Returns the required dependencies that the given files satisfy for other files.
    ///
    /// This is what a confirmation needs before disabling or deleting files: the returned issues
    /// name the mods that would lose a requirement.
    public @Unmodifiable List<DependencyIssue> getDependents(@Unmodifiable Set<Path> files) {
        if (files.isEmpty())
            return List.of();

        return issues.stream()
                .filter(issue -> issue.dependency().kind() == DependencyKind.REQUIRED)
                .filter(issue -> issue.status().isSatisfied())
                .filter(issue -> issue.providerFile() != null && files.contains(issue.providerFile()))
                .filter(issue -> !files.contains(issue.file()))
                .toList();
    }

    /// Evaluates one dependency against the installed mods.
    private DependencyIssue evaluate(Path file, JarNode node, ModInfo declaring, ModDependency dependency,
                                     Set<JarNode> superseded, Set<JarNode> ambiguous) {
        Resolution resolution = resolve(file, declaring, dependency, superseded, ambiguous);
        return new DependencyIssue(file, node.getPath(), declaring, dependency,
                resolution.status(), resolution.file(), resolution.version());
    }

    /// Decides what the instance does about the dependency of the given mod.
    private Resolution resolve(Path file, ModInfo declaring, ModDependency dependency,
                               Set<JarNode> superseded, Set<JarNode> ambiguous) {
        String modId = dependency.modId();

        if (MINECRAFT.equalsIgnoreCase(modId)) {
            DependencyStatus status = switch (VersionRangeMatcher.check(dependency.versionRange(), gameVersion)) {
                case SATISFIED -> DependencyStatus.SATISFIED_BY_INSTALLED;
                case NOT_SATISFIED -> DependencyStatus.VERSION_MISMATCH;
                case UNKNOWN -> DependencyStatus.UNCHECKED;
            };
            return new Resolution(status, null, gameVersion);
        }

        // Loader and runtime versions are not something the launcher can verify.
        if (PLATFORM_IDS.contains(modId.toLowerCase(Locale.ROOT)))
            return new Resolution(DependencyStatus.UNCHECKED, null, null);

        Provider best = null;
        Match bestMatch = Match.UNKNOWN;
        boolean bestInFile = false;
        boolean impossible = false;

        for (Provider candidate : providers.providers(LoaderFamily.of(declaring.getLoader()), modId)) {
            if (candidate.mod() == declaring)
                continue;
            if (superseded.contains(candidate.node()))
                continue;
            if (ambiguous.contains(candidate.node())) {
                impossible = true;
                continue;
            }

            Match match = VersionRangeMatcher.check(dependency.versionRange(), candidate.mod().getVersion());
            boolean inFile = candidate.file().equals(file);
            if (best == null || isPreferred(match, inFile, candidate, bestMatch, bestInFile, best)) {
                best = candidate;
                bestMatch = match;
                bestInFile = inFile;
            }
        }

        if (best == null) {
            if (impossible)
                return new Resolution(DependencyStatus.UNCHECKED, null, null);
            if (providers.providesInOtherFamily(LoaderFamily.of(declaring.getLoader()), modId))
                return new Resolution(DependencyStatus.LOADER_MISMATCH, null, null);
            return new Resolution(DependencyStatus.MISSING, null, null);
        }

        DependencyStatus status = switch (bestMatch) {
            case SATISFIED -> bestInFile
                    ? DependencyStatus.SATISFIED_IN_FILE
                    : DependencyStatus.SATISFIED_BY_INSTALLED;
            case NOT_SATISFIED -> DependencyStatus.VERSION_MISMATCH;
            case UNKNOWN -> DependencyStatus.UNCHECKED;
        };
        return new Resolution(status, best.file(), best.mod().getVersion());
    }

    /// Returns whether the candidate serves the dependency better than the current best one.
    ///
    /// A compatible version wins over an unreadable one, which wins over an incompatible one; then a
    /// provider embedded in the declaring file wins, since that is the copy the loader actually sees.
    private static boolean isPreferred(Match match, boolean inFile, Provider candidate,
                                       Match bestMatch, boolean bestInFile, Provider best) {
        int comparison = Integer.compare(rank(match), rank(bestMatch));
        if (comparison != 0)
            return comparison < 0;

        if (inFile != bestInFile)
            return inFile;

        comparison = Integer.compare(candidate.node().getDepth(), best.node().getDepth());
        return comparison != 0 ? comparison < 0 : candidate.order() < best.order();
    }

    /// Ranks a match from most to least preferable.
    private static int rank(Match match) {
        return switch (match) {
            case SATISFIED -> 0;
            case UNKNOWN -> 1;
            case NOT_SATISFIED -> 2;
        };
    }

    /// Records the conflict the dependency declares, if the target is installed and applies.
    private void addConflict(List<ModConflict> conflicts, Map<String, Integer> indices, Path file, ModInfo declaring,
                             ModDependency dependency, Set<JarNode> superseded, Set<JarNode> ambiguous) {
        Provider target = null;
        for (Provider candidate : providers.providers(LoaderFamily.of(declaring.getLoader()), dependency.modId())) {
            if (candidate.mod() == declaring)
                continue;
            // A copy that does not load, or whose selection is undecided, is not an installed mod.
            if (superseded.contains(candidate.node()) || ambiguous.contains(candidate.node()))
                continue;
            if (target == null || candidate.order() < target.order())
                target = candidate;
        }
        if (target == null)
            return;

        // A conflict restricted to a range only applies when the installed version lies in it; an
        // unreadable range is left alone rather than guessed at.
        if (dependency.versionRange() != null
                && VersionRangeMatcher.check(dependency.versionRange(), target.mod().getVersion()) != Match.SATISFIED)
            return;

        String first = file + "|" + declaring.getId();
        String second = target.file() + "|" + target.mod().getId();
        String key = first.compareTo(second) <= 0 ? first + " || " + second : second + " || " + first;

        Integer existing = indices.get(key);
        if (existing == null) {
            indices.put(key, conflicts.size());
            conflicts.add(new ModConflict(file, declaring, target.file(), target.mod(), dependency.kind()));
            return;
        }

        // Both sides declare the pair, so only the stronger kind is kept.
        ModConflict conflict = conflicts.get(existing);
        if (conflict.kind() == DependencyKind.DISCOURAGED && dependency.kind() == DependencyKind.INCOMPATIBLE)
            conflicts.set(existing, new ModConflict(conflict.declaringFile(), conflict.declaringMod(),
                    conflict.targetFile(), conflict.targetMod(), dependency.kind()));
    }

    /// Creates a set that compares jars by identity, as the same tree shares one instance per jar.
    private static Set<JarNode> newIdentitySet() {
        return Collections.newSetFromMap(new IdentityHashMap<>());
    }

    /// A scanned file and the tree parsed from it.
    ///
    /// @param file the installed file
    /// @param active whether the loader loads the file
    /// @param jar the parsed tree, or `null` when the file could not be read
    @NotNullByDefault
    private record Entry(Path file, boolean active, @Nullable JarNode jar) {
    }

    /// What the instance does about one dependency.
    ///
    /// @param status the verdict
    /// @param file the file providing it, or `null` when nothing does or the game does
    /// @param version the version of the provider, or `null` when there is none
    @NotNullByDefault
    private record Resolution(DependencyStatus status, @Nullable Path file, @Nullable String version) {
    }

    /// Collects the files of one scan.
    @NotNullByDefault
    public static final class Builder {
        /// The game version dependencies are checked against.
        private final @Nullable String gameVersion;
        /// The scanned files, in scan order.
        private final List<Entry> entries = new ArrayList<>();

        private Builder(@Nullable String gameVersion) {
            this.gameVersion = gameVersion;
        }

        /// Adds an installed file.
        ///
        /// Passing `null` for the tree marks the file unreadable, which keeps
        /// [ModRelationIndex#isComplete()] from becoming `true`.
        ///
        /// @param file the installed file
        /// @param active whether the loader loads it
        /// @param jar the tree parsed from it, or `null` when it could not be read
        public Builder file(Path file, boolean active, @Nullable JarNode jar) {
            entries.add(new Entry(Objects.requireNonNull(file), active, jar));
            return this;
        }

        /// Builds the snapshot.
        public ModRelationIndex build() {
            return new ModRelationIndex(this);
        }
    }
}
