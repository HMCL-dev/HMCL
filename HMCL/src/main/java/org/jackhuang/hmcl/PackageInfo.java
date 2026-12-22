// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonPrimitive;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.gson.JsonSchema;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.io.NetworkUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Objects;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Describes external packaging metadata and update policy for a packaged HMCL distribution.
///
/// The metadata file is stored outside the signed launcher JAR so official build signatures remain
/// intact across downstream and platform-specific packages.
///
/// @param schema the validated JSON schema marker read from the file
/// @param format the package format identifier (for example `deb`, `rpm`, `pacman`, `flatpak`, `scoop`),
///               or [PackageInfo#UNKNOWN_FORMAT] when a conservative fallback policy is active
/// @param packageName the package name in the target package manager, or `null` when unspecified
/// @param packageVersion the package version including any distribution revision, or `null` when unspecified
/// @param distributor the organization or repository distributing the package, or `null` when unspecified
/// @param update the policy controlling update channels, checks, prompts, and actions
@NotNullByDefault
public record PackageInfo(
        JsonSchema schema,
        String format,
        @Nullable String packageName,
        @Nullable String packageVersion,
        @Nullable String distributor,
        UpdatePolicy update
) {
    /// Current JSON schema supported for `package-info.json` files.
    public static final JsonSchema CURRENT_SCHEMA =
            new JsonSchema("package-info", new JsonSchema.Version(1, 0, 0));

    /// Default filename for the packaging metadata file.
    public static final String FILE_NAME = "package-info.json";

    /// Relative path under the launcher JAR directory where `package-info.json` is discovered automatically.
    public static final Path DEFAULT_RELATIVE_PATH = Path.of(".hmcl", "config", FILE_NAME);

    /// JVM system property overriding the path to the packaging metadata file.
    public static final String PROPERTY_PACKAGE_INFO = "hmcl.package.info";

    /// Environment variable overriding the path to the packaging metadata file.
    public static final String ENV_PACKAGE_INFO = "HMCL_PACKAGE_INFO";

    /// Sentinel format value used when a detected packaging metadata source cannot be parsed.
    public static final String UNKNOWN_FORMAT = "unknown";

    /// Validates record components and normalizes blank optional strings to `null`.
    public PackageInfo {
        Objects.requireNonNull(schema, "schema");
        Objects.requireNonNull(format, "format");
        Objects.requireNonNull(update, "update");

        format = format.trim();
        if (format.isEmpty()) {
            throw new IllegalArgumentException("Package format must not be blank");
        }
        packageName = normalizeOptional(packageName);
        packageVersion = normalizeOptional(packageVersion);
        distributor = normalizeOptional(distributor);
    }

    /// Returns the active packaging metadata for the current process, or `null` for standalone builds.
    public static @Nullable PackageInfo getCurrent() {
        return Holder.CURRENT;
    }

    /// Creates a conservative fallback policy that disables in-place self-updates when a detected
    /// packaging metadata file is unreadable or invalid.
    public static PackageInfo fallback() {
        return new PackageInfo(
                CURRENT_SCHEMA,
                UNKNOWN_FORMAT,
                null,
                null,
                null,
                UpdatePolicy.managedDefault()
        );
    }

    /// Returns whether this instance represents the conservative fallback for an unreadable metadata file.
    public boolean isFallback() {
        return UNKNOWN_FORMAT.equals(format);
    }

    /// Locates the adjacent metadata entry, including a symbolic link with a missing target.
    /// If the entry's existence cannot be determined, callers must still treat it as a possible package marker.
    ///
    /// @param executableOrJar the launcher JAR or executable path to inspect
    /// @return the candidate path, or `null` if there is no launcher directory or the entry is known to be absent
    public static @Nullable Path findAdjacentFile(@Nullable Path executableOrJar) {
        if (executableOrJar == null) {
            return null;
        }
        @Nullable Path parent = executableOrJar.toAbsolutePath().normalize().getParent();
        if (parent == null) {
            return null;
        }
        Path candidate = parent.resolve(DEFAULT_RELATIVE_PATH);
        return Files.notExists(candidate, LinkOption.NOFOLLOW_LINKS) ? null : candidate;
    }

    /// Parses a validated [PackageInfo] from a JSON object.
    ///
    /// @param jsonObject the root JSON object of `package-info.json`
    /// @return the parsed packaging metadata
    /// @throws JsonParseException if the schema is incompatible or any field is malformed
    public static PackageInfo parse(JsonObject jsonObject) throws JsonParseException {
        Objects.requireNonNull(jsonObject, "jsonObject");

        JsonSchema.CompatibilityResult compatibility = JsonSchema.check(jsonObject, CURRENT_SCHEMA);
        if (!compatibility.readable()) {
            throw new JsonParseException("Incompatible package-info schema (" + compatibility.status() + "): "
                    + (compatibility.actual() != null ? compatibility.actual() : compatibility.invalidValue()));
        }

        JsonSchema actualSchema = Objects.requireNonNull(compatibility.actual());
        String format = readRequiredString(jsonObject, "format");
        if (UNKNOWN_FORMAT.equals(format)) {
            throw new JsonParseException("Package format 'unknown' is reserved");
        }

        @Nullable String packageName = readOptionalString(jsonObject, "packageName");
        @Nullable String packageVersion = readOptionalString(jsonObject, "packageVersion");
        @Nullable String distributor = readOptionalString(jsonObject, "distributor");

        UpdatePolicy updatePolicy;
        @Nullable JsonElement updateElement = jsonObject.get("update");
        if (updateElement == null || updateElement.isJsonNull()) {
            updatePolicy = UpdatePolicy.managedDefault();
        } else if (updateElement instanceof JsonObject updateObject) {
            updatePolicy = parseUpdatePolicy(updateObject);
        } else {
            throw new JsonParseException("Expected 'update' to be a JSON object, got: " + updateElement);
        }

        return new PackageInfo(
                actualSchema,
                format,
                packageName,
                packageVersion,
                distributor,
                updatePolicy
        );
    }

    /// Loads the first nonblank override (system property before environment variable), otherwise
    /// `config/package-info.json` under `installDataHome`. Returns `null` if the default file is absent
    /// and no override is set, or [#fallback()] if the selected source cannot be read or parsed.
    static @Nullable PackageInfo load(
            @Nullable String propertyValue,
            @Nullable String envValue,
            Path installDataHome) {
        @Nullable Path candidate;
        if (StringUtils.isNotBlank(propertyValue)) {
            candidate = tryResolveExplicitPath(PROPERTY_PACKAGE_INFO, propertyValue);
            if (candidate == null) {
                return fallback();
            }
        } else if (StringUtils.isNotBlank(envValue)) {
            candidate = tryResolveExplicitPath(ENV_PACKAGE_INFO, envValue);
            if (candidate == null) {
                return fallback();
            }
        } else {
            candidate = installDataHome.resolve("config").resolve(FILE_NAME);
            if (Files.notExists(candidate, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
        }

        if (!Files.isRegularFile(candidate)) {
            LOG.warning("Package info file is missing or not a regular file: " + candidate
                    + "; disabling in-place self-update as a precaution");
            return fallback();
        }

        try {
            @Nullable JsonObject jsonObject = JsonUtils.fromJsonFile(candidate, JsonObject.class);
            if (jsonObject == null) {
                LOG.warning("Package info file is empty: " + candidate
                        + "; disabling in-place self-update as a precaution");
                return fallback();
            }
            return parse(jsonObject);
        } catch (IOException | JsonParseException e) {
            LOG.warning("Failed to load package info from " + candidate
                    + "; disabling in-place self-update as a precaution", e);
            return fallback();
        }
    }

    /// Formats a single-line summary suitable for startup diagnostics in the launcher log.
    public String toLogSummary() {
        StringBuilder builder = new StringBuilder(format);
        builder.append(" (");
        if (packageName != null) {
            builder.append("package=").append(packageName).append(", ");
        }
        if (packageVersion != null) {
            builder.append("version=").append(packageVersion).append(", ");
        }
        if (distributor != null) {
            builder.append("distributor=").append(distributor).append(", ");
        }
        builder.append("channelLocked=").append(update.channelLocked());
        builder.append(", update=").append(update.mode().modeName());
        builder.append(')');
        return builder.toString();
    }

    /// Resolves an explicit file path from a system property or environment variable.
    private static @Nullable Path tryResolveExplicitPath(String sourceName, String rawPath) {
        try {
            return Path.of(rawPath.trim()).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            LOG.warning("Invalid path in " + sourceName + ": " + rawPath
                    + "; disabling in-place self-update as a precaution", e);
            return null;
        }
    }

    /// Parses the nested `update` JSON object into an [UpdatePolicy].
    private static UpdatePolicy parseUpdatePolicy(JsonObject updateObject) throws JsonParseException {
        @Nullable String modeName = readOptionalString(updateObject, "mode");
        UpdateMode mode;
        if (modeName == null) {
            mode = UpdateMode.MANAGED;
        } else {
            @Nullable UpdateMode parsedMode = UpdateMode.fromName(modeName);
            if (parsedMode == null) {
                throw new JsonParseException("Unsupported update mode: " + modeName);
            }
            mode = parsedMode;
        }

        boolean defaultCheck = mode == UpdateMode.MANUAL;
        boolean check = mode != UpdateMode.DISABLED && readOptionalBoolean(updateObject, "check", defaultCheck);

        boolean defaultAutoPrompt = mode == UpdateMode.MANUAL && check;
        boolean autoPrompt = check && readOptionalBoolean(updateObject, "autoPrompt", defaultAutoPrompt);
        boolean channelLocked = readOptionalBoolean(updateObject, "channelLocked", true);

        @Nullable String downloadUrl = readOptionalString(updateObject, "downloadUrl");
        if (downloadUrl != null) {
            @Nullable WebURL parsedUrl = NetworkUtils.toWebURLOrNull(downloadUrl);
            if (parsedUrl == null || !NetworkUtils.isHttpUri(parsedUrl)) {
                throw new JsonParseException("Invalid update downloadUrl (must be an HTTP or HTTPS URL): " + downloadUrl);
            }
        }

        @Nullable String command = readOptionalString(updateObject, "command");
        if (command != null && (command.indexOf('\n') >= 0 || command.indexOf('\r') >= 0)) {
            throw new JsonParseException("Update command must be a single line");
        }

        return new UpdatePolicy(mode, check, autoPrompt, channelLocked, downloadUrl, command);
    }

    /// Reads a required non-blank string property from `object`.
    private static String readRequiredString(JsonObject object, String memberName) throws JsonParseException {
        @Nullable String value = readOptionalString(object, memberName);
        if (value == null) {
            throw new JsonParseException("Missing or blank required string member '" + memberName + "'");
        }
        return value;
    }

    /// Reads an optional string property from `object`, normalizing blank values to `null`.
    private static @Nullable String readOptionalString(JsonObject object, String memberName) throws JsonParseException {
        @Nullable JsonElement element = object.get(memberName);
        if (element == null || element.isJsonNull()) {
            return null;
        }
        if (!(element instanceof JsonPrimitive primitive) || !primitive.isString()) {
            throw new JsonParseException("Expected '" + memberName + "' to be a string, got: " + element);
        }
        return normalizeOptional(primitive.getAsString());
    }

    /// Reads an optional boolean property from `object`.
    private static boolean readOptionalBoolean(JsonObject object, String memberName, boolean defaultValue)
            throws JsonParseException {
        @Nullable JsonElement element = object.get(memberName);
        if (element == null || element.isJsonNull()) {
            return defaultValue;
        }
        if (!(element instanceof JsonPrimitive primitive) || !primitive.isBoolean()) {
            throw new JsonParseException("Expected '" + memberName + "' to be a boolean, got: " + element);
        }
        return primitive.getAsBoolean();
    }

    /// Trims an optional string and converts empty or whitespace-only strings to `null`.
    private static @Nullable String normalizeOptional(@Nullable String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /// Lazily loads the process-wide [PackageInfo] after the logger has been initialized.
    @NotNullByDefault
    private static final class Holder {
        /// Cached process-wide packaging metadata, or `null` when running as a standalone build.
        private static final @Nullable PackageInfo CURRENT = load(
                System.getProperty(PROPERTY_PACKAGE_INFO),
                System.getenv(ENV_PACKAGE_INFO),
                Metadata.HMCL_INSTALL_DATA_HOME
        );

        /// Prevents instantiation.
        private Holder() {
        }
    }

    /// Defines how updates are delivered and presented for a packaged HMCL installation.
    @NotNullByDefault
    public enum UpdateMode {
        /// Checks for updates and guides the user to download a replacement package externally.
        MANUAL("manual"),

        /// Delegates updates to an external package manager or repository.
        MANAGED("managed"),

        /// Completely disables update checks and update UI actions.
        DISABLED("disabled");

        /// Serialized JSON identifier for this update mode.
        private final String modeName;

        /// Creates an update mode with its serialized JSON name.
        UpdateMode(String modeName) {
            this.modeName = modeName;
        }

        /// Returns the serialized JSON identifier for this mode.
        public String modeName() {
            return modeName;
        }

        /// Resolves an [UpdateMode] from its serialized JSON name, or `null` if unknown.
        public static @Nullable UpdateMode fromName(String name) {
            return switch (name) {
                case "manual" -> MANUAL;
                case "managed" -> MANAGED;
                case "disabled" -> DISABLED;
                default -> null;
            };
        }
    }

    /// Configures update checking, startup notifications, and external update guidance for a package.
    ///
    /// @param mode the high-level update handling strategy
    /// @param check whether background update checks against HMCL's update server are permitted
    /// @param autoPrompt whether startup update notifications and automatic dialogs are permitted
    /// @param channelLocked whether checks are restricted to the build's own channel with previews excluded.
    ///                      Defaults to `true` when omitted from the JSON policy.
    /// @param downloadUrl optional HTTP(S) URL opened when the user chooses to download an update manually
    /// @param command optional single-line shell command shown or copied for package-manager updates
    @NotNullByDefault
    public record UpdatePolicy(
            UpdateMode mode,
            boolean check,
            boolean autoPrompt,
            boolean channelLocked,
            @Nullable String downloadUrl,
            @Nullable String command
    ) {
        /// Enforces consistency between `mode`, `check`, and `autoPrompt`, and normalizes optional strings.
        public UpdatePolicy {
            Objects.requireNonNull(mode, "mode");
            if (mode == UpdateMode.DISABLED) {
                check = false;
                autoPrompt = false;
            } else if (!check) {
                autoPrompt = false;
            }
            downloadUrl = normalizeOptional(downloadUrl);
            command = normalizeOptional(command);
        }

        /// Returns the default policy for package-manager-managed installations.
        public static UpdatePolicy managedDefault() {
            return new UpdatePolicy(UpdateMode.MANAGED, false, false, true, null, null);
        }

        /// Returns the external download URL to open, falling back to [Metadata#DOWNLOAD_URL].
        public String resolveDownloadUrl() {
            return downloadUrl != null ? downloadUrl : Metadata.DOWNLOAD_URL;
        }
    }
}
