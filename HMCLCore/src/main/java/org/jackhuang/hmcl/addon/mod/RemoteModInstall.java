// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod;

import org.jackhuang.hmcl.addon.RemoteAddon;
import org.jackhuang.hmcl.addon.repository.ModrinthRemoteAddonRepository;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.game.DefaultGameInstance;
import org.jackhuang.hmcl.task.FileDownloadTask;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.function.ExceptionalFunction;
import org.jackhuang.hmcl.util.io.ChecksumMismatchException;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.Executor;

public final class RemoteModInstall {
    public record Entry(String title, RemoteAddon.Version version, Optional<Path> installedFile) {
    }

    public record Plan(Path directory, @Unmodifiable List<Entry> entries,
                       @Unmodifiable List<RemoteAddon.Dependency> optionalDependencies) {
        public Plan {
            entries = List.copyOf(entries);
            optionalDependencies = List.copyOf(optionalDependencies);
        }
    }

    public static final class PlanningException extends IOException {
        private final String key;

        private PlanningException(String key, String detail) {
            super(detail);
            this.key = key;
        }

        public String key() {
            return key;
        }
    }

    private record Project(RemoteAddon.Source source, String id) {
        static Project of(RemoteAddon.Version version) {
            return new Project(version.source(), version.projectId());
        }
    }

    private record Requirement(Project project, Optional<String> versionId) {
        boolean accepts(RemoteAddon.Version version) {
            return versionId.isEmpty() || versionId.get().equals(version.versionId());
        }
    }

    private static final Comparator<RemoteAddon.Version> PREFERRED_VERSION = Comparator
            .comparing(RemoteAddon.Version::versionType)
            .thenComparing(RemoteAddon.Version::datePublished, Comparator.reverseOrder());

    private final DownloadProvider provider;
    private final TaskExecutionContext context;
    private final Path directory;
    private final String gameVersion;
    private final Set<ModLoaderType> loaders;
    private final List<Path> installedFiles;
    private final Map<Project, List<RemoteAddon.Version>> releases = new HashMap<>();
    private final Map<Project, List<RemoteAddon.Version>> installedVersions = new HashMap<>();
    private final Map<String, RemoteAddon.Version> exactVersions = new HashMap<>();
    private final Map<String, Map<String, Path>> installedHashes = new HashMap<>();

    private RemoteModInstall(DownloadProvider provider, DefaultGameInstance instance, Path directory,
                             TaskExecutionContext context)
            throws IOException {
        this.provider = provider;
        this.context = context;
        this.directory = directory;
        this.gameVersion = instance.getVersion().toString();
        var modManager = instance.getModManager();
        modManager.refresh();
        loaders = modManager.getSupportedLoaders();
        installedFiles = modManager.getLocalFiles().stream()
                .filter(LocalModFile::isActive)
                .map(LocalModFile::getFile)
                .filter(Files::isRegularFile)
                .toList();
    }

    public static Task<Plan> plan(DownloadProvider provider, DefaultGameInstance instance,
                                  RemoteAddon addon, RemoteAddon.Version version, List<RemoteAddon.Version> knownVersions) {
        return ioTask(context -> {
            Path directory = instance.getModsDirectory();
            var resolver = new RemoteModInstall(provider, instance, directory, context);
            if (knownVersions.contains(version)) {
                Project root = Project.of(version);
                resolver.releases.put(root, knownVersions.stream()
                        .filter(candidate -> Project.of(candidate).equals(root) && resolver.isCompatible(candidate))
                        .sorted(PREFERRED_VERSION).toList());
            }
            return resolver.resolvePlan(addon.title(), version, List.of());
        });
    }

    private Plan resolvePlan(String title, RemoteAddon.Version version, List<RemoteAddon.Dependency> optional) throws IOException {
        if (!isCompatible(version))
            throw new PlanningException("mods.install.incompatible", title);

        Project root = Project.of(version);
        var selected = new LinkedHashMap<Project, RemoteAddon.Version>();
        selected.put(root, version);
        if (installedVersions(root).stream().anyMatch(existing -> !existing.versionId().equals(version.versionId())))
            throw new PlanningException("mods.install.existing_version", title);

        var requirements = requiredDependencies(version);
        requirements.addAll(requirements(optional, title));
        var entries = resolve(requirements, selected);
        entries.set(0, new Entry(title, version, entries.get(0).installedFile()));

        var availableOptional = selected.values().stream().flatMap(value -> value.dependencies().stream())
                .filter(dependency -> dependency.getType() == RemoteAddon.DependencyType.OPTIONAL)
                .filter(dependency -> dependency.getSource() != null
                        && (dependency.getId() != null || dependency.getVersionId().isPresent()))
                .filter(dependency -> !selected.containsKey(new Project(dependency.getSource(), dependency.getId())))
                .filter(dependency -> selectedPin(dependency, selected.values()).isEmpty())
                .distinct().toList();
        return new Plan(directory, entries, availableOptional);
    }

    private List<Entry> buildEntries(Collection<RemoteAddon.Version> selected) throws IOException {
        Set<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        List<Entry> entries = new ArrayList<>();
        for (var version : selected) {
            context.checkCancellation();
            Optional<Path> installed = installedFile(version);
            if (installed.isEmpty()) {
                String name = version.file().filename();
                if (!FileUtils.isNameValid(name)
                        || !ModManager.MOD_EXTENSIONS.contains(FileUtils.getExtension(name).toLowerCase(Locale.ROOT))
                        || !names.add(name) || Files.exists(directory.resolve(name), LinkOption.NOFOLLOW_LINKS))
                    throw new PlanningException("mods.install.file_conflict", name);
            }
            entries.add(new Entry(version.name(), version, installed));
        }
        return entries;
    }

    private boolean isCompatible(RemoteAddon.Version version) {
        return version.gameVersions().contains(gameVersion)
                && version.loaders().stream().anyMatch(loader -> loader.type() instanceof ModLoaderType type && loaders.contains(type));
    }

    private List<RemoteAddon.Version> releases(Project project) throws IOException {
        if (!releases.containsKey(project)) {
            try (var versions = project.source().getRepository()
                    .getRemoteVersionsById(provider, project.id(), gameVersion)) {
                releases.put(project, versions.filter(this::isCompatible).sorted(PREFERRED_VERSION).toList());
            }
        }
        return releases.get(project);
    }

    private RemoteAddon.Version exactVersion(String versionId) throws IOException {
        if (!exactVersions.containsKey(versionId)) {
            exactVersions.put(versionId, ModrinthRemoteAddonRepository.getVersionById(provider, versionId)
                    .orElseThrow(() -> new PlanningException("mods.install.unresolved", versionId)));
        }
        return exactVersions.get(versionId);
    }

    private List<Requirement> requiredDependencies(RemoteAddon.Version version) throws IOException {
        return requirements(version.dependencies().stream()
                .filter(dependency -> dependency.getType() == RemoteAddon.DependencyType.REQUIRED).toList(), version.name());
    }

    private List<Requirement> requirements(List<RemoteAddon.Dependency> dependencies, String title) throws IOException {
        List<Requirement> requirements = new ArrayList<>();
        for (RemoteAddon.Dependency dependency : dependencies) {
            RemoteAddon.Source source = Objects.requireNonNull(dependency.getSource());
            Optional<String> versionId = dependency.getVersionId();
            Optional<String> projectId = Optional.ofNullable(dependency.getId());
            if (projectId.isEmpty() && versionId.isPresent())
                projectId = Optional.of(exactVersion(versionId.orElseThrow()).projectId());
            requirements.add(new Requirement(new Project(source, projectId
                    .orElseThrow(() -> new PlanningException("mods.install.unresolved", title))), versionId));
        }
        requirements.sort(Comparator.comparing(requirement -> requirement.versionId().isEmpty()));
        return requirements;
    }

    private List<Entry> resolve(List<Requirement> pending, Map<Project, RemoteAddon.Version> selected) throws IOException {
        context.checkCancellation();
        if (pending.isEmpty()) {
            var entries = buildEntries(selected.values());
            checkIncompatibleDependencies(selected);
            return entries;
        }

        Requirement requirement = pending.get(0);
        Project project = requirement.project();
        List<Requirement> remaining = pending.subList(1, pending.size());
        var chosen = selected.get(project);
        if (chosen != null) {
            if (!requirement.accepts(chosen))
                throw new PlanningException("mods.install.version_conflict", project.id());
            return resolve(remaining, selected);
        }

        var installed = installedVersions(project);
        List<RemoteAddon.Version> candidates;
        if (!installed.isEmpty()) {
            var version = installed.get(0);
            if (installed.size() > 1 || !requirement.accepts(version) || !isCompatible(version))
                throw new PlanningException("mods.install.existing_version", project.id());
            candidates = List.of(version);
        } else if (requirement.versionId().isPresent()) {
            var pin = releases.getOrDefault(project, List.of()).stream().filter(requirement::accepts).findFirst();
            RemoteAddon.Version version = pin.isPresent() ? pin.get() : exactVersion(requirement.versionId().get());
            candidates = isCompatible(version) && Project.of(version).equals(project) ? List.of(version) : List.of();
        } else {
            candidates = releases(project);
        }

        PlanningException failure = new PlanningException("mods.install.unresolved", project.id());
        for (RemoteAddon.Version candidate : candidates) {
            context.checkCancellation();
            try {
                selected.put(project, candidate);
                List<Requirement> next = requiredDependencies(candidate);
                next.addAll(remaining);
                return resolve(next, selected);
            } catch (PlanningException e) {
                selected.remove(project);
                failure = e;
            }
        }
        throw failure;
    }

    private void checkIncompatibleDependencies(Map<Project, RemoteAddon.Version> selected) throws IOException {
        for (RemoteAddon.Version version : selected.values()) {
            for (RemoteAddon.Dependency dependency : version.dependencies()) {
                if (dependency.getType() != RemoteAddon.DependencyType.INCOMPATIBLE)
                    continue;
                var project = new Project(dependency.getSource(), dependency.getId());
                var conflict = dependency.getVersionId().isPresent()
                        ? selectedPin(dependency, selected.values())
                        : Optional.ofNullable(selected.get(project));
                if (conflict.isPresent() && conflict.get() != version)
                    throw new PlanningException("mods.install.dependency_conflict", conflict.get().name());
                if (installedFiles.isEmpty())
                    continue;
                if (dependency.getVersionId().isPresent()) {
                    var pinned = conflict.isPresent() ? conflict.get() : exactVersion(dependency.getVersionId().get());
                    if (!pinned.equals(version) && installedFile(pinned).isPresent())
                        throw new PlanningException("mods.install.dependency_conflict", pinned.name());
                } else if (project.source() != null && project.id() != null) {
                    for (var installed : installedVersions(project)) {
                        if (!installed.versionId().equals(version.versionId()) || installed.source() != version.source())
                            throw new PlanningException("mods.install.dependency_conflict", installed.name());
                    }
                }
            }
        }
    }

    private static Optional<RemoteAddon.Version> selectedPin(RemoteAddon.Dependency dependency,
                                                              Collection<RemoteAddon.Version> selected) {
        return dependency.getVersionId().flatMap(id -> selected.stream()
                .filter(version -> version.source() == dependency.getSource() && version.versionId().equals(id))
                .findFirst());
    }

    private List<RemoteAddon.Version> installedVersions(Project project) throws IOException {
        if (installedFiles.isEmpty())
            return List.of();
        if (!installedVersions.containsKey(project)) {
            List<RemoteAddon.Version> matches = new ArrayList<>();
            List<RemoteAddon.Version> compatible = new ArrayList<>();
            try (var versions = project.source().getRepository().getRemoteVersionsById(provider, project.id())) {
                for (var iterator = versions.iterator(); iterator.hasNext(); ) {
                    context.checkCancellation();
                    var version = iterator.next();
                    if (installedFile(version).isPresent())
                        matches.add(version);
                    if (isCompatible(version))
                        compatible.add(version);
                }
            }
            installedVersions.put(project, matches);
            if (!releases.containsKey(project)) {
                compatible.sort(PREFERRED_VERSION);
                releases.put(project, compatible);
            }
        }
        return installedVersions.get(project);
    }

    private static Optional<FileDownloadTask.IntegrityCheck> checksum(RemoteAddon.Version version) {
        return Optional.ofNullable(FileDownloadTask.IntegrityCheck.of("SHA-1", version.file().hashes().get("sha1")))
                .or(() -> Optional.ofNullable(version.file().getIntegrityCheck()))
                .filter(check -> !check.checksum().isEmpty());
    }

    private Optional<Path> installedFile(RemoteAddon.Version version) throws IOException {
        var checksum = checksum(version);
        if (checksum.isEmpty() || installedFiles.isEmpty())
            return Optional.empty();

        var check = checksum.orElseThrow();
        String algorithm = check.algorithm();
        if (!installedHashes.containsKey(algorithm)) {
            Map<String, Path> files = new HashMap<>();
            for (Path path : installedFiles) {
                context.checkCancellation();
                files.put(DigestUtils.digestToString(algorithm, path), path);
            }
            installedHashes.put(algorithm, files);
        }
        return Optional.ofNullable(installedHashes.get(algorithm).get(check.checksum().toLowerCase(Locale.ROOT)));
    }

    public static Task<Plan> install(DownloadProvider provider, DefaultGameInstance instance, Plan base,
                                     List<RemoteAddon.Dependency> optional) {
        return ioTask(context -> {
            Entry root = base.entries().get(0);
            Plan plan = optional.isEmpty() ? base
                    : new RemoteModInstall(provider, instance, base.directory(), context)
                            .resolvePlan(root.title(), root.version(), optional);
            downloadAndPublish(provider, plan, context);
            return plan;
        });
    }

    private static Task<Plan> ioTask(ExceptionalFunction<TaskExecutionContext, Plan, ?> action) {
        return new Task<Plan>() {
            protected Executor getExecutor() {
                return Schedulers.io();
            }

            public Plan execute(TaskExecutionContext context) throws Exception {
                return action.apply(context);
            }
        }.setSignificance(Task.Significance.MINOR);
    }

    private static void downloadAndPublish(DownloadProvider provider, Plan plan, TaskExecutionContext context) throws Exception {
        List<Entry> pending = new ArrayList<>();
        for (int index = plan.entries().size() - 1; index >= 0; index--) {
            Entry entry = plan.entries().get(index);
            if (entry.installedFile().isEmpty())
                pending.add(entry);
        }
        if (pending.isEmpty())
            return;

        Files.createDirectories(plan.directory());
        Path staging = Files.createTempDirectory(plan.directory().toRealPath().getParent(), ".hmcl-mod-install-");
        try {
            List<FileDownloadTask> downloads = new ArrayList<>();
            for (Entry entry : pending) {
                var file = entry.version().file();
                var task = new FileDownloadTask(provider.getDownloadCandidates(file.url()), staging.resolve(file.filename()),
                        checksum(entry.version()).orElse(null));
                task.setName(entry.title());
                task.setCaching(true);
                task.setPreferRangeRequests(true);
                task.addIntegrityCheckHandler(FileDownloadTask.ZIP_INTEGRITY_CHECK_HANDLER);
                downloads.add(task);
            }
            context.runAll(downloads);
            verifyInstalledFiles(plan.entries());
            context.checkCancellation();

            List<Path> published = new ArrayList<>();
            try {
                for (FileDownloadTask download : downloads) {
                    Path destination = plan.directory().resolve(download.getPath().getFileName());
                    Files.move(download.getPath(), destination);
                    published.add(destination);
                }
            } catch (IOException e) {
                for (Path path : published) {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException cleanup) {
                        e.addSuppressed(cleanup);
                    }
                }
                throw e;
            }
        } finally {
            FileUtils.deleteDirectoryQuietly(staging);
        }
    }

    private static void verifyInstalledFiles(List<Entry> entries) throws IOException {
        for (Entry entry : entries) {
            if (entry.installedFile().isEmpty())
                continue;
            Path installed = entry.installedFile().get();
            var check = checksum(entry.version()).orElseThrow();
            if (Files.isRegularFile(installed)) {
                try {
                    ChecksumMismatchException.verifyChecksum(installed, check.algorithm(), check.checksum());
                    continue;
                } catch (ChecksumMismatchException | NoSuchFileException ignored) {
                }
            }
            throw new PlanningException("mods.install.file_conflict", installed.getFileName().toString());
        }
    }
}
