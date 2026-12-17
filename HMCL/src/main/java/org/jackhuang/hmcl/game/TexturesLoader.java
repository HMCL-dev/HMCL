// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.game;

import javafx.beans.InvalidationListener;
import javafx.beans.WeakInvalidationListener;
import javafx.beans.binding.ObjectBinding;
import javafx.beans.property.SimpleObjectProperty;
import javafx.beans.value.ChangeListener;
import javafx.beans.value.ObservableValue;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.image.Image;
import org.jackhuang.hmcl.Metadata;
import org.jackhuang.hmcl.auth.Account;
import org.jackhuang.hmcl.auth.AuthenticationException;
import org.jackhuang.hmcl.auth.ServerResponseMalformedException;
import org.jackhuang.hmcl.auth.microsoft.MicrosoftAccount;
import org.jackhuang.hmcl.auth.offline.OfflineAccount;
import org.jackhuang.hmcl.auth.offline.Skin;
import org.jackhuang.hmcl.auth.yggdrasil.*;
import org.jackhuang.hmcl.setting.DownloadProviders;
import org.jackhuang.hmcl.task.FileDownloadTask;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.util.Holder;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.javafx.BindingMapping;
import org.jackhuang.hmcl.util.javafx.ObservableOptionalCache;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.SoftReference;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonMap;
import static java.util.Objects.requireNonNull;
import static org.jackhuang.hmcl.util.Lang.threadPool;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/**
 * @author yushijinhun
 */
public final class TexturesLoader {

    private TexturesLoader() {
    }

    // ==== Texture Loading ====
    public record LoadedTexture(Image image, Map<String, String> metadata) {
        public LoadedTexture {
            requireNonNull(image);
            requireNonNull(metadata);
        }
    }

    private static final ThreadPoolExecutor POOL = threadPool("TexturesDownload", true, 2, 10, TimeUnit.SECONDS);
    private static final Path TEXTURES_DIR = Metadata.HMCL_USER_HOME.resolve("skins");
    /// Recently decoded textures, shared by all avatar bindings and backed by the skin disk cache.
    private static final LinkedHashMap<String, SoftReference<Image>> TEXTURE_IMAGES = new LinkedHashMap<>(16, 0.75f, true);
    /// Bounds the number of URLs retained even if JavaFX images are reclaimed under memory pressure.
    private static final int TEXTURE_IMAGE_LIMIT = 512;

    /// Returns the disk cache path for a valid texture URL.
    private static Path getTexturePath(String url) {
        int slash = url.lastIndexOf('/');
        int dot = url.lastIndexOf('.');
        if (dot < slash) {
            dot = url.length();
        }
        String hash = url.substring(slash + 1, dot);
        String prefix = hash.length() > 2 ? hash.substring(0, 2) : "xx";
        return TEXTURES_DIR.resolve(prefix).resolve(hash);
    }

    /// Loads the image and metadata for the supplied texture.
    public static LoadedTexture loadTexture(Texture texture) throws Exception {
        @Nullable String url = texture.url();
        if (StringUtils.isBlank(url)) {
            throw new IOException("Texture url is empty");
        }

        @Nullable Image cached = getCachedTextureImage(url);
        if (cached != null) return loadedTexture(texture, cached);

        Path file = getTexturePath(url);
        if (!Files.isRegularFile(file)) {
            // download it
            try {
                new FileDownloadTask(DownloadProviders.getDownloadProvider().getDownloadCandidates(url), file).run();
                LOG.info("Texture downloaded: " + url);
            } catch (Exception e) {
                if (Files.isRegularFile(file)) {
                    // concurrency conflict?
                    LOG.warning("Failed to download texture " + url + ", but the file is available", e);
                } else {
                    throw new IOException("Failed to download texture " + url, e);
                }
            }
        }

        Image img;
        try (InputStream in = Files.newInputStream(file)) {
            img = new Image(in);
        }

        if (img.isError()) throw new IOException("Failed to decode texture " + url, img.getException());

        synchronized (TEXTURE_IMAGES) {
            TEXTURE_IMAGES.put(url, new SoftReference<>(img));
            if (TEXTURE_IMAGES.size() > TEXTURE_IMAGE_LIMIT)
                TEXTURE_IMAGES.remove(TEXTURE_IMAGES.keySet().iterator().next());
        }
        return loadedTexture(texture, img);
    }

    /// Returns a decoded texture without accessing the disk or network.
    private static @Nullable Image getCachedTextureImage(@Nullable String url) {
        synchronized (TEXTURE_IMAGES) {
            @Nullable SoftReference<Image> cached = TEXTURE_IMAGES.get(url);
            return cached == null ? null : cached.get();
        }
    }

    /// Pairs a decoded image with the metadata from the current texture record.
    private static LoadedTexture loadedTexture(Texture texture, Image image) {
        @Nullable Map<String, String> metadata = texture.metadata();
        return new LoadedTexture(image, metadata == null ? emptyMap() : metadata);
    }
    // ====

    // ==== Skins ====
    private static final String[] DEFAULT_SKINS = {"alex", "ari", "efe", "kai", "makena", "noor", "steve", "sunny", "zuri"};

    public static Image getDefaultSkinImage() {
        return FXUtils.newBuiltinImage("/assets/img/skin/wide/steve.png");
    }

    public static LoadedTexture getDefaultSkin(UUID uuid) {
        int idx = Math.floorMod(uuid.hashCode(), DEFAULT_SKINS.length * 2);
        TextureModel model;
        Image skin;
        if (idx < DEFAULT_SKINS.length) {
            model = TextureModel.SLIM;
            skin = FXUtils.newBuiltinImage("/assets/img/skin/slim/" + DEFAULT_SKINS[idx] + ".png");
        } else {
            model = TextureModel.WIDE;
            skin = FXUtils.newBuiltinImage("/assets/img/skin/wide/" + DEFAULT_SKINS[idx - DEFAULT_SKINS.length] + ".png");
        }

        return new LoadedTexture(skin, singletonMap("model", model.modelName));
    }

    public static TextureModel getDefaultModel(UUID uuid) {
        return TextureModel.WIDE.modelName.equals(getDefaultSkin(uuid).metadata().get("model"))
                ? TextureModel.WIDE
                : TextureModel.SLIM;
    }

    public static ObjectBinding<LoadedTexture> skinBinding(YggdrasilService service, UUID uuid) {
        return profileSkinBinding(service.getProfileRepository().binding(uuid), uuid);
    }

    private static ObjectBinding<LoadedTexture> profileSkinBinding(ObservableValue<Optional<CompleteGameProfile>> profile, UUID uuid) {
        return textureSkinBinding(BindingMapping.of(profile).map(value -> value.flatMap(TexturesLoader::profileTextures)), getDefaultSkin(uuid));
    }

    /// Reads texture properties, treating malformed payloads as missing textures.
    private static Optional<Map<TextureType, Texture>> profileTextures(CompleteGameProfile profile) {
        try {
            return YggdrasilService.getTextures(profile);
        } catch (ServerResponseMalformedException e) {
            LOG.warning("Failed to parse texture payload", e);
            return Optional.empty();
        }
    }

    /// Loads the skin texture on the shared download pool, using the existing disk cache.
    private static ObjectBinding<LoadedTexture> textureSkinBinding(ObservableValue<Optional<Map<TextureType, Texture>>> textures,
                                                                   LoadedTexture fallback) {
        return BindingMapping.of(textures)
                .map(value -> value.map(entries -> entries.get(TextureType.SKIN)).filter(texture -> StringUtils.isNotBlank(texture.url())))
                .asyncMap(skin -> {
                    if (skin.isEmpty()) return CompletableFuture.completedFuture(fallback);

                    Texture texture = skin.get();
                    @Nullable Image cached = getCachedTextureImage(texture.url());
                    if (cached != null) return CompletableFuture.completedFuture(loadedTexture(texture, cached));

                    return CompletableFuture.supplyAsync(() -> {
                        try {
                            return loadTexture(texture);
                        } catch (Throwable e) {
                            LOG.warning("Failed to load texture " + texture.url() + ", using fallback texture", e);
                            return fallback;
                        }
                    }, POOL);
                }, fallback);
    }

    /// Observes the account's selected skin and supplies its default skin while loading.
    public static ObservableValue<LoadedTexture> skinBinding(Account account) {
        LoadedTexture uuidFallback = getDefaultSkin(account.getProfileID());
        if (account instanceof OfflineAccount) {
            OfflineAccount offlineAccount = (OfflineAccount) account;

            SimpleObjectProperty<LoadedTexture> binding = new SimpleObjectProperty<>();
            InvalidationListener listener = o -> {
                Skin skin = offlineAccount.getSkin();
                String profileName = offlineAccount.getProfileName();

                binding.set(uuidFallback);
                if (skin != null) {
                    skin.load(profileName).setExecutor(POOL).whenCompleteAsync(Schedulers.javafx(), (result, exception) -> {
                        if (exception != null) {
                            LOG.warning("Failed to load texture", exception);
                        } else if (result != null && result.skin() != null && result.skin().image() != null) {
                            Map<String, String> metadata;
                            if (result.model() != null) {
                                metadata = singletonMap("model", result.model().modelName);
                            } else {
                                metadata = emptyMap();
                            }

                            binding.set(new LoadedTexture(result.skin().image(), metadata));
                        }
                    }).start();
                }
            };

            listener.invalidated(offlineAccount);

            binding.addListener(new Holder<>(listener));
            offlineAccount.addListener(new WeakInvalidationListener(listener));

            return binding;
        } else {
            return textureSkinBinding(account.getTextures(), uuidFallback);
        }
    }

    // ====

    // ==== Avatar ====
    public static void drawAvatar(Canvas canvas, Image skin) {
        GraphicsContext g = canvas.getGraphicsContext2D();
        g.clearRect(0, 0, canvas.getWidth(), canvas.getHeight());

        int size = (int) canvas.getWidth();
        int scale = (int) skin.getWidth() / 64;
        int faceOffset = (int) Math.round(size / 18.0);

        g.setImageSmoothing(false);
        drawAvatar(g, skin, size, scale, faceOffset);
    }

    private static void drawAvatar(GraphicsContext g, Image skin, int size, int scale, int faceOffset) {
        g.drawImage(skin,
                8 * scale, 8 * scale, 8 * scale, 8 * scale,
                faceOffset, faceOffset, size - 2 * faceOffset, size - 2 * faceOffset);
        g.drawImage(skin,
                40 * scale, 8 * scale, 8 * scale, 8 * scale,
                0, 0, size, size);
    }

    private static final class SkinBindingChangeListener implements ChangeListener<LoadedTexture> {
        static final WeakHashMap<Canvas, SkinBindingChangeListener> hole = new WeakHashMap<>();

        final WeakReference<Canvas> canvasRef;
        final ObservableValue<LoadedTexture> binding;

        SkinBindingChangeListener(Canvas canvas, ObservableValue<LoadedTexture> binding) {
            this.canvasRef = new WeakReference<>(canvas);
            this.binding = binding;
        }

        @Override
        public void changed(ObservableValue<? extends LoadedTexture> observable,
                            LoadedTexture oldValue, LoadedTexture loadedTexture) {
            Canvas canvas = canvasRef.get();
            if (canvas != null)
                drawAvatar(canvas, loadedTexture.image);
        }
    }

    public static void fxAvatarBinding(Canvas canvas, ObservableValue<LoadedTexture> skinBinding) {
        synchronized (SkinBindingChangeListener.hole) {
            SkinBindingChangeListener oldListener = SkinBindingChangeListener.hole.remove(canvas);
            if (oldListener != null)
                oldListener.binding.removeListener(oldListener);

            SkinBindingChangeListener listener = new SkinBindingChangeListener(canvas, skinBinding);
            listener.changed(skinBinding, null, skinBinding.getValue());
            skinBinding.addListener(listener);

            SkinBindingChangeListener.hole.put(canvas, listener);
        }
    }

    public static void bindAvatar(Canvas canvas, YggdrasilService service, UUID uuid) {
        fxAvatarBinding(canvas, skinBinding(service, uuid));
    }

    public static void bindAvatar(Canvas canvas, Account account, UUID uuid) {
        if (account.getProfileID().equals(uuid)) {
            bindAvatar(canvas, account);
        } else {
            var profiles = profileRepository(account);
            if (profiles.isPresent()) {
                fxAvatarBinding(canvas, profileSkinBinding(profiles.get().binding(uuid), uuid));
            } else {
                unbindAvatar(canvas);
                drawAvatar(canvas, getDefaultSkin(uuid).image());
            }
        }
    }

    /// Returns a player's already decoded skin immediately while a virtual list cell is being reused.
    public static Optional<Image> getCachedAvatarSkin(Account account, UUID uuid) {
        return profileRepository(account)
                .flatMap(profiles -> profiles.getImmediately(uuid))
                .flatMap(TexturesLoader::profileTextures)
                .map(textures -> textures.get(TextureType.SKIN))
                .map(texture -> getCachedTextureImage(texture.url()));
    }

    /// Returns the existing remote profile cache associated with the account's authentication service.
    private static Optional<ObservableOptionalCache<UUID, CompleteGameProfile, AuthenticationException>> profileRepository(Account account) {
        if (account instanceof MicrosoftAccount microsoft) return Optional.of(microsoft.getService().getFriendProfileRepository());
        if (account instanceof YggdrasilAccount yggdrasil) return Optional.of(yggdrasil.getYggdrasilService().getFriendProfileRepository());
        return Optional.empty();
    }

    public static void bindAvatar(Canvas canvas, Account account) {
        if (account instanceof YggdrasilAccount || account instanceof MicrosoftAccount || account instanceof OfflineAccount)
            fxAvatarBinding(canvas, skinBinding(account));
        else {
            unbindAvatar(canvas);
            drawAvatar(canvas, getDefaultSkin(account.getProfileID()).image);
        }
    }

    public static void unbindAvatar(Canvas canvas) {
        synchronized (SkinBindingChangeListener.hole) {
            SkinBindingChangeListener oldListener = SkinBindingChangeListener.hole.remove(canvas);
            if (oldListener != null)
                oldListener.binding.removeListener(oldListener);
        }
    }
    // ====
}
