// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.game;

import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.versioning.VersionNumber;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/// Launch-manifest library and argument adjustments used at resolve time and launch time.
///
/// Loader-specific argument repairs run later via
/// [#repairForLaunch(GameInstanceManifest)] (for example from `LauncherHelper`) and do not depend on
/// the installed filesystem. Path-sensitive BootstrapLauncher ignore-list fixes remain in
/// `DefaultLauncher`.
@NotNullByDefault
public final class LaunchManifestNormalizer {
    /// The OSHI version from which shared hardware interfaces moved from `oshi-core*` into `oshi-common`.
    private static final VersionNumber OSHI_SPLIT_VERSION = VersionNumber.asVersion("6.12.0");

    /// Prevents construction of this utility class.
    private LaunchManifestNormalizer() {
    }

    /// Applies loader-specific argument and library repairs for one launch attempt.
    ///
    /// Expects a structurally resolved launch manifest. Builds a single [GameComponentAnalyzer] for
    /// the whole repair. The input is unchanged.
    ///
    /// @param manifest the launch manifest to repair
    /// @return the repaired launch manifest
    /// @throws IllegalArgumentException if the manifest still contains inheritance or pending patches
    public static GameInstanceManifest repairForLaunch(GameInstanceManifest manifest) {
        if (manifest.inheritsFrom() != null || !manifest.getPatches().isEmpty()) {
            throw new IllegalArgumentException("Launch manifest must be structurally resolved");
        }

        GameComponentAnalyzer analyzer = GameComponentAnalyzer.analyze(manifest, null);
        GameInstanceManifest repaired = uniqueLibraries(manifest);
        @Nullable String mainClass = repaired.mainClass();

        if (GameComponentAnalyzer.LAUNCH_WRAPPER_MAIN.equals(mainClass)) {
            // LaunchWrapper era (Forge/LiteLoader/OptiFine on 1.12 and earlier, and mixed stacks).
            repaired = repairLaunchWrapper(repaired, analyzer, true);
            if (GameComponentAnalyzer.MOD_LAUNCHER_MAIN.equals(repaired.mainClass())) {
                // OptiFine + ModLauncher may promote mainClass off LaunchWrapper.
                repaired = repairModLauncher(repaired, analyzer);
            }
        } else if (GameComponentAnalyzer.MOD_LAUNCHER_MAIN.equals(mainClass)) {
            // Forge 1.13+ with OptiFine on ModLauncher.
            repaired = repairModLauncher(repaired, analyzer);
        } else if (GameComponentAnalyzer.BOOTSTRAP_LAUNCHER_MAIN.equals(mainClass)) {
            // Forge / NeoForge 1.17+ BootstrapLauncher ignore-list form that does not need the
            // installed filesystem (path-sensitive fixes for older BootstrapLauncher run in
            // DefaultLauncher when building the process command).
            repaired = repairBootstrapLauncher(repaired, analyzer);
        }

        if (analyzer.has(GameComponentType.NEO_FORGE))
            repaired = removeLaunchWrapperTweakers(repaired);

        if (analyzer.has(GameComponentType.LEGACY_FABRIC)) {
            // LegacyFabric adds higher-version ASM dependencies such as org.ow2.asm:asm,
            // which conflict with the original org.ow2.asm:asm-all and cause launch failure.
            repaired = repairDuplicateAsm(repaired, analyzer);
        }

        // Vanilla and Fabric/Quilt need no loader-specific argument repair here.
        return removeLegacyLog4jPatch(repaired);
    }

    /// Repairs LaunchWrapper tweak-class configuration.
    ///
    /// Installing Forge can replace the full game argument list in the version JSON, which drops
    /// LiteLoader and OptiFine tweakers. Compatible tweak classes are re-inserted in deterministic
    /// order when still required.
    private static GameInstanceManifest repairLaunchWrapper(
            GameInstanceManifest manifest,
            GameComponentAnalyzer analyzer,
            boolean reorderTweakClass) {
        GameInstanceLibraryBuilder builder = new GameInstanceLibraryBuilder(manifest);
        @Nullable String mainClass = null;

        // Re-add LiteLoader tweaker when Forge overwrote the argument list (unless ModLauncher is in use).
        if (analyzer.has(GameComponentType.LITELOADER) && !analyzer.hasForgeModLauncher()) {
            builder.replaceTweakClass(
                    GameComponentAnalyzer.LITELOADER_TWEAKER,
                    GameComponentAnalyzer.LITELOADER_TWEAKER,
                    !reorderTweakClass,
                    reorderTweakClass);
        } else {
            builder.removeTweakClass(GameComponentAnalyzer.LITELOADER_TWEAKER);
        }

        if (analyzer.has(GameComponentType.OPTIFINE)) {
            if (!analyzer.has(GameComponentType.LITELOADER) && !analyzer.has(GameComponentType.FORGE)) {
                // Standalone OptiFine uses the plain OptiFine tweaker.
                if (builder.hasTweakClass(GameComponentAnalyzer.OPTIFINE_TWEAKERS.get(1))) {
                    builder.replaceTweakClass(
                            GameComponentAnalyzer.OPTIFINE_TWEAKERS.get(1),
                            GameComponentAnalyzer.OPTIFINE_TWEAKERS.get(0),
                            !reorderTweakClass,
                            reorderTweakClass);
                }
            } else if (analyzer.hasForgeModLauncher()) {
                // Prefer ModLauncher over LaunchWrapper when both are present.
                mainClass = GameComponentAnalyzer.MOD_LAUNCHER_MAIN;
                for (String optiFineTweaker : GameComponentAnalyzer.OPTIFINE_TWEAKERS) {
                    builder.removeTweakClass(optiFineTweaker);
                }
            } else if (builder.hasTweakClass(GameComponentAnalyzer.OPTIFINE_TWEAKERS.get(0))) {
                // With Forge or LiteLoader, OptiFine's Forge tweaker is required.
                builder.replaceTweakClass(
                        GameComponentAnalyzer.OPTIFINE_TWEAKERS.get(0),
                        GameComponentAnalyzer.OPTIFINE_TWEAKERS.get(1),
                        !reorderTweakClass,
                        reorderTweakClass);
            }
        } else {
            for (String optiFineTweaker : GameComponentAnalyzer.OPTIFINE_TWEAKERS) {
                builder.removeTweakClass(optiFineTweaker);
            }
        }

        boolean hasForge = analyzer.has(GameComponentType.FORGE);
        boolean hasModLauncher = analyzer.hasForgeModLauncher();
        for (String forgeTweaker : GameComponentAnalyzer.FORGE_TWEAKERS) {
            if (!hasForge) {
                builder.removeTweakClass(forgeTweaker);
            } else if (!hasModLauncher && builder.hasTweakClass(forgeTweaker)) {
                builder.replaceTweakClass(
                        forgeTweaker,
                        forgeTweaker,
                        !reorderTweakClass,
                        reorderTweakClass);
            }
        }

        GameInstanceManifest repaired = builder.build();
        return mainClass == null ? repaired : repaired.withMainClass(mainClass);
    }

    /// Adds the transformer discovery service required by Forge and OptiFine on ModLauncher.
    private static GameInstanceManifest repairModLauncher(
            GameInstanceManifest manifest,
            GameComponentAnalyzer analyzer) {
        if (!analyzer.has(GameComponentType.FORGE) || !analyzer.has(GameComponentType.OPTIFINE)) {
            return manifest;
        }

        GameInstanceLibraryBuilder builder = new GameInstanceLibraryBuilder(manifest);
        Library transformerDiscoveryService = new Library(
                new Artifact("org.jackhuang.hmcl", "transformer-discovery-service", "1.0"));
        boolean servicePresent = manifest.getLibraries().stream()
                .anyMatch(library -> library.is("org.jackhuang.hmcl", "transformer-discovery-service"));

        manifest.getLibraries().stream()
                .filter(library -> library.is("optifine", "OptiFine"))
                .findAny()
                .ifPresent(optiFine -> {
                    String candidateArgument =
                            "-Dhmcl.transformer.candidates=${library_directory}/" + optiFine.getPath();
                    List<Argument> jvmArguments = builder.getMutableJvmArguments();
                    if (jvmArguments.stream().noneMatch(argument -> candidateArgument.equals(argument.toString()))) {
                        jvmArguments.add(new StringArgument(candidateArgument));
                    }
                    if (!servicePresent) {
                        builder.addLibrary(transformerDiscoveryService);
                    }
                });

        return builder.build();
    }

    /// Repairs the filesystem-independent BootstrapLauncher ignore-list form.
    ///
    /// BootstrapLauncher 0.1.17 and newer apply `ignoreList` only to the file name of each classpath
    /// entry, so it is enough to ensure the primary jar name is listed. Older versions match
    /// substrings against full paths and are repaired in `DefaultLauncher` using the launch-time
    /// library classpath.
    private static GameInstanceManifest repairBootstrapLauncher(
            GameInstanceManifest manifest,
            GameComponentAnalyzer analyzer) {
        // Fix wrong configurations when launching 1.17+ with Forge / NeoForge.
        if (!analyzer.has(GameComponentType.FORGE) && !analyzer.has(GameComponentType.NEO_FORGE)) {
            return manifest;
        }

        if (Optional.ofNullable(analyzer.getBootstrapVersion())
                .filter(version -> VersionNumber.compare(version, "0.1.17") >= 0)
                .isEmpty()) {
            return manifest;
        }

        // bootstraplauncher 0.1.17+ only applies ignoreList to classpath file names, so only the
        // primary jar name needs to be fixed here.
        GameInstanceLibraryBuilder builder = new GameInstanceLibraryBuilder(manifest);
        List<Argument> jvmArguments = builder.getMutableJvmArguments();
        for (int i = 0; i < jvmArguments.size(); i++) {
            Argument argument = jvmArguments.get(i);
            if (argument instanceof StringArgument) {
                String value = argument.toString();
                if (value.startsWith("-DignoreList=")
                        && !containsCommaSeparatedValue(
                        value.substring("-DignoreList=".length()), "${primary_jar_name}")) {
                    jvmArguments.set(i, new StringArgument(value + ",${primary_jar_name}"));
                }
            }
        }
        return builder.build();
    }

    /// Removes loader tweak classes that NeoForge cannot consume.
    private static GameInstanceManifest removeLaunchWrapperTweakers(GameInstanceManifest manifest) {
        GameInstanceLibraryBuilder builder = new GameInstanceLibraryBuilder(manifest);
        List<String> tweakers = new ArrayList<>(GameComponentAnalyzer.FORGE_TWEAKERS);
        tweakers.addAll(GameComponentAnalyzer.OPTIFINE_TWEAKERS);
        tweakers.add(GameComponentAnalyzer.LITELOADER_TWEAKER);
        if (tweakers.stream().noneMatch(builder::hasTweakClass))
            return manifest;
        tweakers.forEach(builder::removeTweakClass);
        return builder.build();
    }

    /// LegacyFabric adds higher-version ASM dependencies such as org.ow2.asm:asm,
    /// which conflict with the original org.ow2.asm:asm-all and cause launch failure.
    private static GameInstanceManifest repairDuplicateAsm(GameInstanceManifest manifest, GameComponentAnalyzer analyzer) {
        if (!analyzer.has(GameComponentType.LEGACY_FABRIC)) {
            return manifest;
        }

        List<Library> libraries = manifest.getLibraries();

        boolean hasAsm = libraries.stream().anyMatch(it -> it.is("org.ow2.asm", "asm"));
        return hasAsm
                ? manifest.withLibraries(libraries.stream().filter(it -> !it.is("org.ow2.asm", "asm-all")).toList())
                : manifest;
    }

    /// Returns whether a comma-separated list contains the exact requested value.
    private static boolean containsCommaSeparatedValue(String values, String target) {
        for (String value : values.split(",")) {
            if (target.equals(value)) {
                return true;
            }
        }
        return false;
    }

    /// Removes the obsolete HMCL Log4j patch formerly prepended to affected manifests.
    ///
    /// HMCL once injected `log4j-patch` to mitigate the Log4j vulnerability. The launcher now
    /// rewrites `log4j2.xml` instead, so the leftover library entry is dropped.
    private static GameInstanceManifest removeLegacyLog4jPatch(GameInstanceManifest manifest) {
        List<Library> libraries = manifest.getLibraries();
        if (libraries.isEmpty()) {
            return manifest;
        }

        Library library = libraries.get(0);
        if ("org.glavo".equals(library.groupId())
                && ("log4j-patch".equals(library.artifactId())
                || "log4j-patch-beta9".equals(library.artifactId()))
                && "1.0".equals(library.version())) {
            return manifest.withLibraries(libraries.subList(1, libraries.size()));
        }
        return manifest;
    }

    /// Removes redundant library declarations for the current environment.
    ///
    /// Declarations that do not apply to the current environment are kept unchanged. Active
    /// entries with the same group, artifact, classifier, extension, and native status collapse
    /// into one slot at their first occurrence, keeping the highest version (or the entry with
    /// richer download and integrity metadata when versions compare equal). Active legacy
    /// coordinates (such as renamed JARs or LWJGL 2 artifacts superseded by LWJGL 3) are then
    /// dropped when the current environment selects a matching successor JAR of equal or greater
    /// version.
    private static GameInstanceManifest uniqueLibraries(GameInstanceManifest manifest) {
        List<Library> original = manifest.getLibraries();
        if (original.size() <= 1) {
            return manifest;
        }

        List<Library> libraries = new ArrayList<>(original.size());
        Map<LibraryKey, ActiveLibrary> activeByKey = new HashMap<>();
        boolean modified = false;

        for (Library library : original) {
            if (!library.appliesToCurrentEnvironment()) {
                libraries.add(library);
                continue;
            }

            LibraryKey key = LibraryKey.of(library);
            VersionNumber version = VersionNumber.asVersion(library.version());
            @Nullable ActiveLibrary existing = activeByKey.get(key);
            if (existing == null) {
                activeByKey.put(key, new ActiveLibrary(libraries.size(), version));
                libraries.add(library);
                continue;
            }

            modified = true;
            int comparison = version.compareTo(existing.version());
            if (comparison > 0 || (comparison == 0 && hasRicherMetadata(library, libraries.get(existing.index())))) {
                libraries.set(existing.index(), library);
                activeByKey.put(key, new ActiveLibrary(existing.index(), version));
            }
        }

        // Drop legacy coordinates superseded by an active newer coordinate.
        @Nullable BitSet removed = null;
        for (Map.Entry<LibraryKey, ActiveLibrary> entry : activeByKey.entrySet()) {
            ActiveLibrary active = entry.getValue();
            if (isSuperseded(entry.getKey(), active.version(), activeByKey)) {
                if (removed == null) {
                    removed = new BitSet(libraries.size());
                }
                removed.set(active.index());
                modified = true;
            }
        }

        if (!modified) {
            return manifest;
        }
        if (removed != null) {
            List<Library> filtered = new ArrayList<>(libraries.size() - removed.cardinality());
            for (int i = 0; i < libraries.size(); i++) {
                if (!removed.get(i)) {
                    filtered.add(libraries.get(i));
                }
            }
            libraries = filtered;
        }
        return manifest.withLibraries(libraries);
    }

    /// Returns whether an active library is superseded by another active coordinate in `activeByKey`.
    private static boolean isSuperseded(
            LibraryKey key,
            VersionNumber version,
            Map<LibraryKey, ActiveLibrary> activeByKey) {
        if ("org.lwjgl.lwjgl".equals(key.groupId())) {
            // LWJGL 3 replaces the entire LWJGL 2 artifact group (including platform natives).
            return hasActiveSuccessor(activeByKey, "org.lwjgl", "lwjgl", version, null);
        }

        if (!key.isPlainJar()) {
            return false;
        }

        return switch (key.groupId()) {
            case "com.ibm.icu" -> "icu4j-core-mojang".equals(key.artifactId())
                    && hasActiveSuccessor(activeByKey, "com.ibm.icu", "icu4j", version, null);
            case "net.java.dev.jna" -> "platform".equals(key.artifactId())
                    && hasActiveSuccessor(activeByKey, "net.java.dev.jna", "jna-platform", version, null);
            case "oshi-project" -> "oshi-core".equals(key.artifactId())
                    && (hasActiveSuccessor(activeByKey, "com.github.oshi", "oshi-common", version, null)
                    // From 6.12.0 onward, the shared hardware interfaces reside in oshi-common.
                    || hasActiveSuccessor(activeByKey, "com.github.oshi", "oshi-core", version, OSHI_SPLIT_VERSION)
                    || hasActiveSuccessor(activeByKey, "com.github.oshi", "oshi-core-java11", version, OSHI_SPLIT_VERSION)
                    || hasActiveSuccessor(activeByKey, "com.github.oshi", "oshi-core-java25", version, OSHI_SPLIT_VERSION));
            default -> false;
        };
    }

    /// Returns whether an active plain JAR at `groupId:artifactId` has a version at least `minVersion`
    /// and, when `maxExclusiveVersion` is non-null, strictly below `maxExclusiveVersion`.
    private static boolean hasActiveSuccessor(
            Map<LibraryKey, ActiveLibrary> activeByKey,
            String groupId,
            String artifactId,
            VersionNumber minVersion,
            @Nullable VersionNumber maxExclusiveVersion) {
        @Nullable ActiveLibrary successor = activeByKey.get(LibraryKey.plainJar(groupId, artifactId));
        if (successor == null) {
            return false;
        }
        VersionNumber successorVersion = successor.version();
        return successorVersion.compareTo(minVersion) >= 0
                && (maxExclusiveVersion == null || successorVersion.compareTo(maxExclusiveVersion) < 0);
    }

    /// Returns whether `candidate` provides more complete download and integrity metadata than `current`.
    private static boolean hasRicherMetadata(Library candidate, Library current) {
        return candidate != current && metadataScore(candidate) > metadataScore(current);
    }

    /// Scores how complete a library declaration's download and integrity metadata is.
    private static int metadataScore(Library library) {
        int score = 0;
        @Nullable LibraryDownloadInfo download = library.getRawDownloadInfo();
        if (download != null) {
            score += 1;
            if (StringUtils.isNotBlank(download.getSha1())) {
                score += 8;
            }
            if (StringUtils.isNotBlank(download.getUrl())) {
                score += 4;
            }
            if (download.getSize() > 0) {
                score += 2;
            }
            if (StringUtils.isNotBlank(download.getPath())) {
                score += 1;
            }
        }
        if (StringUtils.isNotBlank(library.url())) {
            score += 2;
        }
        if (library.checksums() != null && !library.checksums().isEmpty()) {
            score += 2;
        }
        if (library.extract() != null) {
            score += 1;
        }
        if (StringUtils.isNotBlank(library.filename())) {
            score += 1;
        }
        if (StringUtils.isNotBlank(library.hint())) {
            score += 1;
        }
        return score;
    }

    /// Identifies a library variant whose active declarations compete by version.
    ///
    /// @param groupId    the Maven group ID
    /// @param artifactId the Maven artifact ID
    /// @param classifier the resolved classifier for the current environment, or `null`
    /// @param extension  the artifact file extension
    /// @param isNative   whether the declaration resolves as a native archive in the current environment
    private record LibraryKey(
            String groupId,
            String artifactId,
            @Nullable String classifier,
            String extension,
            boolean isNative) {
        /// Builds the deduplication key for an active library in the current environment.
        static LibraryKey of(Library library) {
            return new LibraryKey(
                    library.groupId(),
                    library.artifactId(),
                    library.classifier(),
                    library.artifact().getExtension(),
                    library.isNative());
        }

        /// Builds the key for an unclassified, non-native classpath JAR.
        static LibraryKey plainJar(String groupId, String artifactId) {
            return new LibraryKey(groupId, artifactId, null, "jar", false);
        }

        /// Returns whether this key represents an unclassified, non-native classpath JAR.
        boolean isPlainJar() {
            return classifier == null && "jar".equals(extension) && !isNative;
        }
    }

    /// Tracks the list slot and parsed version of the winning active library for a [LibraryKey].
    ///
    /// @param index   the index in the deduplicated library list
    /// @param version the parsed version of the currently selected declaration
    private record ActiveLibrary(int index, VersionNumber version) {
    }
}
