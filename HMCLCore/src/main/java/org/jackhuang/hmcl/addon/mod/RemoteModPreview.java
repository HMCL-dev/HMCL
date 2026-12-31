// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod;

import org.jackhuang.hmcl.addon.RemoteAddon;
import org.jackhuang.hmcl.addon.repository.ModrinthRemoteAddonRepository;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.game.DefaultGameInstance;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Stream;

public final class RemoteModPreview {
    private static final PreviewCache<PlanKey, RemoteModInstall.Plan> PLANS = new PreviewCache<>(32);
    private static final PreviewCache<MetadataKey, RemoteAddon> METADATA = new PreviewCache<>(256);
    private static final PreviewCache<VersionListKey, @Unmodifiable List<RemoteAddon.Version>> VERSION_LISTS = new PreviewCache<>(64);
    private static final PreviewCache<VersionKey, Optional<RemoteAddon.Version>> EXACT_VERSIONS = new PreviewCache<>(128);

    private RemoteModPreview() {
    }

    public static void prefetch(DownloadProvider provider, DefaultGameInstance instance,
                               RemoteAddon addon, RemoteAddon.Version version, Optional<String> selectedGameVersion) {
        plan(provider, instance, addon, version, selectedGameVersion, List.of(), Set.of())
                .thenComposeAsync(plan -> Task.allOf(Stream.concat(
                                plan.entries().stream().skip(1).map(RemoteModPreview::dependencyOf),
                                plan.optionalDependencies().stream())
                        .distinct()
                        .map(dependency -> dependencyMetadata(provider, dependency))
                        .toList(), 6))
                .handle((result, failure) -> null)
                .start();
    }

    public static Task<RemoteModInstall.Plan> plan(DownloadProvider provider, DefaultGameInstance instance,
                                                   RemoteAddon addon, RemoteAddon.Version version,
                                                   Optional<String> selectedGameVersion,
                                                   @Unmodifiable List<RemoteAddon.Dependency> optional,
                                                   @Unmodifiable Set<RemoteAddon.Dependency> skippedRequired) {
        var gameVersion = RemoteModInstall.targetGameVersion(version, selectedGameVersion);
        Supplier<Task<RemoteModInstall.Plan>> loader =
                () -> RemoteModInstall.plan(provider, instance, addon, version, gameVersion, optional, skippedRequired);
        return Task.composeAsync(Schedulers.io(), () -> {
            Path directory = instance.getModsDirectory();
            return readFileState(directory)
                    .map(files -> PLANS.load(new PlanKey(provider, instance, addon.title(), version, gameVersion, optional,
                                    skippedRequired, directory, files),
                            loader))
                    .orElseGet(loader);
        });
    }

    private static Optional<@Unmodifiable Map<Path, FileState>> readFileState(Path directory) {
        Map<Path, FileState> files = new HashMap<>();
        try {
            Files.walkFileTree(directory, EnumSet.of(FileVisitOption.FOLLOW_LINKS), 2, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attributes) {
                    return visitFile(path, attributes);
                }

                @Override
                public FileVisitResult visitFile(Path path, BasicFileAttributes attributes) {
                    files.put(path, new FileState(attributes.lastModifiedTime(), attributes.creationTime(), attributes.size(),
                            attributes.isDirectory(), Optional.ofNullable(attributes.fileKey())));
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (NoSuchFileException ignored) {
            return files.isEmpty() ? Optional.of(Map.of()) : Optional.empty();
        } catch (IOException ignored) {
            return Optional.empty();
        }
        return Optional.of(Map.copyOf(files));
    }

    public static Task<Optional<RemoteAddon>> dependencyMetadata(DownloadProvider provider, RemoteAddon.Dependency dependency) {
        return loadDependency(provider, dependency)
                .handle((project, failure) -> Optional.ofNullable(project).filter(info -> info != RemoteAddon.BROKEN));
    }

    public static Task<RemoteAddon> loadDependency(DownloadProvider provider, RemoteAddon.Dependency dependency) {
        var id = Optional.ofNullable(dependency.getId());
        var key = new MetadataKey(provider, Optional.ofNullable(dependency.getSource()), id,
                id.isPresent() ? Optional.empty() : dependency.getVersionId());
        return Task.composeAsync(() -> METADATA.load(key,
                () -> Task.supplyAsync(Schedulers.io(), () -> dependency.load(provider))));
    }

    public static RemoteAddon.Dependency dependencyOf(RemoteModInstall.Entry entry) {
        return RemoteAddon.Dependency.ofGeneral(RemoteAddon.DependencyType.REQUIRED,
                entry.version().source(), entry.version().projectId());
    }

    static Task<@Unmodifiable List<RemoteAddon.Version>> loadVersions(DownloadProvider provider, RemoteAddon.Source source,
                                                                      String projectId, Optional<String> gameVersion) {
        var key = new VersionListKey(provider, source, projectId, gameVersion);
        return Task.composeAsync(() -> VERSION_LISTS.load(key, () -> Task.supplyAsync(Schedulers.io(), () -> {
            var repository = source.getRepository();
            try (var versions = gameVersion.isPresent()
                    ? repository.getRemoteVersionsById(provider, projectId, gameVersion.get())
                    : repository.getRemoteVersionsById(provider, projectId)) {
                return versions.toList();
            }
        })));
    }

    static Task<Optional<RemoteAddon.Version>> loadExactVersion(DownloadProvider provider, String versionId) {
        return Task.composeAsync(() -> EXACT_VERSIONS.load(new VersionKey(provider, versionId),
                () -> Task.supplyAsync(Schedulers.io(), () -> ModrinthRemoteAddonRepository.getVersionById(provider, versionId))));
    }

    private record VersionListKey(DownloadProvider provider, RemoteAddon.Source source, String projectId,
                                  Optional<String> gameVersion) {
    }

    private record VersionKey(DownloadProvider provider, String versionId) {
    }

    private record PlanKey(DownloadProvider provider, DefaultGameInstance instance, String title,
                           RemoteAddon.Version version, Optional<String> gameVersion,
                           @Unmodifiable List<RemoteAddon.Dependency> optional,
                           @Unmodifiable Set<RemoteAddon.Dependency> skippedRequired, Path directory,
                           @Unmodifiable Map<Path, FileState> files) {
    }

    private record FileState(FileTime modified, FileTime created, long size, boolean directory,
                             Optional<Object> fileKey) {
    }

    private record MetadataKey(DownloadProvider provider, Optional<RemoteAddon.Source> source,
                               Optional<String> projectId, Optional<String> versionId) {
    }

    private static final class PreviewCache<K, V> {
        private static final long MAX_AGE = TimeUnit.MINUTES.toNanos(5);

        private final int capacity;
        private final LinkedHashMap<K, Cached<V>> values = new LinkedHashMap<>(16, 0.75f, true);

        private PreviewCache(int capacity) {
            this.capacity = capacity;
        }

        private synchronized Task<V> load(K key, Supplier<Task<V>> loader) {
            long now = System.nanoTime();
            var cached = values.get(key);
            if (cached != null && (!cached.result().isDone() || now - cached.created() < MAX_AGE))
                return Task.fromCompletableFuture(cached.result());

            var result = new CompletableFuture<V>();
            var entry = new Cached<>(result, now);
            values.put(key, entry);
            while (values.size() > capacity)
                values.remove(values.keySet().iterator().next());

            loader.get().handle((value, failure) -> {
                if (failure == null) {
                    result.complete(value);
                } else {
                    synchronized (this) {
                        values.remove(key, entry);
                    }
                    result.completeExceptionally(failure);
                }
                return null;
            }).start();
            return Task.fromCompletableFuture(result);
        }
    }

    private record Cached<V>(CompletableFuture<V> result, long created) {
    }
}
