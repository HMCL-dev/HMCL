// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.auth.yggdrasil;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import org.glavo.url.WebURL;
import org.glavo.uuid.UUIDs;
import org.jackhuang.hmcl.auth.Account.FriendControl.FriendResponse;
import org.jackhuang.hmcl.auth.Account.FriendControl.FriendUpdateType;
import org.jackhuang.hmcl.auth.AuthenticationException;
import org.jackhuang.hmcl.auth.ServerDisconnectException;
import org.jackhuang.hmcl.auth.ServerResponseMalformedException;
import org.jackhuang.hmcl.util.Base64Utils;
import org.jackhuang.hmcl.util.CacheRepository;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.function.ExceptionalFunction;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.gson.ValidationTypeAdapterFactory;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.HttpMultipartRequest;
import org.jackhuang.hmcl.util.io.HttpRequest;
import org.jackhuang.hmcl.util.io.NetworkUtils;
import org.jackhuang.hmcl.util.io.ResponseCodeException;
import org.jackhuang.hmcl.util.javafx.ObservableCache.ExpiringValue;
import org.jackhuang.hmcl.util.javafx.ObservableCache.RetryAt;
import org.jackhuang.hmcl.util.javafx.ObservableOptionalCache;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Collections.unmodifiableList;
import static org.jackhuang.hmcl.util.Lang.mapOf;
import static org.jackhuang.hmcl.util.Lang.threadPool;
import static org.jackhuang.hmcl.util.Pair.pair;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

public class YggdrasilService {

    private static final ThreadPoolExecutor POOL = threadPool("YggdrasilProfileProperties", true, 2, 10, TimeUnit.SECONDS);
    private static final Executor FRIEND_PROFILE_POOL = threadPool("FriendProfileProperties", true, 2, 10, TimeUnit.SECONDS);
    private static final AtomicLong NEXT_PROFILE_CLEANUP = new AtomicLong();
    private static final Duration FRIEND_PROFILE_LIFETIME = Duration.ofDays(1);

    private final YggdrasilProvider provider;
    private final ObservableOptionalCache<UUID, CompleteGameProfile, AuthenticationException> profileRepository;
    private final ObservableOptionalCache<UUID, CompleteGameProfile, AuthenticationException> friendProfileRepository;

    /// Creates a Yggdrasil service with a shared cache for its player's profiles.
    public YggdrasilService(YggdrasilProvider provider) {
        this.provider = provider;
        this.profileRepository = new ObservableOptionalCache<>(this::getCompleteGameProfile,
                (uuid, error) -> LOG.warning("Failed to fetch properties of " + uuid + " from " + provider, error), POOL);
        this.friendProfileRepository = createFriendProfileRepository(provider::getProfilePropertiesURL, this::getCompleteGameProfile, provider.toString());
    }

    /// Reuses public profiles from disk for one day before refreshing them from the server.
    /// A provider returning HTTP 429 pauses remote lookups for one minute without dropping restored profiles.
    public static ObservableOptionalCache<UUID, CompleteGameProfile, AuthenticationException> createFriendProfileRepository(
            ExceptionalFunction<UUID, WebURL, AuthenticationException> profileUrl,
            ExceptionalFunction<UUID, Optional<CompleteGameProfile>, AuthenticationException> fetch, String provider) {
        AtomicLong retryAt = new AtomicLong(System.nanoTime());
        return new ObservableOptionalCache<>(uuid -> {
            long deadline = retryAt.get();
            if (deadline - System.nanoTime() > 0) throw new RetryAt(deadline);
            try {
                Optional<CompleteGameProfile> profile = fetch.apply(uuid);
                saveCachedProfile(profileUrl, uuid, profile);
                return profile;
            } catch (AuthenticationException e) {
                if (e.getCause() instanceof ResponseCodeException response && response.getResponseCode() == 429) {
                    long now = System.nanoTime();
                    long pauseEnd = now + TimeUnit.MINUTES.toNanos(1);
                    long previous = retryAt.getAndUpdate(current -> current - now > 0 ? current : pauseEnd);
                    if (previous - now <= 0) {
                        LOG.warning("Profile lookups to " + provider + " were rate-limited; pausing for one minute.");
                        throw new RetryAt(pauseEnd);
                    }
                    throw new RetryAt(previous);
                }
                throw e;
            }
        }, (uuid, error) -> {
            if (!(error instanceof CancellationException)) {
                LOG.warning("Failed to fetch properties of " + uuid + " from " + provider + ": " + error.getMessage());
            }
        }, FRIEND_PROFILE_POOL, FRIEND_PROFILE_LIFETIME, uuid -> readCachedProfile(profileUrl, uuid));
    }

    /// Locates a persisted public profile by endpoint and UUID in the configured cache directory.
    private static @Nullable Path profileCacheFile(WebURL url) {
        @Nullable Path cache = CacheRepository.getInstance().getCacheDirectory();
        if (cache == null) return null;

        Path profiles = cache.resolve("profiles");
        long now = System.currentTimeMillis();
        long nextCleanup = NEXT_PROFILE_CLEANUP.get();
        if (now >= nextCleanup && NEXT_PROFILE_CLEANUP.compareAndSet(nextCleanup, now + TimeUnit.HOURS.toMillis(1))) {
            pruneProfiles(profiles, Instant.ofEpochMilli(now).minus(30, ChronoUnit.DAYS));
        }
        String key = DigestUtils.digestToString("SHA-256", url.toString().getBytes(UTF_8));
        return profiles.resolve(key.substring(0, 2)).resolve(key + ".json");
    }

    private static void pruneProfiles(Path profiles, Instant cutoff) {
        if (!Files.isDirectory(profiles)) return;
        try (var files = Files.find(profiles, 2, (file, attrs) -> attrs.isRegularFile()
                && file.getFileName().toString().matches("[0-9a-f]{64}\\.json")
                && attrs.lastModifiedTime().toInstant().isBefore(cutoff))) {
            for (var it = files.iterator(); it.hasNext(); ) {
                Path file = it.next();
                try {
                    if (Files.getLastModifiedTime(file).toInstant().isBefore(cutoff)) Files.deleteIfExists(file);
                } catch (IOException e) {
                    LOG.debug("Unable to prune cached profile: " + e.getMessage());
                }
            }
        } catch (IOException | java.io.UncheckedIOException e) {
            LOG.debug("Unable to scan cached profiles: " + e.getMessage());
        }
    }

    /// Reads a saved profile if its file exists and contains the requested player.
    private static Optional<ExpiringValue<CompleteGameProfile>> readCachedProfile(
            ExceptionalFunction<UUID, WebURL, AuthenticationException> profileUrl, UUID uuid) {
        try {
            @Nullable Path file = profileCacheFile(profileUrl.apply(uuid));
            if (file == null || !Files.isRegularFile(file)) return Optional.empty();
            Instant expiresAt = Files.getLastModifiedTime(file).toInstant().plus(FRIEND_PROFILE_LIFETIME);
            if (!expiresAt.isAfter(Instant.now())) return Optional.empty();
            var profile = JsonUtils.fromJsonFile(file, CompleteGameProfile.class);
            if (profile != null && uuid.equals(profile.getId())) return Optional.of(new ExpiringValue<>(profile, expiresAt));
        } catch (AuthenticationException | IOException | JsonParseException e) {
            LOG.debug("Unable to read cached profile " + uuid + ": " + e.getMessage());
        }
        return Optional.empty();
    }

    /// Saves a successful public profile lookup without making cache failures affect avatar loading.
    private static void saveCachedProfile(ExceptionalFunction<UUID, WebURL, AuthenticationException> profileUrl,
                                          UUID uuid, Optional<CompleteGameProfile> profile) {
        try {
            @Nullable Path file = profileCacheFile(profileUrl.apply(uuid));
            if (file == null) return;
            if (profile.isPresent()) {
                FileUtils.saveSafely(file, JsonUtils.GSON.toJson(profile.get()));
            } else {
                Files.deleteIfExists(file);
            }
        } catch (AuthenticationException | IOException | JsonParseException e) {
            LOG.debug("Unable to save cached profile " + uuid + ": " + e.getMessage());
        }
    }

    public ObservableOptionalCache<UUID, CompleteGameProfile, AuthenticationException> getProfileRepository() {
        return profileRepository;
    }

    /// Returns the cache used for background friend-avatar lookups.
    public ObservableOptionalCache<UUID, CompleteGameProfile, AuthenticationException> getFriendProfileRepository() {
        return friendProfileRepository;
    }

    public YggdrasilSession authenticate(String username, String password, String clientToken) throws AuthenticationException {
        Objects.requireNonNull(username);
        Objects.requireNonNull(password);
        Objects.requireNonNull(clientToken);

        Map<String, Object> request = new HashMap<>();
        request.put("agent", mapOf(
                pair("name", "Minecraft"),
                pair("version", 1)
        ));
        request.put("username", username);
        request.put("password", password);
        request.put("clientToken", clientToken);
        request.put("requestUser", true);

        return handleAuthenticationResponse(request(provider.getAuthenticationURL(), request), clientToken);
    }

    private static Map<String, Object> createRequestWithCredentials(String accessToken, String clientToken) {
        Map<String, Object> request = new HashMap<>();
        request.put("accessToken", accessToken);
        request.put("clientToken", clientToken);
        return request;
    }

    public YggdrasilSession refresh(String accessToken, String clientToken, GameProfile characterToSelect) throws AuthenticationException {
        Objects.requireNonNull(accessToken);
        Objects.requireNonNull(clientToken);

        Map<String, Object> request = createRequestWithCredentials(accessToken, clientToken);
        request.put("requestUser", true);

        if (characterToSelect != null) {
            request.put("selectedProfile", mapOf(
                    pair("id", UUIDs.toCompactString(characterToSelect.getId())),
                    pair("name", characterToSelect.getName())));
        }

        YggdrasilSession response = handleAuthenticationResponse(request(provider.getRefreshmentURL(), request), clientToken);

        if (characterToSelect != null) {
            if (response.getSelectedProfile() == null ||
                    !response.getSelectedProfile().getId().equals(characterToSelect.getId())) {
                throw new ServerResponseMalformedException("Failed to select character");
            }
        }

        return response;
    }

    public boolean validate(String accessToken) throws AuthenticationException {
        return validate(accessToken, null);
    }

    public boolean validate(String accessToken, String clientToken) throws AuthenticationException {
        Objects.requireNonNull(accessToken);

        try {
            requireEmpty(request(provider.getValidationURL(), createRequestWithCredentials(accessToken, clientToken)));
            return true;
        } catch (RemoteAuthenticationException e) {
            if ("ForbiddenOperationException".equals(e.getRemoteName())) {
                return false;
            }
            throw e;
        }
    }

    public void invalidate(String accessToken) throws AuthenticationException {
        invalidate(accessToken, null);
    }

    public void invalidate(String accessToken, String clientToken) throws AuthenticationException {
        Objects.requireNonNull(accessToken);

        requireEmpty(request(provider.getInvalidationURL(), createRequestWithCredentials(accessToken, clientToken)));
    }

    public void uploadSkin(UUID uuid, String accessToken, boolean isSlim, Path file) throws AuthenticationException, UnsupportedOperationException {
        try {
            HttpURLConnection con = NetworkUtils.createHttpConnection(provider.getSkinUploadURL(uuid));
            con.setRequestMethod("PUT");
            con.setRequestProperty("Authorization", "Bearer " + accessToken);
            con.setDoOutput(true);
            try (HttpMultipartRequest request = new HttpMultipartRequest(con)) {
                request.param("model", isSlim ? "slim" : "");
                try (InputStream fis = Files.newInputStream(file)) {
                    request.file("file", FileUtils.getName(file), "image/" + FileUtils.getExtension(file), fis);
                }
            }
            requireEmpty(NetworkUtils.readFullyAsString(con));
        } catch (IOException e) {
            throw new AuthenticationException(e);
        }
    }

    /// Fetches a profile with its texture properties and preserves HTTP errors in the exception cause.
    public Optional<CompleteGameProfile> getCompleteGameProfile(UUID uuid) throws AuthenticationException {
        Objects.requireNonNull(uuid);

        try {
            String response = HttpRequest.GET(provider.getProfilePropertiesURL(uuid).toString()).getString();
            return Optional.ofNullable(fromJson(response, CompleteGameProfile.class));
        } catch (ResponseCodeException e) {
            if (e.getResponseCode() == 404) {
                return Optional.empty();
            }
            throw new ServerDisconnectException(e);
        } catch (IOException e) {
            throw new ServerDisconnectException(e);
        }
    }

    public static Optional<Map<TextureType, Texture>> getTextures(CompleteGameProfile profile) throws ServerResponseMalformedException {
        Objects.requireNonNull(profile);

        String encodedTextures = profile.getProperties().get("textures");

        if (encodedTextures != null) {
            byte[] decodedBinary;
            try {
                decodedBinary = Base64Utils.decode(encodedTextures);
            } catch (IllegalArgumentException e) {
                throw new ServerResponseMalformedException(e);
            }
            @Nullable TextureResponse texturePayload = fromJson(new String(decodedBinary, UTF_8), TextureResponse.class);
            if (texturePayload != null) {
                return Optional.ofNullable(texturePayload.textures);
            }
            throw new ServerResponseMalformedException("Missing texture payload");
        } else {
            return Optional.empty();
        }
    }

    private static YggdrasilSession handleAuthenticationResponse(String responseText, String clientToken) throws AuthenticationException {
        @Nullable AuthenticationResponse response = fromJson(responseText, AuthenticationResponse.class);
        if (response == null) throw new ServerResponseMalformedException("Missing authentication response");
        handleErrorMessage(response);

        if (!clientToken.equals(response.clientToken))
            throw new AuthenticationException("Client token changed from " + clientToken + " to " + response.clientToken);

        return new YggdrasilSession(
                response.clientToken,
                response.accessToken,
                response.selectedProfile,
                response.availableProfiles == null ? null : unmodifiableList(response.availableProfiles),
                response.user == null ? null : response.user.properties());
    }

    private static void requireEmpty(String response) throws AuthenticationException {
        if (StringUtils.isBlank(response))
            return;

        @Nullable ErrorResponse error = fromJson(response, ErrorResponse.class);
        if (error == null) throw new ServerResponseMalformedException("Missing error response");
        handleErrorMessage(error);
    }

    private static void handleErrorMessage(ErrorResponse response) throws AuthenticationException {
        if (!StringUtils.isBlank(response.error)) {
            throw new RemoteAuthenticationException(response.error, response.errorMessage, response.cause);
        }
    }

    private static <T> @Nullable T fromJson(String text, Class<T> type) throws ServerResponseMalformedException {
        try {
            return JsonUtils.fromJson(text, type);
        } catch (JsonParseException e) {
            throw new ServerResponseMalformedException(text, e);
        }
    }

    /// Fetches the friend list from the configured provider.
    public FriendResponse getFriendList(String accessToken) throws IOException {
        WebURL url = friendsURL();
        try {
            return readFriendResponse(HttpRequest.GET(url.toString())
                    .authorization("Bearer", accessToken)
                    .accept("application/json"));
        } catch (ResponseCodeException e) {
            if (e.getResponseCode() == 403 && !isFriendAuthenticationFailure(e)
                    || e.getResponseCode() == 404 || e.getResponseCode() == 405 || e.getResponseCode() == 501)
                throw new UnsupportedOperationException("Friendship endpoint unavailable", e);
            throw e;
        }
    }

    public static boolean isFriendAuthenticationFailure(ResponseCodeException response) {
        if (response.getResponseCode() != 403) return false;
        String challenge = response.getAuthenticationChallenge();
        if (challenge != null && challenge.toLowerCase(Locale.ROOT).contains("invalid_token")) return true;

        String body = response.getData();
        if (body == null) return false;
        try {
            ErrorResponse error = JsonUtils.fromJson(body, ErrorResponse.class);
            if (error == null) return false;
            String code = Objects.toString(error.error, "").toLowerCase(Locale.ROOT);
            String message = Objects.toString(error.errorMessage, "").toLowerCase(Locale.ROOT);
            return code.equals("forbiddenoperationexception") || code.equals("invalid_token")
                    || code.equals("unauthorized") || message.contains("invalid token")
                    || message.contains("invalid access token") || message.contains("expired token")
                    || message.contains("token expired") || message.contains("token has expired");
        } catch (JsonParseException ignored) {
            return false;
        }
    }

    /// Sends a friendship update to the configured provider.
    public FriendResponse updateFriend(String accessToken, @Nullable String name, @Nullable UUID uuid, FriendUpdateType updateType) throws IOException {
        return readFriendResponse(HttpRequest.PUT(friendsURL().toString())
                .json(mapOf(
                        pair("name", name),
                        pair("profileId", uuid == null ? null : uuid.toString()),
                        pair("updateType", updateType.name())))
                .authorization("Bearer", accessToken)
                .accept("application/json"));
    }

    private WebURL friendsURL() {
        @Nullable WebURL url = provider.getFriendsURL();
        if (url == null) throw new UnsupportedOperationException("Friendship endpoint unavailable");
        return url;
    }

    private static FriendResponse readFriendResponse(HttpRequest request) throws IOException {
        String body = request.getString();
        if (body.stripLeading().startsWith("<"))
            throw new UnsupportedOperationException("Friendship endpoint returned HTML");
        try {
            var json = JsonUtils.fromNonNullJson(body, com.google.gson.JsonObject.class);
            if (!json.has("friends") && !json.has("incomingRequests") && !json.has("outgoingRequests") && !json.has("empty"))
                throw new UnsupportedOperationException("Friendship endpoint returned an unrelated response");
            return JsonUtils.GSON.fromJson(json, FriendResponse.class);
        } catch (JsonParseException e) {
            throw new IOException("Malformed friendship response", e);
        }
    }

    /// Performs a GET when the payload is null, or posts the payload as JSON otherwise.
    private static String request(WebURL url, @Nullable Object payload) throws AuthenticationException {
        try {
            if (payload == null)
                return NetworkUtils.doGet(url);
            else
                return NetworkUtils.doPost(url, payload instanceof String ? (String) payload : GSON.toJson(payload), "application/json");
        } catch (IOException e) {
            throw new ServerDisconnectException(e);
        }
    }

    private final static class TextureResponse {
        public Map<TextureType, Texture> textures;
    }

    private final static class AuthenticationResponse extends ErrorResponse {
        public String accessToken;
        public String clientToken;
        public GameProfile selectedProfile;
        public List<GameProfile> availableProfiles;
        public User user;
    }

    private static class ErrorResponse {
        public String error;
        public String errorMessage;
        public String cause;
    }

    private static final Gson GSON = new GsonBuilder()
            .registerTypeAdapterFactory(ValidationTypeAdapterFactory.INSTANCE)
            .create();

    public static final String PURCHASE_URL = "https://www.xbox.com/games/store/minecraft-java-bedrock-edition-for-pc/9nxp44l49shj";
}
