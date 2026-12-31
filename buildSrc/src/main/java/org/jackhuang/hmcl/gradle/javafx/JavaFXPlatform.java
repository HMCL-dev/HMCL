// SPDX-FileCopyrightText: Copyright (C) 2025 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.gradle.javafx;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.util.*;

/// Maps minimum Java feature versions to JavaFX releases for a set of Maven artifacts.
///
/// @author Glavo
@NotNullByDefault
public final class JavaFXPlatform {

    /// Minimum Java feature version for the default JavaFX 21 release.
    public static final int CLASSIC_JAVA_VERSION = 17;
    /// Minimum Java feature version for the default JavaFX 25 release.
    public static final int MODERN_JAVA_VERSION = 23;

    /// Default JavaFX release for Java 17 through 22.
    public static final String CLASSIC_JAVAFX_VERSION = "21.0.13.1";
    /// Default JavaFX release for Java 23 and later.
    public static final String MODERN_JAVAFX_VERSION = "25.0.5.1";

    /// Maven group for upstream OpenJFX artifacts.
    private static final String OFFICIAL_GROUP_ID = "org.openjfx";
    /// Maven group for platform builds published for HMCL.
    private static final String GLAVO_GROUP_ID = "org.glavo.hmcl.openjfx";

    /// Artifact sets in the order in which they appear in the dependency manifest.
    public static final Map<String, JavaFXPlatform> ALL = new LinkedHashMap<>();

    static {

        // Windows
        ALL.put("windows-x86", new JavaFXPlatform("win-x86", OFFICIAL_GROUP_ID, "20.0.2"));
        ALL.put("windows-x86_64", new JavaFXPlatform("win"));
        ALL.put("windows-arm64", new JavaFXPlatform("win", GLAVO_GROUP_ID, "18.0.2+1-arm64"));

        // macOS
        ALL.put("macos-x86_64", new JavaFXPlatform("mac"));
        ALL.put("macos-arm64", new JavaFXPlatform("mac-aarch64"));

        // Linux
        ALL.put("linux-x86_64", new JavaFXPlatform("linux"));
        ALL.put("linux-arm32", new JavaFXPlatform("linux-arm32-monocle", OFFICIAL_GROUP_ID, "21.0.1"));
        ALL.put("linux-arm64", new JavaFXPlatform("linux-aarch64", Map.of(
                CLASSIC_JAVA_VERSION, "21.0.1",
                MODERN_JAVA_VERSION, MODERN_JAVAFX_VERSION
        )));
        ALL.put("linux-loongarch64", new JavaFXPlatform("linux", GLAVO_GROUP_ID, "17.0.8-loongarch64"));
        ALL.put("linux-loongarch64_ow", new JavaFXPlatform("linux", GLAVO_GROUP_ID, "19-ea+10-loongson64"));
        ALL.put("linux-riscv64", new JavaFXPlatform("linux", GLAVO_GROUP_ID, "19.0.2.1-riscv64"));

        // FreeBSD
        ALL.put("freebsd-x86_64", new JavaFXPlatform("freebsd", GLAVO_GROUP_ID, "21.0.11-freebsd"));

        // PureFX
        ALL.put("purefx", new JavaFXPlatform(null, "org.glavo.purefx", Map.of(25, "27.0.1.1-pure.1")));
    }

    /// Maven classifier, or `null` for unclassified artifacts.
    private final @Nullable String classifier;
    /// Maven group shared by the modules.
    private final String groupId;
    /// JavaFX releases ordered by their minimum Java feature version.
    private final @Unmodifiable NavigableMap<Integer, String> versions;

    /// Uses the default OpenJFX releases for the given classifier.
    public JavaFXPlatform(String classifier) {
        this(classifier, OFFICIAL_GROUP_ID, Map.of(
                CLASSIC_JAVA_VERSION, CLASSIC_JAVAFX_VERSION,
                MODERN_JAVA_VERSION, MODERN_JAVAFX_VERSION
        ));
    }

    /// Uses the given OpenJFX releases keyed by minimum Java feature version.
    public JavaFXPlatform(String classifier, Map<Integer, String> versions) {
        this(classifier, OFFICIAL_GROUP_ID, versions);
    }

    /// Uses a single JavaFX release for Java 17 and later.
    public JavaFXPlatform(String classifier, String groupId, String version) {
        this(classifier, groupId, Map.of(CLASSIC_JAVA_VERSION, version));
    }

    /// Copies the mapping from minimum Java feature versions to JavaFX releases.
    ///
    /// @param classifier the Maven classifier, or `null` for unclassified artifacts
    /// @param groupId the Maven group of the modules
    /// @param versions the releases to include in the manifest
    public JavaFXPlatform(@Nullable String classifier, String groupId, Map<Integer, String> versions) {
        this.classifier = classifier;
        this.groupId = groupId;
        this.versions = Collections.unmodifiableNavigableMap(new TreeMap<>(versions));
    }

    /// Returns the Maven classifier, or `null` for unclassified artifacts.
    public @Nullable String getClassifier() {
        return classifier;
    }

    /// Returns the Maven group of the modules.
    public String getGroupId() {
        return groupId;
    }

    /// Returns the unmodifiable mapping from minimum Java feature versions to JavaFX releases.
    public @Unmodifiable NavigableMap<Integer, String> getVersions() {
        return versions;
    }

    /// Returns the repository-relative JAR path for a module suffix such as `base` and a JavaFX release.
    public String getJarPath(String module, String version) {
        String artifact = "javafx-" + module;
        String filename = artifact + "-" + version + (classifier == null ? "" : "-" + classifier) + ".jar";
        return groupId.replace('.', '/') + "/" + artifact + "/" + version + "/" + filename;
    }
}
