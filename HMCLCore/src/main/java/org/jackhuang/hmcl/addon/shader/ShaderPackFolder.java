// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.shader;

import com.google.gson.JsonParseException;
import org.jackhuang.hmcl.image.ImageLoader;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

final class ShaderPackFolder extends ShaderPackFile {

    public static @Nullable ShaderPackFolder load(ShaderPackManager manager, Path file) {
        aperture:
        {
            Path metaPath = file.resolve("pack.json");
            if (!Files.isRegularFile(metaPath) || !Files.isDirectory(file.resolve("src"))) {
                break aperture;
            }

            ShaderPackMeta meta = null;
            try {
                meta = JsonUtils.fromJsonFile(JsonUtils.LENIENT_GSON, metaPath, ShaderPackMeta.class);
            } catch (IOException | JsonParseException e) {
                LOG.warning("Failed to load shader metadata", e);
            }
            if (meta == null || StringUtils.isBlank(meta.apertureApiVersion())) break aperture;

            return new ShaderPackFolder(manager, file, ShaderLoaderType.APERTURE, meta);
        }
        {
            // Optifine/Iris
            Path shadersPath = file.resolve("shaders");
            if (!Files.isDirectory(shadersPath)) return null;

            ShaderPackMeta meta = null;
            try {
                meta = JsonUtils.fromJsonFile(JsonUtils.LENIENT_GSON, shadersPath.resolve("pack.json"), ShaderPackMeta.class);
            } catch (Exception e) {
                LOG.warning("Failed to load shader metadata", e);
            }

            return new ShaderPackFolder(manager, file, ShaderLoaderType.OPTIFINE_IRIS, meta);
        }
    }

    private ShaderPackFolder(ShaderPackManager manager, Path file, ShaderLoaderType loaderType, @Nullable ShaderPackMeta shaderPackMeta) {
        super(manager, file, loaderType, shaderPackMeta);
    }

    /// Loads the icon from the pack root for Aperture or from the `shaders` directory otherwise.
    @Override
    public @Nullable <I> I loadIcon(ImageLoader<I> imageLoader, int requestedWidth, int requestedHeight, boolean preserveRatio, boolean smooth) {
        Path iconPath = switch (getShaderLoaderType()) {
            case APERTURE -> getFile().resolve("pack.png");
            case OPTIFINE_IRIS, OPTIFINE, IRIS -> getFile().resolve("shaders").resolve("pack.png");
        };
        if (!Files.isRegularFile(iconPath)) return null;
        try {
            return imageLoader.load(iconPath, requestedWidth, requestedHeight, preserveRatio, smooth);
        } catch (Exception e) {
            LOG.warning("Failed to load shader pack icon at " + iconPath, e);
        }
        return null;
    }

    /// Recursively deletes the shader pack directory if it exists.
    /// A failure may leave some of its contents deleted.
    @Override
    public void delete() throws IOException {
        FileUtils.forceDeleteIfExists(getFile());
    }
}
