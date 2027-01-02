// SPDX-FileCopyrightText: Copyright (C) 2022 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download.quilt;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.UnsupportedInstallationException;
import org.jackhuang.hmcl.download.game.GameLibrariesTask;
import org.jackhuang.hmcl.game.*;
import org.jackhuang.hmcl.task.GetTask;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.util.gson.JsonSerializable;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.*;

import static org.jackhuang.hmcl.download.UnsupportedInstallationException.FABRIC_NOT_COMPATIBLE_WITH_FORGE;

/// Builds a Quilt loader patch from remote launch metadata. Quilt should be installed first.
///
/// @author huangyuhui
@NotNullByDefault
public final class QuiltInstallTask extends Task<GameInstancePatch> {

    /// Provides repository and download services for the installation.
    private final DefaultDependencyManager dependencyManager;
    /// Manifest of the target instance.
    private final GameInstanceManifest manifest;
    /// Selected Quilt version.
    private final QuiltRemoteVersion remote;

    /// Creates an installation task for the selected Quilt loader version.
    public QuiltInstallTask(DefaultDependencyManager dependencyManager, GameInstanceManifest manifest, QuiltRemoteVersion remoteVersion) {
        this.dependencyManager = dependencyManager;
        this.manifest = manifest;
        this.remote = remoteVersion;
    }

    /// Reads the loader metadata and returns its patch after attempting to download the required libraries.
    @Override
    public GameInstancePatch execute(TaskExecutionContext context) throws Exception {
        if (!Objects.equals(GameComponentAnalyzer.VANILLA_MAIN, manifest.mainClass()))
            throw new UnsupportedInstallationException(FABRIC_NOT_COMPATIBLE_WITH_FORGE);

        GetTask launchMetaTask = new GetTask(dependencyManager.getDownloadProvider().getDownloadCandidates(remote));
        launchMetaTask.setCacheRepository(dependencyManager.getCacheRepository());
        GameInstancePatch patch = getPatch(JsonUtils.GSON.fromJson(context.run(launchMetaTask), QuiltInfo.class), remote.getSelfVersion());

        context.tryRun(new GameLibrariesTask(dependencyManager, manifest, true, patch.getLibraries()));
        return patch;
    }

    /// Creates the Quilt patch represented by the installer metadata.
    private static GameInstancePatch getPatch(QuiltInfo quiltInfo, String loaderVersion) {
        JsonObject launcherMeta = quiltInfo.launcherMeta;
        Arguments arguments = new Arguments();

        String mainClass;
        if (!launcherMeta.get("mainClass").isJsonObject()) {
            mainClass = launcherMeta.get("mainClass").getAsString();
        } else {
            mainClass = launcherMeta.get("mainClass").getAsJsonObject().get("client").getAsString();
        }

        if (launcherMeta.has("launchwrapper")) {
            String clientTweaker = launcherMeta.get("launchwrapper").getAsJsonObject().get("tweakers").getAsJsonObject().get("client").getAsJsonArray().get(0).getAsString();
            arguments = arguments.addGameArguments("--tweakClass", clientTweaker);
        }

        JsonObject librariesObject = launcherMeta.getAsJsonObject("libraries");
        List<Library> libraries = new ArrayList<>();

        // "common, server" is hard coded in fabric installer.
        // Don't know the purpose of ignoring client libraries.
        for (String side : new String[]{"common", "server"}) {
            for (JsonElement element : librariesObject.getAsJsonArray(side)) {
                libraries.add(JsonUtils.GSON.fromJson(element, Library.class));
            }
        }

        // libraries.add(new Library(Artifact.fromDescriptor(quiltInfo.hashed.maven), getMavenRepositoryByGroup(quiltInfo.hashed.maven), null));
        if (quiltInfo.intermediary != null) {
            libraries.add(new Library(Artifact.fromDescriptor(quiltInfo.intermediary.maven), getMavenRepositoryByGroup(quiltInfo.intermediary.maven), null));
        }
        libraries.add(new Library(Artifact.fromDescriptor(quiltInfo.loader.maven), getMavenRepositoryByGroup(quiltInfo.loader.maven), null));

        return new GameInstancePatch(GameComponentType.QUILT.getPatchId(), loaderVersion, GameInstancePatch.PRIORITY_LOADER, arguments, mainClass, libraries);
    }

    /// Returns the repository URL for the artifact group, defaulting to the Fabric repository.
    private static String getMavenRepositoryByGroup(String maven) {
        Artifact artifact = Artifact.fromDescriptor(maven);
        switch (artifact.getGroup()) {
            case "net.fabricmc":
                return "https://maven.fabricmc.net/";
            case "org.quiltmc":
                return "https://maven.quiltmc.org/repository/release/";
            default:
                return "https://maven.fabricmc.net/";
        }
    }

    /// Launch metadata for a Quilt loader and its mappings.
    @JsonSerializable
    @NotNullByDefault
    public static class QuiltInfo {
        /// Loader artifact and release information.
        private final LoaderInfo loader;
        /// Hashed mappings, or `null` if absent.
        private final @Nullable IntermediaryInfo hashed;
        /// Intermediary mappings, or `null` if absent.
        private final @Nullable IntermediaryInfo intermediary;
        /// Launch settings and libraries supplied by the loader.
        private final JsonObject launcherMeta;

        /// Creates a metadata description retaining the supplied launch settings.
        public QuiltInfo(LoaderInfo loader, @Nullable IntermediaryInfo hashed, @Nullable IntermediaryInfo intermediary, JsonObject launcherMeta) {
            this.loader = loader;
            this.hashed = hashed;
            this.intermediary = intermediary;
            this.launcherMeta = launcherMeta;
        }

        /// Returns the loader artifact and build information.
        public LoaderInfo getLoader() {
            return loader;
        }

        /// Returns the hashed mappings, or `null` if absent.
        public @Nullable IntermediaryInfo getHashed() {
            return hashed;
        }

        /// Returns the intermediary mappings, or `null` if absent.
        public @Nullable IntermediaryInfo getIntermediary() {
            return intermediary;
        }

        /// Returns the mutable launch settings object held by this description.
        public JsonObject getLauncherMeta() {
            return launcherMeta;
        }
    }

    /// Identifies a loader artifact and its build.
    @JsonSerializable
    @NotNullByDefault
    public static class LoaderInfo {
        /// Version separator reported by the loader metadata.
        private final String separator;
        /// Loader build number.
        private final int build;
        /// Maven coordinates of the artifact.
        private final String maven;
        /// Version string reported for the artifact.
        private final String version;
        /// Whether the metadata marks this version as stable.
        private final boolean stable;

        /// Creates a loader description from its build and artifact metadata.
        public LoaderInfo(String separator, int build, String maven, String version, boolean stable) {
            this.separator = separator;
            this.build = build;
            this.maven = maven;
            this.version = version;
            this.stable = stable;
        }

        /// Returns the version separator from the loader metadata.
        public String getSeparator() {
            return separator;
        }

        /// Returns the loader build number.
        public int getBuild() {
            return build;
        }

        /// Returns the Maven coordinates of the artifact.
        public String getMaven() {
            return maven;
        }

        /// Returns the version string reported for this artifact.
        public String getVersion() {
            return version;
        }

        /// Returns whether the metadata marks this version as stable.
        public boolean isStable() {
            return stable;
        }
    }

    /// Identifies a mappings artifact used by the loader.
    @JsonSerializable
    @NotNullByDefault
    public static class IntermediaryInfo {
        /// Maven coordinates of the artifact.
        private final String maven;
        /// Version string reported for the artifact.
        private final String version;

        /// Creates a mappings description from the artifact metadata.
        public IntermediaryInfo(String maven, String version) {
            this.maven = maven;
            this.version = version;
        }

        /// Returns the Maven coordinates of the artifact.
        public String getMaven() {
            return maven;
        }

        /// Returns the version string reported for this artifact.
        public String getVersion() {
            return version;
        }
    }
}
