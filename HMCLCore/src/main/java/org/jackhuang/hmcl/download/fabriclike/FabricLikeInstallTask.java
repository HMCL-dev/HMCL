// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download.fabriclike;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.jackhuang.hmcl.download.ComponentRemoteVersion;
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

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static org.jackhuang.hmcl.download.UnsupportedInstallationException.FABRIC_NOT_COMPATIBLE_WITH_FORGE;

/// Base task that builds a loader patch from remote launch metadata for Fabric-like loaders
/// (Fabric, Legacy Fabric and Quilt).
///
/// Subclasses supply the component type and any loader-specific Maven repository mapping.
@NotNullByDefault
public abstract class FabricLikeInstallTask extends Task<GameInstancePatch> {

    /// Provides repository and download services for the installation.
    private final DefaultDependencyManager dependencyManager;
    /// Manifest of the target instance.
    private final GameInstanceManifest manifest;
    /// Selected loader version.
    private final ComponentRemoteVersion remote;

    /// Creates an installation task for the selected loader version.
    ///
    /// @throws IllegalArgumentException if `manifest` is not modifiable
    protected FabricLikeInstallTask(DefaultDependencyManager dependencyManager, GameInstanceManifest manifest, ComponentRemoteVersion remoteVersion) {
        if (!manifest.isModifiable()) {
            throw new IllegalArgumentException("Manifest is not modifiable");
        }

        this.dependencyManager = dependencyManager;
        this.manifest = manifest;
        this.remote = remoteVersion;
    }

    /// Reads the loader metadata, validates compatibility and returns its patch after attempting to
    /// download the required libraries.
    @Override
    public GameInstancePatch execute(TaskExecutionContext context) throws Exception {
        if (requiresVanillaMainClass() && !Objects.equals(GameComponentAnalyzer.VANILLA_MAIN, manifest.mainClass()))
            throw new UnsupportedInstallationException(FABRIC_NOT_COMPATIBLE_WITH_FORGE);

        GetTask launchMetaTask = new GetTask(dependencyManager.getDownloadProvider().getDownloadCandidates(remote));
        launchMetaTask.setCacheRepository(dependencyManager.getCacheRepository());
        @Nullable FabricInfo fabricInfo = JsonUtils.GSON.fromJson(context.run(launchMetaTask), FabricInfo.class);
        // Gson can populate null fields despite @NotNullByDefault when the remote JSON is incomplete.
        //noinspection ConstantValue
        if (fabricInfo == null
                || fabricInfo.loader() == null
                || fabricInfo.loader().maven() == null
                || (fabricInfo.intermediary() != null && fabricInfo.intermediary().maven() == null)
                || fabricInfo.launcherMeta() == null)
            throw new IOException(getComponentType() + " metadata is invalid");

        GameInstancePatch patch = getPatch(fabricInfo, remote.getSelfVersion());
        context.tryRun(new GameLibrariesTask(dependencyManager, manifest, true, patch.getLibraries()));
        return patch;
    }

    /// Returns whether the target instance must use the vanilla main class before this loader can be installed.
    protected boolean requiresVanillaMainClass() {
        return true;
    }

    /// Builds the loader patch from the launch metadata, including the loader and mappings libraries.
    protected GameInstancePatch getPatch(FabricInfo fabricInfo, String loaderVersion) {
        JsonObject launcherMeta = fabricInfo.launcherMeta();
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

        @Nullable IntermediaryInfo intermediary = fabricInfo.intermediary();
        if (intermediary != null) {
            Artifact intermediaryArtifact = Artifact.fromDescriptor(intermediary.maven());
            libraries.add(new Library(intermediaryArtifact, getMavenRepositoryByGroup(intermediaryArtifact.getGroup()), null));
        }
        Artifact loaderArtifact = Artifact.fromDescriptor(fabricInfo.loader().maven());
        libraries.add(new Library(loaderArtifact, getMavenRepositoryByGroup(loaderArtifact.getGroup()), null));

        return new GameInstancePatch(getComponentType().getPatchId(), loaderVersion, GameInstancePatch.PRIORITY_LOADER, arguments, mainClass, libraries);
    }

    /// Returns the game component type represented by this loader.
    protected abstract GameComponentType getComponentType();

    /// Returns the Maven repository URL used for artifacts in the given Maven group.
    protected String getMavenRepositoryByGroup(String group) {
        return "https://maven.fabricmc.net/";
    }

    /// Launch metadata returned by a Fabric-like loader metadata endpoint.
    ///
    /// @param loader       loader artifact and build information
    /// @param intermediary intermediary mappings, or `null` when absent
    /// @param launcherMeta launch settings and libraries supplied by the loader
    @JsonSerializable
    public record FabricInfo(LoaderInfo loader, @Nullable IntermediaryInfo intermediary, JsonObject launcherMeta) {
    }

    /// Loader artifact and build information.
    ///
    /// @param separator version separator reported by the loader metadata
    /// @param build     loader build number
    /// @param maven     Maven coordinates of the loader artifact
    /// @param version   version string reported for the artifact
    /// @param stable    whether the metadata marks this version as stable
    @JsonSerializable
    public record LoaderInfo(String separator, int build, String maven, String version, boolean stable) {
    }

    /// Mappings artifact used by the loader.
    ///
    /// @param maven   Maven coordinates of the mappings artifact
    /// @param version version string reported for the artifact
    /// @param stable  whether the metadata marks this version as stable
    @JsonSerializable
    public record IntermediaryInfo(String maven, String version, boolean stable) {
    }
}
