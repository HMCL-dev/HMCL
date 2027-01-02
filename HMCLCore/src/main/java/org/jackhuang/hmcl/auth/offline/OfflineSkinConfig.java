// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.auth.offline;

import com.google.gson.JsonObject;
import javafx.scene.image.Image;
import org.jackhuang.hmcl.game.skin.SkinModel;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.Executor;

public record OfflineSkinConfig(Type type, SkinModel textureModel, String localSkinPath, String localCapePath) {

    public enum Type {
        DEFAULT,
        ALEX,
        ARI,
        EFE,
        KAI,
        MAKENA,
        NOOR,
        STEVE,
        SUNNY,
        ZURI,
        LOCAL_FILE;

        public static Type fromStorage(String type) {
            return switch (type) {
                case "default" -> DEFAULT;
                case "alex" -> ALEX;
                case "ari" -> ARI;
                case "efe" -> EFE;
                case "kai" -> KAI;
                case "makena" -> MAKENA;
                case "noor" -> NOOR;
                case "steve" -> STEVE;
                case "sunny" -> SUNNY;
                case "zuri" -> ZURI;
                case "local_file" -> LOCAL_FILE;
                default -> null;
            };
        }
    }

    @Override
    public SkinModel textureModel() {
        return textureModel == null ? SkinModel.WIDE : textureModel;
    }

    /// Creates a task that decodes textures on the task's own executor.
    ///
    /// @see #load(Executor)
    public Task<LoadedOfflineSkin> load() {
        return load(null);
    }

    /// Creates a task that loads the configured skin and cape.
    ///
    /// @param textureExecutor the executor for loading local images, or `null` to inherit the task's executor
    /// @return a task whose result is null for the default skin
    public Task<LoadedOfflineSkin> load(@Nullable Executor textureExecutor) {
        switch (type) {
            case DEFAULT:
                return Task.supplyAsync(textureExecutor, () -> null);
            case ALEX:
            case ARI:
            case EFE:
            case KAI:
            case MAKENA:
            case NOOR:
            case STEVE:
            case SUNNY:
            case ZURI:
                SkinModel model = this.textureModel != null ? this.textureModel : type == Type.ALEX ? SkinModel.SLIM : SkinModel.WIDE;
                String resource = (model == SkinModel.SLIM ? "/assets/img/skin/slim/" : "/assets/img/skin/wide/") + type.name().toLowerCase(Locale.ROOT) + ".png";

                return Task.supplyAsync(textureExecutor, () -> new LoadedOfflineSkin(
                        model,
                        HashedTexture.loadTexture(new Image(resource)),
                        null
                ));
            case LOCAL_FILE:
                return Task.supplyAsync(textureExecutor, () -> {
                    HashedTexture skin = null, cape = null;
                    Optional<Path> skinPath = FileUtils.tryGetPath(localSkinPath);
                    Optional<Path> capePath = FileUtils.tryGetPath(localCapePath);
                    if (skinPath.isPresent()) skin = HashedTexture.loadTexture(Files.newInputStream(skinPath.get()));
                    if (capePath.isPresent()) cape = HashedTexture.loadTexture(Files.newInputStream(capePath.get()));
                    return new LoadedOfflineSkin(textureModel(), skin, cape);
                });
            default:
                throw new UnsupportedOperationException();
        }
    }

    public void writeStorage(JsonObject storage) {
        storage.addProperty("type", type.name().toLowerCase(Locale.ROOT));
        storage.addProperty("localSkinPath", localSkinPath);
        storage.addProperty("localCapePath", localCapePath);
    }

    public static OfflineSkinConfig fromStorage(JsonObject storage) {
        if (storage == null) return null;

        String typeText = JsonUtils.getString(storage, "type");
        Type type = typeText != null ? Type.fromStorage(typeText) : Type.DEFAULT;
        if (type == null) {
            type = Type.DEFAULT;
        }
        String textureModel = JsonUtils.getString(storage, "textureModel", "default");
        String localSkinPath = JsonUtils.getString(storage, "localSkinPath");
        String localCapePath = JsonUtils.getString(storage, "localCapePath");

        return new OfflineSkinConfig(type, "slim".equals(textureModel) ? SkinModel.SLIM : SkinModel.WIDE, localSkinPath, localCapePath);
    }

}
