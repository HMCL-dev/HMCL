// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.modpack.server;

import com.google.gson.JsonParseException;
import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.game.GameComponentType;
import org.jackhuang.hmcl.game.GameInstanceID;
import org.jackhuang.hmcl.modpack.Modpack;
import org.jackhuang.hmcl.modpack.ModpackConfiguration;
import org.jackhuang.hmcl.modpack.ModpackManifest;
import org.jackhuang.hmcl.modpack.ModpackProvider;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.util.gson.JsonSerializable;
import org.jackhuang.hmcl.util.gson.Validation;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/// Manifest metadata for an HMCL server modpack (`server-manifest.json`).
///
/// @param name        the modpack display name
/// @param author      the modpack author
/// @param version     the modpack version string
/// @param description the modpack description (HTML supported)
/// @param fileApi     the base URL hosting remote manifest and override files, or empty when unused
/// @param files       the tracked override files declared by the manifest
/// @param addons      the Minecraft version and component addons required by the modpack
@NotNullByDefault
@JsonSerializable
public record ServerModpackManifest(
        String name,
        String author,
        String version,
        String description,
        String fileApi,
        @Unmodifiable List<ModpackConfiguration.FileInformation> files,
        @Unmodifiable List<Addon> addons) implements ModpackManifest, Validation {

    /// Normalizes omitted JSON fields to empty defaults and defensively copies the file and addon
    /// lists into unmodifiable views.
    public ServerModpackManifest {
        // Gson invokes the canonical constructor directly for records and passes null for omitted fields.
        name = Objects.requireNonNullElse(name, "");
        author = Objects.requireNonNullElse(author, "");
        version = Objects.requireNonNullElse(version, "");
        description = Objects.requireNonNullElse(description, "");
        fileApi = Objects.requireNonNullElse(fileApi, "");
        files = immutableCopy(files);
        addons = immutableCopy(addons);
    }

    /// Returns an unmodifiable copy of `list`, normalizing `null` to an empty list.
    ///
    /// If `list` contains a `null` element, this preserves it in an unmodifiable copy rather than
    /// letting [List#copyOf(java.util.Collection)] throw [NullPointerException] inside the record
    /// constructor, which Gson would wrap in a plain [RuntimeException] instead of letting
    /// [#validate()] throw [JsonParseException].
    ///
    /// @param list the input list, or `null`
    /// @param <T>  the element type
    /// @return an unmodifiable copy of `list`, or an empty list if `list` is `null` or empty
    private static <T> @Unmodifiable List<T> immutableCopy(@Nullable List<T> list) {
        if (list == null || list.isEmpty()) {
            return List.of();
        }
        for (T element : list) {
            if (element == null) {
                return Collections.unmodifiableList(new ArrayList<>(list));
            }
        }
        return List.copyOf(list);
    }

    /// Returns [ServerModpackProvider#INSTANCE].
    @Override
    public ModpackProvider getProvider() {
        return ServerModpackProvider.INSTANCE;
    }

    /// Validates that the file and addon lists do not contain `null` elements.
    ///
    /// @throws JsonParseException if [#files()] or [#addons()] contains a `null` element
    @Override
    public void validate() throws JsonParseException {
        for (ModpackConfiguration.FileInformation file : files) {
            if (file == null) {
                throw new JsonParseException("ServerModpackManifest.files cannot contain null");
            }
        }
        for (Addon addon : addons) {
            if (addon == null) {
                throw new JsonParseException("ServerModpackManifest.addons cannot contain null");
            }
        }
    }

    /// A Minecraft component entry (such as `"game"`, `"forge"`, or `"fabric"`) in a server modpack manifest.
    ///
    /// @param id      the component patch id
    /// @param version the component version string
    @NotNullByDefault
    @JsonSerializable
    public record Addon(String id, String version) {

        /// Normalizes omitted JSON fields to empty strings.
        public Addon {
            // Gson passes null for omitted fields when deserializing records.
            id = Objects.requireNonNullElse(id, "");
            version = Objects.requireNonNullElse(version, "");
        }
    }

    /// Converts this manifest into a [Modpack] descriptor backed by [ServerModpackLocalInstallTask].
    ///
    /// @return the modpack descriptor
    /// @throws IOException if [#addons()] does not declare a Minecraft game version entry
    public Modpack toModpack() throws IOException {
        String gameVersion = addons.stream().filter(x -> GameComponentType.GAME.getPatchId().equals(x.id())).findAny()
                .orElseThrow(() -> new IOException("Cannot find game version")).version();
        return new Modpack(name, author, version, gameVersion, description, this) {
            @Override
            public Task<?> getInstallTask(
                    DefaultDependencyManager dependencyManager,
                    Path zipFile,
                    GameInstanceID instanceId,
                    @Nullable String iconUrl,
                    @Nullable Set<String> excludedFiles) {
                return new ServerModpackLocalInstallTask(dependencyManager, zipFile, this, ServerModpackManifest.this, instanceId);
            }
        };
    }

}
