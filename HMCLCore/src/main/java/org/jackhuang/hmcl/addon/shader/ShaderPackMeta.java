// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.shader;

import com.google.gson.JsonParseException;
import com.google.gson.annotations.SerializedName;
import org.jackhuang.hmcl.util.gson.JsonSerializable;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Metadata read from a shader pack's `pack.json`.
///
/// @param name the pack name, or `null` if absent
/// @param version the pack version, or `null` if absent
/// @param description the `shaderDescription` text, or `null` if absent
/// @param apertureApiVersion the Aperture `api` value, or `null` if absent
@JsonSerializable
@NotNullByDefault
public record ShaderPackMeta(@Nullable String name, @Nullable String version,
                             @SerializedName("shaderDescription") @Nullable String description,
                             @SerializedName("api") @Nullable String apertureApiVersion) {

    /// Metadata with all fields absent.
    public static final ShaderPackMeta EMPTY = new ShaderPackMeta(null, null, null, null);

    /// Reads UTF-8 metadata, returning [#EMPTY] for a missing, unreadable or malformed
    /// file, an empty document or a JSON `null` value.
    static ShaderPackMeta read(Path path) {
        if (!Files.isRegularFile(path))
            return EMPTY;

        try {
            @Nullable ShaderPackMeta meta = JsonUtils.fromJsonFile(JsonUtils.LENIENT_GSON, path, ShaderPackMeta.class);
            return meta != null ? meta : EMPTY;
        } catch (IOException | JsonParseException e) {
            LOG.warning("Failed to load shader pack metadata from " + path, e);
            return EMPTY;
        }
    }
}
