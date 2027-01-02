// SPDX-FileCopyrightText: Copyright (C) 2025 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.gradle.javafx;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.jna.Platform;
import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.api.Task;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/// Configures JavaFX dependencies for Gradle and generates the launcher's dependency manifest.
///
/// @author Glavo
@NotNullByDefault
public final class JavaFXUtils {
    /// Module suffixes in manifest order.
    public static final String @Unmodifiable [] MODULES = {"base", "graphics", "controls"};

    /// Adds the newest compatible entry for the build JVM when JavaFX is absent from Gradle's class path.
    private static void addDependencies(Project rootProject) {
        try {
            Class.forName("javafx.application.Application", false, JavaFXUtils.class.getClassLoader());
            return;
        } catch (Throwable ignored) {
        }

        String os;
        if (Platform.isWindows())
            os = "windows";
        else if (Platform.isMac())
            os = "macos";
        else if (Platform.isLinux())
            os = "linux";
        else if (Platform.isFreeBSD())
            os = "freebsd";
        else
            return;

        String arch;
        if (Platform.isIntel())
            arch = Platform.is64Bit() ? "x86_64" : "x86";
        else if (Platform.isARM())
            arch = Platform.is64Bit() ? "arm64" : "arm32";
        else if (Platform.isLoongArch() && Platform.is64Bit())
            arch = "loongarch64";
        else if (Platform.isRISCV())
            arch = "riscv64";
        else
            return;

        @Nullable JavaFXPlatform platform = JavaFXPlatform.ALL.get(os + "-" + arch);
        if (platform == null)
            return;

        Map.@Nullable Entry<Integer, String> entry = platform.getVersions().floorEntry(Runtime.version().feature());
        if (entry == null)
            return;

        @Nullable String classifier = platform.getClassifier();
        rootProject.subprojects(project -> {
            for (String module : MODULES) {
                String dependency = platform.getGroupId() + ":javafx-" + module + ":" + entry.getValue()
                        + (classifier == null ? "" : ":" + classifier);
                project.getDependencies().add("compileOnly", dependency);
                project.getDependencies().add("testImplementation", dependency);
            }
        });
    }

    /// Fetches Maven Central checksums and writes the manifest keyed by platform and minimum Java version.
    private static void generateOpenJFXDependencies(Task task) {
        JsonObject dependenciesJson = new JsonObject();
        JavaFXPlatform.ALL.forEach((name, platform) -> {
            JsonObject platformJson = new JsonObject();
            platform.getVersions().forEach((javaVersion, version) -> {
                JsonArray modulesJson = new JsonArray();

                for (String module : MODULES) {
                    JsonObject moduleJson = new JsonObject();
                    moduleJson.addProperty("module", "javafx." + module);
                    moduleJson.addProperty("groupId", platform.getGroupId());
                    moduleJson.addProperty("artifactId", "javafx-" + module);
                    moduleJson.addProperty("version", version);
                    if (platform.getClassifier() != null)
                        moduleJson.addProperty("classifier", platform.getClassifier());

                    String shaUrl = "https://repo1.maven.org/maven2/" + platform.getJarPath(module, version) + ".sha1";
                    task.getLogger().info("Fetching {}", shaUrl);
                    try (InputStream stream = new URI(shaUrl).toURL().openStream()) {
                        moduleJson.addProperty("sha1", new String(stream.readAllBytes(), StandardCharsets.UTF_8).trim());
                    } catch (IOException | URISyntaxException e) {
                        throw new GradleException("Failed to fetch sha from " + shaUrl, e);
                    }

                    modulesJson.add(moduleJson);
                }

                platformJson.add(javaVersion.toString(), modulesJson);
            });
            dependenciesJson.add(name, platformJson);
        });

        Path outputFile = task.getProject().getRootProject().file("HMCL/src/main/resources/assets/openjfx-dependencies.json").toPath().toAbsolutePath().normalize();
        try {
            Files.createDirectories(outputFile.getParent());
            Files.writeString(outputFile, new GsonBuilder().setPrettyPrinting().create().toJson(dependenciesJson));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// Requests the beginning of each configured JAR from the mirror, ignoring I/O failures.
    private static void preTouchOpenJFXDependencies(Task task) {
        String mirrorRepo = "https://mirrors.cloud.tencent.com/nexus/repository/maven-public";

        JavaFXPlatform.ALL.values().forEach(platform -> {
            platform.getVersions().values().forEach(version -> {
                for (String module : MODULES) {
                    String jarUrl = mirrorRepo + "/" + platform.getJarPath(module, version);
                    task.getLogger().info("Fetching {}", jarUrl);
                    try (InputStream stream = new URI(jarUrl).toURL().openStream()) {
                        stream.readNBytes(128);
                    } catch (IOException ignored) {
                    } catch (URISyntaxException e) {
                        throw new GradleException("Failed to fetch jar from " + jarUrl, e);
                    }
                }
            });
        });
    }

    /// Configures JavaFX for the subprojects and registers the manifest and mirror tasks on the root project.
    public static void register(Project rootProject) {
        addDependencies(rootProject);

        rootProject.getTasks().register("generateOpenJFXDependencies", task -> task.doLast(JavaFXUtils::generateOpenJFXDependencies));
        rootProject.getTasks().register("preTouchOpenJFXDependencies", task -> task.doLast(JavaFXUtils::preTouchOpenJFXDependencies));
    }
}
