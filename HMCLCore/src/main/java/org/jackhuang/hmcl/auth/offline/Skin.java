// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.auth.offline;

import com.google.gson.JsonObject;
import com.google.gson.annotations.SerializedName;
import javafx.scene.image.Image;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.auth.yggdrasil.TextureModel;
import org.jackhuang.hmcl.download.DownloadCandidates;
import org.jackhuang.hmcl.task.FetchTask;
import org.jackhuang.hmcl.task.GetTask;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.NetworkUtils;
import org.jackhuang.hmcl.util.io.UrlResponseInfo;
import org.jetbrains.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executor;

public record Skin(Type type, String cslApi, TextureModel textureModel, String localSkinPath, String localCapePath) {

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
        LOCAL_FILE,
        LITTLE_SKIN,
        CUSTOM_SKIN_LOADER_API,
        YGGDRASIL_API;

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
                case "little_skin" -> LITTLE_SKIN;
                case "custom_skin_loader_api" -> CUSTOM_SKIN_LOADER_API;
                case "yggdrasil_api" -> YGGDRASIL_API;
                default -> null;
            };
        }
    }

    @Override
    public TextureModel textureModel() {
        return textureModel == null ? TextureModel.WIDE : textureModel;
    }

    /// Creates a task that uses the default scheduler for asynchronous texture decoding.
    ///
    /// @see #load(String, Executor)
    public Task<@Nullable LoadedSkin> load(String username) {
        return load(username, Schedulers.defaultScheduler());
    }

    /// Creates a task that loads the configured skin and cape.
    ///
    /// @param username the profile name used for remote skin lookups
    /// @param textureExecutor the executor for loading local images and decoding downloaded textures
    ///                        during asynchronous execution. [Task#run()] ignores this executor.
    /// @return a task whose result is null for the default skin or a remote profile with a missing or blank username
    /// @throws UnsupportedOperationException if the skin type is unsupported
    /// @throws NullPointerException if `textureExecutor` is `null` for a supported skin type
    public Task<@Nullable LoadedSkin> load(String username, Executor textureExecutor) {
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
                TextureModel model = this.textureModel != null ? this.textureModel : type == Type.ALEX ? TextureModel.SLIM : TextureModel.WIDE;
                String resource = (model == TextureModel.SLIM ? "/assets/img/skin/slim/" : "/assets/img/skin/wide/") + type.name().toLowerCase(Locale.ROOT) + ".png";

                return Task.supplyAsync(textureExecutor, () -> new LoadedSkin(
                        model,
                        Texture.loadTexture(new Image(resource)),
                        null
                ));
            case LOCAL_FILE:
                return Task.supplyAsync(textureExecutor, () -> {
                    @Nullable Texture skin = null, cape = null;
                    Optional<Path> skinPath = FileUtils.tryGetPath(localSkinPath);
                    Optional<Path> capePath = FileUtils.tryGetPath(localCapePath);
                    if (skinPath.isPresent()) skin = Texture.loadTexture(Files.newInputStream(skinPath.get()));
                    if (capePath.isPresent()) cape = Texture.loadTexture(Files.newInputStream(capePath.get()));
                    return new LoadedSkin(textureModel(), skin, cape);
                });
            case LITTLE_SKIN:
            case CUSTOM_SKIN_LOADER_API:
                String realCslApi = type == Type.LITTLE_SKIN
                        ? "https://littleskin.cn/csl"
                        : NetworkUtils.addHttpsIfMissing(StringUtils.removeSuffix(Objects.requireNonNullElse(cslApi, ""), "/"));
                return Task.composeAsync(() -> new GetTask(WebURL.parse("%s/%s.json".formatted(realCslApi, username))))
                        .thenComposeAsync(json -> {
                            SkinJson result = JsonUtils.GSON.fromJson(json, SkinJson.class);

                            if (!result.hasSkin()) {
                                return Task.supplyAsync(() -> null);
                            }

                            return Task.allOf(
                                    Task.supplyAsync(result::getModel),
                                    result.getHash() == null ? Task.supplyAsync(() -> null) : new FetchBytesTask(String.format("%s/textures/%s", realCslApi, result.getHash())),
                                    result.getCapeHash() == null ? Task.supplyAsync(() -> null) : new FetchBytesTask(String.format("%s/textures/%s", realCslApi, result.getCapeHash()))
                            );
                        }).thenApplyAsync(textureExecutor, result -> {
                            if (result == null) {
                                return null;
                            }

                            @Nullable Texture skin, cape;
                            if (result.get(1) != null) {
                                skin = Texture.loadTexture((InputStream) result.get(1));
                            } else {
                                skin = null;
                            }

                            if (result.get(2) != null) {
                                cape = Texture.loadTexture((InputStream) result.get(2));
                            } else {
                                cape = null;
                            }

                            return new LoadedSkin((TextureModel) result.get(0), skin, cape);
                        });
            default:
                throw new UnsupportedOperationException();
        }
    }

    public void writeStorage(JsonObject storage) {
        storage.addProperty("type", type.name().toLowerCase(Locale.ROOT));
        storage.addProperty("cslApi", cslApi);
        storage.addProperty("textureModel", textureModel().modelName);
        storage.addProperty("localSkinPath", localSkinPath);
        storage.addProperty("localCapePath", localCapePath);
    }

    public static Skin fromStorage(JsonObject storage) {
        if (storage == null) return null;

        String typeText = JsonUtils.getString(storage, "type");
        Type type = typeText != null ? Type.fromStorage(typeText) : Type.DEFAULT;
        if (type == null) {
            type = Type.DEFAULT;
        }
        String cslApi = JsonUtils.getString(storage, "cslApi");
        String textureModel = JsonUtils.getString(storage, "textureModel", "default");
        String localSkinPath = JsonUtils.getString(storage, "localSkinPath");
        String localCapePath = JsonUtils.getString(storage, "localCapePath");

        return new Skin(type, cslApi, "slim".equals(textureModel) ? TextureModel.SLIM : TextureModel.WIDE, localSkinPath, localCapePath);
    }

    /// Downloads texture data as a stream owned by the consumer.
    private static class FetchBytesTask extends FetchTask<InputStream> {

        /// Creates a request for a single texture URL.
        public FetchBytesTask(String url) {
            super(DownloadCandidates.of(url));
        }

        /// {@inheritDoc}
        @Override
        protected InputStream useCachedResult(Path cachedFile) throws IOException {
            return Files.newInputStream(cachedFile);
        }

        /// {@inheritDoc}
        @Override
        protected Context<InputStream> getContext(@Nullable UrlResponseInfo response, boolean checkETag, @Nullable String bmclapiHash) throws IOException {
            return new Context<>() {
                /// Accumulates texture bytes until the response is complete.
                private final ByteArrayOutputStream baos = new ByteArrayOutputStream();

                /// {@inheritDoc}
                @Override
                public void write(byte[] buffer, int offset, int len) {
                    baos.write(buffer, offset, len);
                }

                /// {@inheritDoc}
                @Override
                public InputStream finish() throws IOException {
                    byte[] bytes = baos.toByteArray();
                    if (checkETag) {
                        repository.cacheBytes(Objects.requireNonNull(response), bytes);
                    }
                    return new ByteArrayInputStream(bytes);
                }
            };
        }
    }

    public record LoadedSkin(TextureModel model, Texture skin, Texture cape) {
    }

    private record SkinJson(String username, String skin, String cape, String elytra,
                            @SerializedName(value = "textures", alternate = {"skins"}) TextureJson textures) {

        public boolean hasSkin() {
            return StringUtils.isNotBlank(username);
        }

        @Nullable
        public TextureModel getModel() {
            if (textures != null && textures.slim != null) {
                return TextureModel.SLIM;
            } else if (textures != null && textures.defaultSkin != null) {
                return TextureModel.WIDE;
            } else {
                return null;
            }
        }

        public String getAlexModelHash() {
            if (textures != null && textures.slim != null) {
                return textures.slim;
            } else {
                return null;
            }
        }

        public String getSteveModelHash() {
            if (textures != null && textures.defaultSkin != null) {
                return textures.defaultSkin;
            } else return skin;
        }

        public String getHash() {
            TextureModel model = getModel();
            if (model == TextureModel.SLIM)
                return getAlexModelHash();
            else if (model == TextureModel.WIDE)
                return getSteveModelHash();
            else
                return null;
        }

        public String getCapeHash() {
            if (textures != null && textures.cape != null) {
                return textures.cape;
            } else return cape;
        }

        public record TextureJson(@SerializedName("default") String defaultSkin, String slim, String cape, String elytra) {
        }
    }
}
