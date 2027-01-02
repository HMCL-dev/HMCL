// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon;

import org.jackhuang.hmcl.addon.repository.CurseForgeRemoteAddonRepository;
import org.jackhuang.hmcl.addon.repository.ModrinthRemoteAddonRepository;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.task.FileDownloadTask;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;

public record RemoteAddon(String slug, String author, String title, String description, List<String> categories,
                          String pageUrl, String iconUrl, IAddon data, @Nullable Type type) {

    public static final RemoteAddon BROKEN = new RemoteAddon("", "", "RemoteAddon.BROKEN", "", Collections.emptyList(), "", "", new IAddon() {
        @Override
        public List<RemoteAddon> loadDependencies(RemoteAddonRepository repo, DownloadProvider downloadProvider) throws IOException {
            throw new IOException();
        }

        @Override
        public Stream<Version> loadVersions(RemoteAddonRepository repo, DownloadProvider downloadProvider) throws IOException {
            throw new IOException();
        }
    }, Type.MOD);

    public enum VersionType {
        Release,
        Beta,
        Alpha
    }

    public enum DependencyType {
        REQUIRED,
        OPTIONAL,
        EMBEDDED,
        INCOMPATIBLE,
        BROKEN
    }

    public static final class Dependency {
        private static final Dependency BROKEN_DEPENDENCY = new Dependency(DependencyType.BROKEN, null, null, Optional.empty());

        private final DependencyType type;

        private final @Nullable Source source;

        private final @Nullable String id;

        private final Optional<String> versionId;

        private transient RemoteAddon remoteAddon = null;

        private Dependency(DependencyType type, @Nullable Source source, @Nullable String id, Optional<String> versionId) {
            this.type = type;
            this.source = source;
            this.id = id;
            this.versionId = versionId;
        }

        public static Dependency ofGeneral(DependencyType type, Source source, String id) {
            if (type == DependencyType.BROKEN) {
                return ofBroken();
            } else {
                return new Dependency(type, source, id, Optional.empty());
            }
        }

        public static Dependency ofBroken() {
            return BROKEN_DEPENDENCY;
        }

        public DependencyType getType() {
            return this.type;
        }

        @Nullable
        public Source getSource() {
            return this.source;
        }

        @Nullable
        public String getId() {
            return this.id;
        }

        public static Dependency ofModrinth(DependencyType type, Optional<String> projectId, Optional<String> versionId) {
            return new Dependency(type, Source.MODRINTH, projectId.orElse(null), versionId);
        }

        public Optional<String> getVersionId() {
            return versionId;
        }

        public RemoteAddon load(DownloadProvider downloadProvider) throws IOException {
            if (this.remoteAddon == null) {
                Optional<String> projectId = Optional.ofNullable(id);
                if (projectId.isEmpty() && source == Source.MODRINTH && versionId.isPresent()) {
                    projectId = ModrinthRemoteAddonRepository.getVersionById(downloadProvider, versionId.orElseThrow())
                            .map(Version::projectId);
                }
                if (source == null || projectId.isEmpty()) {
                    this.remoteAddon = RemoteAddon.BROKEN;
                } else {
                    this.remoteAddon = source.getRepository().resolveDependency(downloadProvider, projectId.orElseThrow());
                }
            }
            return this.remoteAddon;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            return o instanceof Dependency that && type == that.type && source == that.source
                    && Objects.equals(id, that.id) && versionId.equals(that.versionId);
        }

        @Override
        public int hashCode() {
            return Objects.hash(type, source, id, versionId);
        }
    }

    public enum Source {
        CURSEFORGE(CurseForgeRemoteAddonRepository.getInstance()),
        MODRINTH(ModrinthRemoteAddonRepository.getInstance());

        private final RemoteAddonRepository repo;

        @NotNull
        public RemoteAddonRepository getRepository() {
            return repo;
        }

        Source(RemoteAddonRepository repo) {
            this.repo = repo;
        }
    }

    public enum Type {
        MOD,
        MODPACK,
        RESOURCE_PACK,
        SHADER_PACK,
        WORLD,
        CUSTOMIZATION
    }

    public interface IAddon {
        List<RemoteAddon> loadDependencies(RemoteAddonRepository repo, DownloadProvider downloadProvider) throws IOException;

        Stream<Version> loadVersions(RemoteAddonRepository repo, DownloadProvider downloadProvider) throws IOException;
    }

    public record Version(RemoteAddon.Source source, String versionId, String projectId, String name, String version,
                          Instant datePublished, VersionType versionType, File file, List<Dependency> dependencies,
                          List<String> gameVersions, List<AddonLoader> loaders, List<File> files) {
        public Version {
            files = List.copyOf(files);
        }

        public Version(RemoteAddon.Source source, String versionId, String projectId, String name, String version,
                       Instant datePublished, VersionType versionType, File file, List<Dependency> dependencies,
                       List<String> gameVersions, List<AddonLoader> loaders) {
            this(source, versionId, projectId, name, version, datePublished, versionType, file, dependencies,
                    gameVersions, loaders, List.of(file));
        }
    }

    public record File(Map<String, String> hashes, String url, String filename) {

        public FileDownloadTask.IntegrityCheck getIntegrityCheck() {
            if (hashes.containsKey("md5")) {
                return new FileDownloadTask.IntegrityCheck("MD5", hashes.get("md5"));
            } else if (hashes.containsKey("sha1")) {
                return new FileDownloadTask.IntegrityCheck("SHA-1", hashes.get("sha1"));
            } else if (hashes.containsKey("sha256")) {
                return new FileDownloadTask.IntegrityCheck("SHA-256", hashes.get("sha256"));
            } else if (hashes.containsKey("sha512")) {
                return new FileDownloadTask.IntegrityCheck("SHA-512", hashes.get("sha512"));
            } else {
                return null;
            }
        }
    }
}
