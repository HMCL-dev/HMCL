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
///               or `"unknown"` when a conservative fallback policy is active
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
    private static final String FILE_NAME = "package-info.json";

    /// Sentinel format value used when a detected packaging metadata source cannot be parsed.
    private static final String UNKNOWN_FORMAT = "unknown";

    /// Conservative fallback policy that disables in-place self-updates when a detected
    /// packaging metadata file is unreadable or invalid.
    private static final PackageInfo FALLBACK = new PackageInfo(
            CURRENT_SCHEMA,
            UNKNOWN_FORMAT,
            null,
            null,
            null,
            UpdatePolicy.MANAGED_DEFAULT
    );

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

    /// Returns the packaging metadata cached on first access. If no path is configured and
    /// `config/package-info.json` is absent from [Metadata#HMCL_INSTALL_DATA_HOME], returns `null`.
    /// An invalid path or unreadable or malformed file selects the conservative fallback policy.
    public static @Nullable PackageInfo getCurrent() {
        return Holder.CURRENT;
    }

    /// Returns whether this instance represents the conservative fallback for an unreadable metadata file.
    public boolean isFallback() {
        return UNKNOWN_FORMAT.equals(format);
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
        @Nullable String format = readOptionalString(jsonObject, "format");
        if (format == null) {
            throw new JsonParseException("Missing or blank required string member 'format'");
        }
        if (UNKNOWN_FORMAT.equals(format)) {
            throw new JsonParseException("Package format 'unknown' is reserved");
        }

        @Nullable String packageName = readOptionalString(jsonObject, "packageName");
        @Nullable String packageVersion = readOptionalString(jsonObject, "packageVersion");
        @Nullable String distributor = readOptionalString(jsonObject, "distributor");

        UpdatePolicy updatePolicy;
        @Nullable JsonElement updateElement = jsonObject.get("update");
        if (updateElement == null || updateElement.isJsonNull()) {
            updatePolicy = UpdatePolicy.MANAGED_DEFAULT;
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
        boolean check = readOptionalBoolean(updateObject, "check", defaultCheck);
        if (mode == UpdateMode.DISABLED) {
            check = false;
        }

        boolean defaultAutoPrompt = mode == UpdateMode.MANUAL && check;
        boolean autoPrompt = readOptionalBoolean(updateObject, "autoPrompt", defaultAutoPrompt);
        if (!check) {
            autoPrompt = false;
        }
        boolean channelLocked = readOptionalBoolean(updateObject, "channelLocked", true);

        @Nullable String downloadUrl = readOptionalString(updateObject, "downloadUrl");
        if (downloadUrl != null) {
            if (downloadUrl.indexOf('\n') >= 0 || downloadUrl.indexOf('\r') >= 0) {
                throw new JsonParseException("Invalid update downloadUrl (must be a single line): " + downloadUrl);
            }
            @Nullable WebURL parsedUrl = NetworkUtils.toWebURLOrNull(downloadUrl);
            if (parsedUrl == null || !NetworkUtils.isHttpUri(parsedUrl)) {
                throw new JsonParseException("Invalid update downloadUrl (must be an HTTP or HTTPS URL): " + downloadUrl);
            }
            downloadUrl = parsedUrl.toString();
        }

        @Nullable String command = readOptionalString(updateObject, "command");
        if (command != null && (command.indexOf('\n') >= 0 || command.indexOf('\r') >= 0)) {
            throw new JsonParseException("Update command must be a single line");
        }

        return new UpdatePolicy(mode, check, autoPrompt, channelLocked, downloadUrl, command);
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
        private static final @Nullable PackageInfo CURRENT;

        static {
            @Nullable String override = System.getProperty("hmcl.package.info", System.getenv("HMCL_PACKAGE_INFO"));
            @Nullable PackageInfo current = null;
            @Nullable Path file = null;
            try {
                boolean explicit = StringUtils.isNotBlank(override);
                file = explicit
                        ? Path.of(override.trim()).toAbsolutePath().normalize()
                        : Metadata.HMCL_INSTALL_DATA_HOME.resolve("config").resolve(FILE_NAME);
                if (explicit || !Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
                    if (!Files.isRegularFile(file)) {
                        throw new IOException("Missing or non-regular package info file: " + file);
                    }
                    @Nullable JsonObject json = JsonUtils.fromJsonFile(file, JsonObject.class);
                    if (json == null) {
                        throw new JsonParseException("Empty package info file: " + file);
                    }
                    current = parse(json);
                }
            } catch (InvalidPathException | IOException | JsonParseException e) {
                String source = file != null ? file.toString() : Objects.requireNonNullElse(override, "<default>");
                LOG.warning("Failed to load package info from " + source + "; disabling in-place self-update as a precaution", e);
                current = FALLBACK;
            }
            CURRENT = current;
        }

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
        /// Default policy for package-manager-managed installations.
        static final UpdatePolicy MANAGED_DEFAULT =
                new UpdatePolicy(UpdateMode.MANAGED, false, false, true, null, null);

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

        /// Returns the external download URL to open, falling back to [Metadata#DOWNLOAD_URL].
        public String resolveDownloadUrl() {
            return downloadUrl != null ? downloadUrl : Metadata.DOWNLOAD_URL;
        }
    }
}
