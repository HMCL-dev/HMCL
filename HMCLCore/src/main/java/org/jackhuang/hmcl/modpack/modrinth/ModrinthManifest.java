// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.modpack.modrinth;

import com.google.gson.JsonParseException;
import org.jackhuang.hmcl.addon.RemoteAddon;
import org.jackhuang.hmcl.modpack.ModpackFile;
import org.jackhuang.hmcl.modpack.ModpackManifest;
import org.jackhuang.hmcl.modpack.ModpackProvider;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.gson.JsonSerializable;
import org.jackhuang.hmcl.util.gson.TolerableValidationException;
import org.jackhuang.hmcl.util.gson.Validation;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/// Modrinth modpack index (`modrinth.index.json`).
@NotNullByDefault
public class ModrinthManifest implements ModpackManifest.SupportOptional, Validation {

    /// The game id, typically `minecraft`.
    private final String game;

    /// The Modrinth index format version.
    private final int formatVersion;

    /// The pack version id.
    private final String versionId;

    /// The pack display name.
    private final String name;

    /// The pack summary, or `null`.
    private final @Nullable String summary;

    /// Declared files in the pack.
    private final List<File> files;

    /// Dependency versions such as `minecraft` and loaders.
    private final Map<String, String> dependencies;

    /// Creates a Modrinth index.
    ///
    /// @param game          the game id
    /// @param formatVersion the format version
    /// @param versionId     the pack version id
    /// @param name          the pack name
    /// @param summary       the summary, or `null`
    /// @param files         the files
    /// @param dependencies  the dependency map
    public ModrinthManifest(String game, int formatVersion, String versionId, String name, @Nullable String summary, List<File> files, Map<String, String> dependencies) {
        this.game = game;
        this.formatVersion = formatVersion;
        this.versionId = versionId;
        this.name = name;
        this.summary = summary;
        this.files = files;
        this.dependencies = dependencies;
    }

    /// Returns the game id.
    ///
    /// @return the game id
    public String getGame() {
        return game;
    }

    /// Returns the format version.
    ///
    /// @return the format version
    public int getFormatVersion() {
        return formatVersion;
    }

    /// Returns the pack version id.
    ///
    /// @return the version id
    public String getVersionId() {
        return versionId;
    }

    /// Returns the pack name.
    ///
    /// @return the name
    public String getName() {
        return name;
    }

    /// Returns the summary, or an empty string when absent.
    ///
    /// @return the summary
    public String getSummary() {
        return summary == null ? "" : summary;
    }

    @Override
    public @Unmodifiable List<File> getFiles() {
        return files;
    }

    /// Returns a copy with a different file list.
    ///
    /// @param files the new files
    /// @return the updated manifest
    public ModrinthManifest withFiles(List<File> files) {
        return new ModrinthManifest(game, formatVersion, versionId, name, summary, files, dependencies);
    }

    /// Returns dependency versions such as Minecraft and loaders.
    ///
    /// @return the dependency map
    public Map<String, String> getDependencies() {
        return dependencies;
    }

    /// Returns the Minecraft version from dependencies.
    ///
    /// @return the Minecraft version
    public String getGameVersion() {
        return dependencies.get("minecraft");
    }

    @Override
    public ModpackProvider.SupportOptional getProvider() {
        return ModrinthModpackProvider.INSTANCE;
    }

    @Override
    public void validate() throws JsonParseException, TolerableValidationException {
        if (dependencies == null || dependencies.get("minecraft") == null) {
            throw new JsonParseException("missing Modrinth.dependencies.minecraft");
        }
    }

    /// A file entry in a Modrinth index.
    @JsonSerializable
    @NotNullByDefault
    public record File(
            String path,
            Map<String, String> hashes,
            @Nullable Map<String, String> env,
            List<String> downloads,
            int fileSize,
            @Nullable RemoteAddon remoteAddon,
            boolean addonQueried) implements Validation, ModpackFile {

        /// Creates a file entry that has not been queried for remote addon metadata.
        ///
        /// @param path      the relative path
        /// @param hashes    the hashes
        /// @param env       the environment map, or `null`
        /// @param downloads the download URLs
        /// @param fileSize  the file size
        public File(String path, Map<String, String> hashes, @Nullable Map<String, String> env, List<String> downloads, int fileSize) {
            this(path, hashes, env, downloads, fileSize, null, false);
        }

        @Override
        public void validate() throws JsonParseException {
            if (StringUtils.isBlank(path))
                throw new JsonParseException("Modrinth file path is missing.");
            Path normalizedPath = Path.of(path).normalize();
            if (normalizedPath.isAbsolute() || normalizedPath.startsWith(".."))
                throw new JsonParseException("Modrinth file path escapes the instance directory: " + path);
            if (hashes == null || !DigestUtils.isSha512Digest(hashes.get("sha512")))
                throw new JsonParseException("Modrinth file sha512 is missing or invalid.");
            if (env != null && !env.containsKey("client"))
                throw new JsonParseException("Modrinth file env must contain a client key when present.");
            if (downloads == null || downloads.isEmpty())
                throw new JsonParseException("Modrinth file downloads are missing.");
        }

        @Override
        public String key() {
            return "modrinth:" + Objects.requireNonNull(hashes.get("sha512"), "sha512") + ":" + path;
        }

        @Override
        public String fileName() {
            return Path.of(path).getFileName().toString();
        }

        /// Returns a copy marked as queried, with the given remote addon metadata.
        ///
        /// @param remoteAddon the remote addon, or `null` when not found
        /// @return the updated file entry
        public File withAddon(@Nullable RemoteAddon remoteAddon) {
            return new File(path, hashes, env, downloads, fileSize, remoteAddon, true);
        }

        @Override
        public boolean optional() {
            return env != null && "optional".equals(env.get("client"));
        }

        @Override
        public boolean equals(Object o) {
            return this == o || o instanceof File file
                    && fileSize == file.fileSize
                    && path.equals(file.path)
                    && hashes.equals(file.hashes)
                    && Objects.equals(env, file.env)
                    && downloads.equals(file.downloads);
        }

        @Override
        public int hashCode() {
            return Objects.hash(path, hashes, env, downloads, fileSize);
        }

        @Override
        public boolean looksLike(ModpackFile other) {
            if (!(other instanceof File file))
                return false;
            if (other == this)
                return true;

            // If the sha512 hashes match, or the download URLs intersect
            // They are exactly the same file.
            if (Objects.equals(hashes.get("sha512"), file.hashes.get("sha512")) || !Collections.disjoint(downloads, file.downloads))
                return true;

            // Otherwise, we are going to consider heuristics based on file name and urls

            // If the file paths are identical, we guess they are similar files
            if (path.equals(file.path))
                return true;

            // If the two files are in same mod project on Modrinth, Github, or Gitlab
            // with the base file name matching and only version differing, we consider them similar
            Set<Object> descriptions = downloads.stream()
                .map(File::describeUrl)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
            if (!descriptions.isEmpty()
                    && file.downloads.stream().map(File::describeUrl).filter(Objects::nonNull).anyMatch(descriptions::contains))
                return true;

            return false;
        }

        /// Matches `<name><separator><version>.<extension>`, retaining the first name segment and final extension.
        /// Separators `-`, `_` and spaces are accepted, repository names may contain `.`, and raw URLs may
        /// point directly at files in the repository root. Optional query strings and fragments are ignored.
        private static final @Unmodifiable List<Pattern> URL_PATTERNS = Stream.of(
            "^https://cdn\\.modrinth\\.com/data/([a-zA-Z0-9]+)/versions/[a-zA-Z0-9]+/([^/?#\\-_ ]+)[-_ ][^/?#]+\\.([^./?#]+)(?:\\?[^#]*)?(?:#.*)?$",
            "^https://github\\.com/([a-zA-Z0-9_.-]+)/([a-zA-Z0-9_.-]+)/releases/download/[^/?#]+/([^/?#\\-_ ]+)[-_ ][^/?#]+\\.([^./?#]+)(?:\\?[^#]*)?(?:#.*)?$",
            "^https://github\\.com/([a-zA-Z0-9_.-]+)/([a-zA-Z0-9_.-]+)/releases/latest/download/([^/?#\\-_ ]+)[-_ ][^/?#]+\\.([^./?#]+)(?:\\?[^#]*)?(?:#.*)?$",
            "^https://raw\\.githubusercontent\\.com/([a-zA-Z0-9_.-]+)/([a-zA-Z0-9_.-]+)/[^/?#]+/(?:([^?#]+?)/)?([^/?#\\-_ ]+)[-_ ][^/?#]+\\.([^./?#]+)(?:\\?[^#]*)?(?:#.*)?$",
            "^https://gitlab\\.com/([a-zA-Z0-9_.-]+)/([a-zA-Z0-9_.-]+)/-/releases/[^/?#]+/downloads/([^/?#\\-_ ]+)[-_ ][^/?#]+\\.([^./?#]+)(?:\\?[^#]*)?(?:#.*)?$",
            "^https://gitlab\\.com/([a-zA-Z0-9_.-]+)/([a-zA-Z0-9_.-]+)/-/releases/permalink/latest/downloads/([^/?#\\-_ ]+)[-_ ][^/?#]+\\.([^./?#]+)(?:\\?[^#]*)?(?:#.*)?$",
            "^https://gitlab\\.com/([a-zA-Z0-9_.-]+)/([a-zA-Z0-9_.-]+)/-/raw/[^/?#]+/(?:([^?#]+?)/)?([^/?#\\-_ ]+)[-_ ][^/?#]+\\.([^./?#]+)(?:\\?[^#]*)?(?:#.*)?$"
        ).map(Pattern::compile).toList();

        // Strip the version infomation and describe the URL components
        private static Object describeUrl(String url) {
            if (url == null) return null;
            // Percent-encoded spaces are common in released artifact names; treat them as literal spaces
            // so the separator heuristics see the same shape as unescaped file names.
            String normalized = url.replace("%20", " ");
            // Format: [matched_url_pattern, captured_group_1, captured_group_2, ...]
            return URL_PATTERNS.stream()
                .map(p -> p.matcher(normalized))
                .filter(Matcher::matches)
                .findFirst()
                .map(m -> Stream.concat(
                    Stream.of(m.pattern()),
                    IntStream.rangeClosed(1, m.groupCount()).mapToObj(m::group)
                ).toList()).orElse(null);
        }
    }
}
