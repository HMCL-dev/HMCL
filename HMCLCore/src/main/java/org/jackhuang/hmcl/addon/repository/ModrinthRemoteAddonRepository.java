// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.repository;

import com.google.gson.annotations.SerializedName;
import com.google.gson.reflect.TypeToken;
import org.jackhuang.hmcl.addon.AddonLoader;
import org.jackhuang.hmcl.addon.RemoteAddon;
import org.jackhuang.hmcl.addon.RemoteAddonRepository;
import org.jackhuang.hmcl.download.DownloadCandidate;
import org.jackhuang.hmcl.download.DownloadCandidates;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.util.*;
import org.jackhuang.hmcl.util.gson.JsonSerializable;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.io.HttpRequest;
import org.jackhuang.hmcl.util.io.NetworkUtils;
import org.jackhuang.hmcl.util.io.NoCandidatesException;
import org.jackhuang.hmcl.util.io.ResponseCodeException;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.jackhuang.hmcl.util.Lang.mapOf;
import static org.jackhuang.hmcl.util.Pair.pair;
import static org.jackhuang.hmcl.util.gson.JsonUtils.listTypeOf;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// @see <a href="https://docs.modrinth.com/api">Modrinth API Doc</a>
public final class ModrinthRemoteAddonRepository implements RemoteAddonRepository {

    private static final ModrinthRemoteAddonRepository INSTANCE = new ModrinthRemoteAddonRepository();

    public static ModrinthRemoteAddonRepository getInstance() {
        return INSTANCE;
    }

    private static final Comparator<String> TAG_COMPARATOR = PriorityComparator.of(
            List.of("babric",
                    "bta-babric",
                    "bukkit",
                    "bungeecord",
                    "canvas",
                    "datapack",
                    "fabric",
                    "folia",
                    "forge",
                    "geyser",
                    "iris",
                    "java-agent",
                    "legacy-fabric",
                    "liteloader",
                    "minecraft",
                    "modloader",
                    "mrpack",
                    "neoforge",
                    "nilloader",
                    "optifine",
                    "ornith",
                    "paper",
                    "purpur",
                    "quilt",
                    "rift",
                    "spigot",
                    "sponge",
                    "vanilla",
                    "velocity",
                    "waterfall"),
            Comparator.naturalOrder(),
            false
    );

    @Nullable
    private static RemoteAddon.Type toAddonType(String projectType) {
        return switch (projectType) {
            case "modpack" -> RemoteAddon.Type.MODPACK;
            case "resourcepack" -> RemoteAddon.Type.RESOURCE_PACK;
            case "shader" -> RemoteAddon.Type.SHADER_PACK;
            case "mod" -> RemoteAddon.Type.MOD;
            default -> null;
        };
    }

    private static @Nullable String toProjectType(RemoteAddon.Type type) {
        return switch (type) {
            case MOD -> "mod";
            case MODPACK -> "modpack";
            case RESOURCE_PACK -> "resourcepack";
            case SHADER_PACK -> "shader";
            default -> null;
        };
    }

    private static final Semaphore SEMAPHORE = new Semaphore(32);

    private static final String PREFIX = "https://api.modrinth.com";

    private static final String BASE = "https://modrinth.com";

    private ModrinthRemoteAddonRepository() {
    }

    @Override
    public boolean isAvailable() {
        return true;
    }

    @Override
    public String getApiBaseUrl() {
        return PREFIX;
    }

    @Override
    public String getBaseUrl() {
        return BASE;
    }

    private static String convertSortType(SortType sortType) {
        return switch (sortType) {
            case RELEVANCY -> "relevance";
            case POPULARITY -> "follows";
            case DATE_CREATED -> "newest";
            case LAST_UPDATED -> "updated";
            case TOTAL_DOWNLOADS -> "downloads";
        };
    }

    @Unmodifiable
    private static List<String> sortDisplayCategories(@Nullable List<String> displayCategories) {
        return displayCategories != null && !displayCategories.isEmpty()
                ? displayCategories.stream().sorted(TAG_COMPARATOR).toList()
                : List.of();
    }

    @Override
    public SearchResult search(DownloadProvider downloadProvider, RemoteAddon.Type type, String gameVersion, @Nullable RemoteAddonRepository.Category category, int pageOffset, int pageSize, String searchFilter, SortType sort, SortOrder sortOrder) throws IOException {
        String projectType = toProjectType(type);
        if (projectType == null) return SearchResult.empty();
        SEMAPHORE.acquireUninterruptibly();
        try {
            List<List<String>> facets = new ArrayList<>();
            facets.add(Collections.singletonList("project_type:" + projectType));
            if (StringUtils.isNotBlank(gameVersion)) {
                facets.add(Collections.singletonList("versions:" + gameVersion));
            }
            if (category != null && StringUtils.isNotBlank(category.id())) {
                facets.add(Collections.singletonList("categories:" + category.id()));
            }
            Map<String, String> query = mapOf(
                    pair("query", searchFilter),
                    pair("facets", JsonUtils.UGLY_GSON.toJson(facets)),
                    pair("offset", Integer.toString(pageOffset * pageSize)),
                    pair("limit", Integer.toString(pageSize)),
                    pair("index", convertSortType(sort))
            );

            DownloadCandidates candidates = downloadProvider.getVersionListCandidates(NetworkUtils.withQuery(PREFIX + "/v2/search", query));
            IOException exception = null;
            for (DownloadCandidate candidate : candidates.getCandidates()) {
                try {
                    LOG.info("Fetching " + candidate.displayUrl());
                    Response<ProjectSearchResult> response = HttpRequest.GET(candidate.displayUrl())
                            .getJson(Response.typeOf(ProjectSearchResult.class));
                    return new SearchResult(response.getHits().stream().map(ProjectSearchResult::toAddon), (int) Math.ceil((double) response.totalHits / pageSize));
                } catch (IOException e) {
                    LOG.warning("Failed to search addons: " + candidate, e);

                    IOException wrapper = new IOException("Failed to search addons: " + candidate, e);
                    if (candidates.getCandidates().size() == 1) {
                        exception = wrapper;
                    } else {
                        if (exception == null) {
                            exception = new IOException("Failed to search addons");
                        }
                        exception.addSuppressed(wrapper);
                    }
                }
            }

            throw exception != null ? exception : new NoCandidatesException();
        } finally {
            SEMAPHORE.release();
        }
    }

    @Override
    public Optional<RemoteAddon.Version> getRemoteVersionByLocalFile(Path file) throws IOException {
        return getRemoteVersionBySHA1(DigestUtils.digestToString("SHA-1", file));
    }

    /// Looks up a Modrinth version by file SHA-1 hash.
    ///
    /// @param sha1 the SHA-1 digest of the file
    /// @return the matching remote version, or empty when not found
    /// @throws IOException if the Modrinth request fails for a reason other than 404 / missing file
    public Optional<RemoteAddon.Version> getRemoteVersionBySHA1(String sha1) throws IOException {
        SEMAPHORE.acquireUninterruptibly();
        try {
            ProjectVersion projectVersion = HttpRequest.GET(PREFIX + "/v2/version_file/" + sha1,
                            pair("algorithm", "sha1"))
                    .getJson(ProjectVersion.class);
            return projectVersion.toVersion(sha1);
        } catch (ResponseCodeException e) {
            if (e.getResponseCode() == 404) {
                return Optional.empty();
            } else {
                throw e;
            }
        } catch (NoSuchFileException e) {
            return Optional.empty();
        } finally {
            SEMAPHORE.release();
        }
    }

    @Override
    public @Unmodifiable Map<Path, RemoteAddon.Version> getRemoteVersionsByLocalFiles(Collection<Path> files) throws IOException {
        SimpleMultimap<String, Path, List<Path>> hashes = new SimpleMultimap<>(Lang.newHashMap(files.size()), ArrayList::new);
        for (Path file : files) {
            String sha1;
            try {
                sha1 = DigestUtils.digestToString("SHA-1", file);
            } catch (IOException e) {
                LOG.warning("Failed to calculate SHA-1 for '%s', will skip".formatted(file), e);
                continue;
            }
            hashes.put(sha1.toLowerCase(Locale.ROOT), file);
        }

        Map<String, RemoteAddon.Version> hashToVersions = getRemoteVersionsBySHA1(hashes.keys());
        Map<Path, RemoteAddon.Version> result = Lang.newHashMap(hashToVersions.size());
        for (Map.Entry<String, RemoteAddon.Version> entry : hashToVersions.entrySet()) {
            String s = entry.getKey().toLowerCase(Locale.ROOT);
            RemoteAddon.Version version = entry.getValue();
            hashes.get(s).forEach(p -> result.put(p, version));
        }

        return result.isEmpty() ? Map.of() : Collections.unmodifiableMap(result);
    }

    /// Looks up Modrinth versions by a set of file SHA-1 hash.
    ///
    /// @param sha1Collection the SHA-1 digests of the files
    /// @return the matching remote versions
    /// @throws IOException if the Modrinth request fails
    public @Unmodifiable Map<String, RemoteAddon.Version> getRemoteVersionsBySHA1(Collection<String> sha1Collection) throws IOException {
        if (sha1Collection.isEmpty()) return Map.of();

        SEMAPHORE.acquireUninterruptibly();
        try {
            List<String> sha1List = new ArrayList<>(new LinkedHashSet<>(sha1Collection));
            Map<String, ProjectVersion> projectVersions = Lang.newHashMap(sha1List.size());

            int index = 0;
            while (index < sha1List.size()) {
                var list = sha1List.subList(index, index = Math.min(index + 400, sha1List.size()));
                projectVersions.putAll(HttpRequest.POST(PREFIX + "/v2/version_files")
                        .json(mapOf(pair("algorithm", "sha1"), pair("hashes", list)))
                        .retry(3)
                        .getJson(new TypeToken<>() {
                        }));
            }

            if (projectVersions.isEmpty()) {
                return Map.of();
            }

            Map<String, RemoteAddon.Version> result = Lang.newHashMap(projectVersions.size());
            for (Map.Entry<String, ProjectVersion> entry : projectVersions.entrySet()) {
                String s = entry.getKey();
                ProjectVersion projectVersion = entry.getValue();
                if (projectVersion != null) {
                    try {
                        projectVersion.toVersion().ifPresent(v -> result.put(s, v));
                    } catch (IllegalStateException ignored) {
                    }
                }
            }
            return Collections.unmodifiableMap(result);
        } finally {
            SEMAPHORE.release();
        }
    }

    @Override
    public RemoteAddon getAddonById(DownloadProvider downloadProvider, String id) throws IOException {
        SEMAPHORE.acquireUninterruptibly();
        try {
            id = StringUtils.removePrefix(id, "local-");
            DownloadCandidates candidates = downloadProvider.getVersionListCandidates(PREFIX + "/v2/project/" + id);
            IOException exception = null;

            for (DownloadCandidate candidate : candidates.getCandidates()) {
                try {
                    Project project = HttpRequest.GET(candidate.displayUrl()).getJson(Project.class);
                    return project.toAddon();
                } catch (IOException e) {
                    IOException wrapper = new IOException("Failed to get addon: " + candidate, e);
                    if (candidates.getCandidates().size() == 1) {
                        exception = wrapper;
                    } else {
                        if (exception == null) {
                            exception = new IOException("Failed to get addon");
                        }
                        exception.addSuppressed(wrapper);
                    }
                }
            }

            throw exception != null ? exception : new NoCandidatesException();
        } finally {
            SEMAPHORE.release();
        }
    }

    @Override
    public RemoteAddon resolveDependency(DownloadProvider downloadProvider, String id) throws IOException {
        try {
            return getAddonById(downloadProvider, id);
        } catch (IOException e) {
            if (e instanceof NoCandidatesException) throw e;
            List<Throwable> l = new ArrayList<>(List.of(e));
            l.addAll(List.of(e.getSuppressed()));
            if (l.stream().allMatch(t -> {
                var cause = t.getCause();
                return cause == null
                        || cause instanceof FileNotFoundException
                        || cause instanceof ResponseCodeException rce && rce.getResponseCode() == 404;
            })) { // Which means the file does not exist
                return RemoteAddon.BROKEN;
            }
            throw e;
        }
    }

    @Override
    public RemoteAddon.File getAddonFile(String projectId, String fileId) throws IOException {
        throw new UnsupportedOperationException();
    }

    @Override
    public Stream<RemoteAddon.Version> getRemoteVersionsById(DownloadProvider downloadProvider, String id) throws IOException {
        return getRemoteVersions(downloadProvider, id, List.of());
    }

    @Override
    public Stream<RemoteAddon.Version> getRemoteVersionsById(DownloadProvider downloadProvider, String id, String gameVersion) throws IOException {
        return getRemoteVersions(downloadProvider, id, List.of(gameVersion))
                .filter(version -> version.gameVersions().contains(gameVersion));
    }

    private static Stream<RemoteAddon.Version> getRemoteVersions(DownloadProvider downloadProvider, String id, List<String> gameVersions) throws IOException {
        SEMAPHORE.acquireUninterruptibly();
        try {
            id = StringUtils.removePrefix(id, "local-");

            Map<String, String> query = new LinkedHashMap<>();
            query.put("include_changelog", "false");
            if (!gameVersions.isEmpty()) {
                query.put("game_versions", JsonUtils.UGLY_GSON.toJson(gameVersions));
            }
            String url = NetworkUtils.withQuery(PREFIX + "/v2/project/" + id + "/version", query);
            DownloadCandidates candidates = downloadProvider.getVersionListCandidates(url);
            IOException exception = null;

            for (DownloadCandidate candidate : candidates.getCandidates()) {
                try {
                    List<ProjectVersion> versions = HttpRequest.GET(candidate.displayUrl())
                            .getJson(listTypeOf(ProjectVersion.class));
                    return versions.stream().map(ProjectVersion::toVersion).flatMap(Optional::stream);
                } catch (IOException e) {
                    IOException wrapper = new IOException("Failed to get remote versions: " + candidate, e);
                    if (candidates.getCandidates().size() == 1) {
                        exception = wrapper;
                    } else {
                        if (exception == null) {
                            exception = new IOException("Failed to get remote versions");
                        }
                        exception.addSuppressed(wrapper);
                    }
                }
            }

            throw exception != null ? exception : new NoCandidatesException();
        } finally {
            SEMAPHORE.release();
        }
    }

    @Override
    public String getAddonChangelog(DownloadProvider downloadProvider, String addonId, String versionId) throws IOException {
        SEMAPHORE.acquireUninterruptibly();
        try {
            DownloadCandidates candidates = downloadProvider.getVersionListCandidates(PREFIX + "/v2/version/" + versionId);
            IOException exception = null;

            for (DownloadCandidate candidate : candidates.getCandidates()) {
                try {
                    ProjectVersion version = HttpRequest.GET(candidate.displayUrl()).getJson(ProjectVersion.class);
                    return version.changelog();
                } catch (IOException e) {
                    IOException wrapper = new IOException("Failed to get addon changelog: " + candidate.displayUrl(), e);
                    if (candidates.getCandidates().size() == 1) {
                        exception = wrapper;
                    } else {
                        if (exception == null) {
                            exception = new IOException("Failed to get addon changelog");
                        }
                        exception.addSuppressed(wrapper);
                    }
                }
            }

            throw exception != null ? exception : new IOException("No candidates found");
        } finally {
            SEMAPHORE.release();
        }
    }

    @Override
    public @NotNull String getVersionPageUrl(RemoteAddon.Version version) {
        return "%s/project/%s/version/%s".formatted(BASE, version.projectId(), version.versionId()); // Modrinth will help us redirect
    }

    @Override
    public Stream<RemoteAddonRepository.Category> getCategories(RemoteAddon.Type type) throws IOException {
        String projectType = toProjectType(type);
        if (projectType == null) return Stream.empty();
        SEMAPHORE.acquireUninterruptibly();
        try {
            List<Category> categories = HttpRequest.GET(PREFIX + "/v2/tag/category").getJson(listTypeOf(Category.class));
            return categories.stream()
                    .filter(category -> category.projectType().equals(projectType))
                    .map(Category::toCategory);
        } finally {
            SEMAPHORE.release();
        }
    }

    @JsonSerializable
    public record Category(String icon, String name, @SerializedName("project_type") String projectType) {
        public Category() {
            this("", "", "");
        }

        public RemoteAddonRepository.Category toCategory() {
            return new RemoteAddonRepository.Category(
                    this,
                    name,
                    Collections.emptyList());
        }
    }

    /**
     * @param body A long body describing project in detail.
     */
    public record Project(String slug, String title, String description, List<String> categories, String body,
                          @SerializedName("project_type") String projectType, int downloads,
                          @SerializedName("icon_url") String iconUrl, String id, String team, Instant published,
                          Instant updated, List<String> versions) implements RemoteAddon.IAddon {

        @Override
        public List<RemoteAddon> loadDependencies(RemoteAddonRepository repo, DownloadProvider downloadProvider) throws IOException {
            Set<RemoteAddon.Dependency> dependencies = repo.getRemoteVersionsById(downloadProvider, id())
                    .flatMap(version -> version.dependencies().stream())
                    .collect(Collectors.toSet());
            List<RemoteAddon> addons = new ArrayList<>();
            for (RemoteAddon.Dependency dependency : dependencies) {
                addons.add(dependency.load(downloadProvider));
            }
            return addons;
        }

        @Override
        public Stream<RemoteAddon.Version> loadVersions(RemoteAddonRepository repo, DownloadProvider downloadProvider) throws IOException {
            return repo.getRemoteVersionsById(downloadProvider, id());
        }

        public RemoteAddon toAddon() {
            return new RemoteAddon(
                    slug,
                    "",
                    title,
                    description,
                    categories,
                    String.format("https://modrinth.com/%s/%s", projectType, id),
                    iconUrl,
                    this,
                    toAddonType(projectType)
            );
        }
    }

    @Immutable
    public record Dependency(@SerializedName("version_id") String versionId,
                             @SerializedName("project_id") String projectId,
                             @SerializedName("dependency_type") String dependencyType) {
    }

    public record ProjectVersion(String name, @SerializedName("version_number") String versionNumber, String changelog,
                                 List<Dependency> dependencies,
                                 @SerializedName("game_versions") List<String> gameVersions,
                                 @SerializedName("version_type") String versionType, List<String> loaders,
                                 boolean featured, String id, @SerializedName("project_id") String projectId,
                                 @SerializedName("author_id") String authorId,
                                 @SerializedName("date_published") Instant datePublished, int downloads,
                                 @SerializedName("changelog_url") String changelogUrl,
                                 List<ProjectVersionFile> files) {
        private static final Map<String, RemoteAddon.@Nullable DependencyType> DEPENDENCY_TYPE = mapOf(
                pair("required", RemoteAddon.DependencyType.REQUIRED),
                pair("optional", RemoteAddon.DependencyType.OPTIONAL),
                pair("embedded", RemoteAddon.DependencyType.EMBEDDED),
                pair("incompatible", RemoteAddon.DependencyType.INCOMPATIBLE)
        );

        /// Converts this version using the file matching the requested SHA-1.
        public Optional<RemoteAddon.Version> toVersion(String sha1) {
            return files.stream()
                    .filter(file -> sha1.equalsIgnoreCase(file.hashes().get("sha1")))
                    .findFirst()
                    .map(this::toVersion);
        }

        /// Uses the first file for version listings.
        public Optional<RemoteAddon.Version> toVersion() {
            return files.stream().findFirst().map(this::toVersion);
        }

        /// Builds a remote version with the selected file's download metadata.
        private RemoteAddon.Version toVersion(ProjectVersionFile file) {
            RemoteAddon.VersionType type = switch (versionType) {
                case "release" -> RemoteAddon.VersionType.Release;
                case "beta" -> RemoteAddon.VersionType.Beta;
                case "alpha" -> RemoteAddon.VersionType.Alpha;
                default -> RemoteAddon.VersionType.Release;
            };

            return new RemoteAddon.Version(
                    RemoteAddon.Source.MODRINTH,
                    id,
                    projectId,
                    name,
                    versionNumber,
                    datePublished,
                    type,
                    file.toFile(),
                    dependencies.stream().map(dependency -> {
                        if (dependency.projectId == null) {
                            return RemoteAddon.Dependency.ofBroken();
                        }

                        if (!DEPENDENCY_TYPE.containsKey(dependency.dependencyType)) {
                            throw new IllegalStateException("Broken datas");
                        }

                        return RemoteAddon.Dependency.ofGeneral(DEPENDENCY_TYPE.get(dependency.dependencyType), RemoteAddon.Source.MODRINTH, dependency.projectId);
                    }).filter(Objects::nonNull).collect(Collectors.toList()),
                    gameVersions,
                    loaders.stream().map(AddonLoader::of).toList()
            );
        }
    }

    public record ProjectVersionFile(Map<String, String> hashes, String url, String filename, boolean primary,
                                     int size) {

        public RemoteAddon.File toFile() {
            return new RemoteAddon.File(hashes, url, filename);
        }
    }

    public record ProjectSearchResult(String slug, String title, String description, List<String> categories,
                                      @SerializedName("display_categories") List<String> displayCategories,
                                      @SerializedName("project_type") String projectType, int downloads,
                                      @SerializedName("icon_url") String iconUrl,
                                      @SerializedName("project_id") String projectId, String author,
                                      List<String> versions, @SerializedName("date_created") Instant dateCreated,
                                      @SerializedName("date_modified") Instant dateModified,
                                      @SerializedName("latest_version") String latestVersion) implements RemoteAddon.IAddon {

        @Override
        public List<RemoteAddon> loadDependencies(RemoteAddonRepository repo, DownloadProvider downloadProvider) throws IOException {
            Set<RemoteAddon.Dependency> dependencies = repo.getRemoteVersionsById(downloadProvider, projectId())
                    .flatMap(version -> version.dependencies().stream())
                    .collect(Collectors.toSet());
            List<RemoteAddon> addons = new ArrayList<>();
            for (RemoteAddon.Dependency dependency : dependencies) {
                addons.add(dependency.load(downloadProvider));
            }
            return addons;
        }

        @Override
        public Stream<RemoteAddon.Version> loadVersions(RemoteAddonRepository repo, DownloadProvider downloadProvider) throws IOException {
            return repo.getRemoteVersionsById(downloadProvider, projectId());
        }

        public RemoteAddon toAddon() {
            return new RemoteAddon(
                    slug,
                    author,
                    title,
                    description,
                    sortDisplayCategories(displayCategories),
                    String.format("https://modrinth.com/%s/%s", projectType, projectId),
                    iconUrl,
                    this,
                    toAddonType(projectType)
            );
        }
    }

    public static class Response<T> {

        @SuppressWarnings("unchecked")
        public static <T> TypeToken<Response<T>> typeOf(Class<T> responseType) {
            return (TypeToken<Response<T>>) TypeToken.getParameterized(Response.class, responseType);
        }

        private final int offset;

        private final int limit;

        @SerializedName("total_hits")
        private final int totalHits;

        private final List<T> hits;

        public Response() {
            this(0, 0, Collections.emptyList());
        }

        public Response(int offset, int limit, List<T> hits) {
            this.offset = offset;
            this.limit = limit;
            this.totalHits = hits.size();
            this.hits = hits;
        }

        public int getOffset() {
            return offset;
        }

        public int getLimit() {
            return limit;
        }

        public int getTotalHits() {
            return totalHits;
        }

        public List<T> getHits() {
            return hits;
        }
    }
}
