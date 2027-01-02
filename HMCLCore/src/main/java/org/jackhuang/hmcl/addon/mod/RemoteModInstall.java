// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod;

import org.jackhuang.hmcl.addon.AddonLoader;
import org.jackhuang.hmcl.addon.RemoteAddon;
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
import org.jackhuang.hmcl.util.versioning.GameVersionNumber;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.Executor;
import java.util.stream.Collectors;

import static org.jackhuang.hmcl.addon.LocalAddonManager.DISABLED_EXTENSION;

public final class RemoteModInstall {
    public record Entry(String title, RemoteAddon.Version version, Optional<Path> installedFile) {
    }

    public record Plan(Path directory, @Unmodifiable List<Entry> entries,
                       @Unmodifiable List<RemoteAddon.Dependency> requiredDependencies,
                       @Unmodifiable List<RemoteAddon.Dependency> optionalDependencies, boolean instanceCompatible) {
        public Plan {
            entries = List.copyOf(entries);
            requiredDependencies = List.copyOf(requiredDependencies);
            optionalDependencies = List.copyOf(optionalDependencies);
        }
    }

    public static final class PlanningException extends IOException {
        private final String key;

        private final @Unmodifiable Set<Project> conflicts;

        private PlanningException(String key, String detail) {
            this(key, detail, Set.of());
        }

        private PlanningException(String key, String detail, Set<Project> conflicts) {
            super(detail);
            this.key = key;
            this.conflicts = Set.copyOf(conflicts);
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

    private record Requirement(Project project, Optional<String> versionId, Project origin) {
        boolean accepts(RemoteAddon.Version version) {
            return versionId.isEmpty() || versionId.get().equals(version.versionId());
        }
    }

    private record ProjectVersions(@Unmodifiable List<RemoteAddon.Version> forGameVersion,
                                   @Unmodifiable List<RemoteAddon.Version> installed) {
    }

    private record Choice(Project project, @Unmodifiable List<RemoteAddon.Version> candidates,
                          @Unmodifiable Set<Project> origins) {
    }

    private static final Comparator<RemoteAddon.Version> PREFERRED_VERSION = Comparator
            .comparing(RemoteAddon.Version::versionType)
            .thenComparing(RemoteAddon.Version::datePublished, Comparator.reverseOrder());

    private final DownloadProvider provider;
    private final TaskExecutionContext context;
    private final Path directory;
    private final Optional<String> gameVersion;
    private final Set<String> rootLoaders;
    private final String instanceGameVersion;
    private final Set<ModLoaderType> instanceLoaders;
    private final @Unmodifiable List<Path> installedFiles;
    private final @Unmodifiable Set<RemoteAddon.Dependency> skippedRequired;
    private final Map<Project, ProjectVersions> projects = new HashMap<>();
    private final Map<String, RemoteAddon.Version> exactVersions = new HashMap<>();
    private final Map<String, Map<String, Path>> installedHashes = new HashMap<>();

    private RemoteModInstall(DownloadProvider provider, DefaultGameInstance instance, RemoteAddon.Version version,
                             Optional<String> gameVersion, @Unmodifiable Set<RemoteAddon.Dependency> skippedRequired,
                             TaskExecutionContext context)
            throws IOException {
        this.provider = provider;
        this.context = context;
        this.directory = instance.getModsDirectory();
        this.gameVersion = gameVersion;
        this.skippedRequired = skippedRequired;
        this.rootLoaders = runtimeLoaderNames(version);
        this.instanceGameVersion = instance.getVersion().toString();
        var modManager = instance.getModManager();
        modManager.refresh();
        instanceLoaders = modManager.getSupportedLoaders();
        installedFiles = modManager.getLocalFiles().stream()
                .filter(file -> !file.isOld())
                .map(LocalModFile::getFile)
                .filter(Files::isRegularFile)
                .sorted(Comparator.comparing(RemoteModInstall::isDisabled))
                .toList();
    }

    public static Task<Plan> plan(DownloadProvider provider, DefaultGameInstance instance,
                                  RemoteAddon addon, RemoteAddon.Version version,
                                  Optional<String> gameVersion,
                                  @Unmodifiable List<RemoteAddon.Dependency> optional,
                                  @Unmodifiable Set<RemoteAddon.Dependency> skippedRequired) {
        return ioTask(context -> new RemoteModInstall(provider, instance, version, gameVersion, skippedRequired, context)
                .resolvePlan(addon.title(), version, optional));
    }

    public static Optional<String> targetGameVersion(RemoteAddon.Version version, Optional<String> selected) {
        return selected.filter(version.gameVersions()::contains)
                .or(() -> version.gameVersions().stream().max(GameVersionNumber::compare));
    }

    private Plan resolvePlan(String title, RemoteAddon.Version version, @Unmodifiable List<RemoteAddon.Dependency> optional)
            throws Exception {
        Project root = Project.of(version);
        var selected = new LinkedHashMap<Project, RemoteAddon.Version>();
        selected.put(root, version);
        if (installedVersions(root).stream().anyMatch(existing -> !existing.versionId().equals(version.versionId())))
            throw new PlanningException("mods.install.existing_version", title);

        var requirements = requiredDependencies(version);
        requirements.addAll(requirements(optional, title, root));
        var entries = resolvePreferred(requirements, selected, version);
        entries.set(0, new Entry(title, version, entries.get(0).installedFile()));

        @Unmodifiable List<RemoteAddon.Dependency> availableRequired = selected.values().stream()
                .flatMap(value -> declaredRequiredDependencies(value).stream())
                .distinct().toList();
        @Unmodifiable List<RemoteAddon.Dependency> availableOptional = selected.values().stream()
                .flatMap(value -> value.dependencies().stream())
                .filter(dependency -> dependency.getType() == RemoteAddon.DependencyType.OPTIONAL)
                .filter(dependency -> {
                    var source = dependency.getSource();
                    var id = dependency.getId();
                    return source != null && (id == null ? dependency.getVersionId().isPresent()
                            : !selected.containsKey(new Project(source, id)));
                })
                .filter(dependency -> !skippedRequired.contains(requiredChoice(dependency)))
                .filter(dependency -> selectedPin(dependency, selected.values()).isEmpty())
                .distinct().toList();
        boolean instanceCompatible = selected.values().stream()
                .allMatch(selectedVersion -> isCompatible(selectedVersion, instanceGameVersion, instanceLoaders));
        return new Plan(directory, entries, availableRequired, availableOptional, instanceCompatible);
    }

    private List<Entry> buildEntries(Collection<RemoteAddon.Version> selected) throws IOException {
        Map<String, Project> names = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        List<Entry> entries = new ArrayList<>();
        for (var version : selected) {
            context.checkCancellation();
            Optional<Path> installed = installedFile(version);
            Project project = Project.of(version);
            if (installed.filter(RemoteModInstall::isDisabled).isPresent())
                throw new PlanningException("mods.install.disabled", installed.orElseThrow().getFileName().toString(), Set.of(project));
            if (installed.isEmpty()) {
                String name = version.file().filename();
                if (!FileUtils.isNameValid(name)
                        || !ModManager.MOD_EXTENSIONS.contains(FileUtils.getExtension(name).toLowerCase(Locale.ROOT)))
                    throw new PlanningException("mods.install.file_conflict", name, Set.of(project));
                checkDestination(directory.resolve(name), Set.of(project));
                Project previous = names.putIfAbsent(name, project);
                if (previous != null)
                    throw new PlanningException("mods.install.file_conflict", name, Set.of(project, previous));
            }
            entries.add(new Entry(version.name(), version, installed));
        }
        return entries;
    }

    private boolean matchesTargetGame(RemoteAddon.Version version) {
        return gameVersion.map(version.gameVersions()::contains).orElse(true);
    }

    private boolean isCompatible(RemoteAddon.Version version, boolean requireInstanceCompatibility) {
        if (!matchesTargetGame(version))
            return false;
        if (requireInstanceCompatibility)
            return isCompatible(version, instanceGameVersion, instanceLoaders);
        return rootLoaders.isEmpty() || (version.source() == RemoteAddon.Source.CURSEFORGE && version.loaders().isEmpty())
                || !Collections.disjoint(rootLoaders, runtimeLoaderNames(version));
    }

    public static boolean isCompatible(RemoteAddon.Version version, String gameVersion, Set<ModLoaderType> loaders) {
        return version.gameVersions().contains(gameVersion)
                && ((version.source() == RemoteAddon.Source.CURSEFORGE && version.loaders().isEmpty())
                || version.loaders().stream().anyMatch(loader -> loader.type() instanceof ModLoaderType type
                && (loaders.contains(type) || loaders.stream().anyMatch(runtime ->
                        runtime.additionalSupportedLoader(gameVersion).filter(type::equals).isPresent()))));
    }

    private Set<String> runtimeLoaderNames(RemoteAddon.Version version) {
        var declared = version.loaders().stream().map(RemoteModInstall::loaderName).collect(Collectors.toUnmodifiableSet());
        if (declared.isEmpty())
            return declared;
        Set<String> runtimes = new HashSet<>(declared);
        String target = gameVersion.orElse("");
        for (ModLoaderType runtime : ModLoaderType.values()) {
            if (runtime.additionalSupportedLoader(target).map(ModLoaderType::name).filter(declared::contains).isPresent())
                runtimes.add(runtime.name());
        }
        return Set.copyOf(runtimes);
    }

    private static String loaderName(AddonLoader loader) {
        return loader.type() instanceof ModLoaderType type ? type.name() : loader.name().toLowerCase(Locale.ROOT);
    }

    private Set<String> sharedLoaders(Collection<RemoteAddon.Version> selected) throws PlanningException {
        if (rootLoaders.size() == 1)
            return rootLoaders;

        Set<String> shared = new HashSet<>();
        Set<Project> conflicts = new HashSet<>();
        for (var version : selected) {
            var names = runtimeLoaderNames(version);
            if (names.isEmpty())
                continue;
            if (shared.isEmpty()) {
                shared.addAll(names);
                conflicts.add(Project.of(version));
            } else if (shared.retainAll(names)) {
                conflicts.add(Project.of(version));
                if (shared.isEmpty())
                    throw new PlanningException("mods.install.dependency_conflict", version.name(), conflicts);
            }
        }
        return Set.copyOf(shared);
    }

    private RemoteAddon.Version exactVersion(String versionId) throws Exception {
        if (!exactVersions.containsKey(versionId)) {
            exactVersions.put(versionId, context.run(RemoteModPreview.loadExactVersion(provider, versionId))
                    .orElseThrow(() -> new PlanningException("mods.install.unresolved", versionId)));
        }
        return exactVersions.get(versionId);
    }

    public static @Unmodifiable List<RemoteAddon.Dependency> declaredRequiredDependencies(RemoteAddon.Version version) {
        return version.dependencies().stream()
                .filter(dependency -> dependency.getType() == RemoteAddon.DependencyType.REQUIRED)
                .map(RemoteModInstall::requiredChoice).distinct().toList();
    }

    public static RemoteAddon.Dependency requiredChoice(RemoteAddon.Dependency dependency) {
        var source = dependency.getSource();
        var id = dependency.getId();
        if (source != null && id != null)
            return RemoteAddon.Dependency.ofGeneral(RemoteAddon.DependencyType.REQUIRED, source, id);
        if (source == RemoteAddon.Source.MODRINTH && dependency.getVersionId().isPresent())
            return RemoteAddon.Dependency.ofModrinth(RemoteAddon.DependencyType.REQUIRED, Optional.empty(), dependency.getVersionId());
        return dependency;
    }

    private List<Requirement> requiredDependencies(RemoteAddon.Version version) throws Exception {
        List<RemoteAddon.Dependency> dependencies = version.dependencies().stream()
                .filter(dependency -> dependency.getType() == RemoteAddon.DependencyType.REQUIRED).toList();
        return requirements(dependencies, version.name(), Project.of(version));
    }

    private List<Requirement> requirements(List<RemoteAddon.Dependency> dependencies, String title, Project origin)
            throws Exception {
        List<String> pins = dependencies.stream()
                .filter(dependency -> dependency.getId() == null && !skippedRequired.contains(requiredChoice(dependency)))
                .flatMap(dependency -> dependency.getVersionId().stream())
                .filter(id -> !exactVersions.containsKey(id))
                .distinct().toList();
        if (pins.size() > 1) {
            var versions = context.runAll(pins.stream()
                    .map(id -> RemoteModPreview.loadExactVersion(provider, id)).toList(), 6);
            for (int index = 0; index < pins.size(); index++) {
                var resolved = versions.get(index);
                if (resolved.isPresent())
                    exactVersions.put(pins.get(index), resolved.get());
            }
        }
        List<Requirement> requirements = new ArrayList<>();
        for (RemoteAddon.Dependency dependency : dependencies) {
            if (skippedRequired.contains(requiredChoice(dependency)))
                continue;
            RemoteAddon.Source source = Objects.requireNonNull(dependency.getSource());
            Optional<String> versionId = dependency.getVersionId();
            Optional<String> projectId = Optional.ofNullable(dependency.getId());
            if (projectId.isEmpty() && versionId.isPresent())
                projectId = Optional.of(exactVersion(versionId.orElseThrow()).projectId());
            String id = projectId.orElseThrow(() -> new PlanningException("mods.install.unresolved", title));
            if (!skippedRequired.contains(RemoteAddon.Dependency.ofGeneral(RemoteAddon.DependencyType.REQUIRED, source, id)))
                requirements.add(new Requirement(new Project(source, id), versionId, origin));
        }
        return requirements;
    }

    private List<Entry> resolvePreferred(List<Requirement> pending, Map<Project, RemoteAddon.Version> selected,
                                         RemoteAddon.Version root) throws Exception {
        if (isCompatible(root, instanceGameVersion, instanceLoaders)) {
            try {
                return resolve(pending, selected, true);
            } catch (PlanningException ignored) {
            }
        }
        return resolve(pending, selected, false);
    }

    private List<Entry> resolve(List<Requirement> pending, Map<Project, RemoteAddon.Version> selected,
                                boolean requireInstanceCompatibility) throws Exception {
        context.checkCancellation();
        if (!requireInstanceCompatibility)
            sharedLoaders(selected.values());
        Map<Project, List<Requirement>> unresolved = new LinkedHashMap<>();
        for (Requirement requirement : pending) {
            Project project = requirement.project();
            var chosen = selected.get(project);
            if (chosen == null) {
                unresolved.computeIfAbsent(project, ignored -> new ArrayList<>()).add(requirement);
            } else if (!requirement.accepts(chosen)) {
                throw new PlanningException("mods.install.version_conflict", project.id(),
                        new HashSet<>(List.of(project, requirement.origin())));
            }
        }
        if (unresolved.isEmpty()) {
            var entries = buildEntries(selected.values());
            checkIncompatibleDependencies(selected);
            return entries;
        }

        preloadProjectVersions(unresolved);
        Choice next = null;
        for (var group : unresolved.entrySet()) {
            context.checkCancellation();
            Choice choice = choice(group.getKey(), group.getValue(), requireInstanceCompatibility);
            if (next == null || choice.candidates().size() < next.candidates().size())
                next = choice;
        }

        Choice choice = Objects.requireNonNull(next);
        Project project = choice.project();
        List<Requirement> remaining = new ArrayList<>();
        unresolved.forEach((id, constraints) -> {
            if (!id.equals(project))
                remaining.addAll(constraints);
        });

        Set<Project> conflicts = new HashSet<>(choice.origins());
        PlanningException failure = new PlanningException("mods.install.unresolved", project.id());
        for (RemoteAddon.Version candidate : choice.candidates()) {
            context.checkCancellation();
            List<Requirement> dependencies;
            try {
                dependencies = requiredDependencies(candidate);
            } catch (PlanningException e) {
                failure = e;
                continue;
            }
            dependencies.addAll(remaining);
            selected.put(project, candidate);
            try {
                return resolve(dependencies, selected, requireInstanceCompatibility);
            } catch (PlanningException e) {
                selected.remove(project);
                if (!e.conflicts.contains(project))
                    throw e;
                conflicts.addAll(e.conflicts);
                failure = e;
            }
        }
        conflicts.remove(project);
        throw new PlanningException(failure.key(), failure.getMessage(), conflicts);
    }

    private Choice choice(Project project, List<Requirement> requirements, boolean requireInstanceCompatibility) throws Exception {
        Set<Project> origins = new HashSet<>();
        Optional<String> pin = Optional.empty();
        for (Requirement requirement : requirements) {
            origins.add(requirement.origin());
            if (requirement.versionId().isEmpty())
                continue;
            if (pin.isPresent() && !pin.equals(requirement.versionId()))
                throw new PlanningException("mods.install.version_conflict", project.id(), origins);
            pin = requirement.versionId();
        }
        @Unmodifiable List<RemoteAddon.Version> candidates;
        try {
            candidates = candidates(project, pin, requireInstanceCompatibility);
        } catch (PlanningException e) {
            throw new PlanningException(e.key(), e.getMessage(), origins);
        }
        if (candidates.isEmpty())
            throw new PlanningException("mods.install.unresolved", project.id(), origins);
        return new Choice(project, candidates, Set.copyOf(origins));
    }

    private @Unmodifiable List<RemoteAddon.Version> candidates(Project project, Optional<String> pin,
                                                              boolean requireInstanceCompatibility) throws Exception {
        var installed = installedVersions(project);
        if (!installed.isEmpty()) {
            var version = installed.get(0);
            if (installed.size() > 1 || pin.filter(id -> !id.equals(version.versionId())).isPresent()
                    || !isCompatible(version, requireInstanceCompatibility))
                throw new PlanningException("mods.install.existing_version", project.id());
            return List.of(version);
        }
        if (pin.isEmpty())
            return projectVersions(project).forGameVersion().stream()
                    .filter(version -> isCompatible(version, requireInstanceCompatibility)).toList();

        String versionId = pin.get();
        var known = projects.get(project);
        var pinned = known == null ? Optional.<RemoteAddon.Version>empty()
                : known.forGameVersion().stream().filter(version -> versionId.equals(version.versionId())).findFirst();
        var version = pinned.isPresent() ? pinned.get() : exactVersion(versionId);
        return isCompatible(version, requireInstanceCompatibility) && Project.of(version).equals(project)
                ? List.of(version) : List.of();
    }

    private void checkIncompatibleDependencies(Map<Project, RemoteAddon.Version> selected) throws Exception {
        for (RemoteAddon.Version version : selected.values()) {
            Project owner = Project.of(version);
            for (RemoteAddon.Dependency dependency : version.dependencies()) {
                if (dependency.getType() != RemoteAddon.DependencyType.INCOMPATIBLE)
                    continue;
                var source = dependency.getSource();
                var id = dependency.getId();
                var project = source == null || id == null ? Optional.<Project>empty() : Optional.of(new Project(source, id));
                var conflict = dependency.getVersionId().isPresent()
                        ? selectedPin(dependency, selected.values())
                        : project.map(selected::get);
                if (conflict.isPresent() && conflict.get() != version) {
                    throw new PlanningException("mods.install.dependency_conflict", conflict.get().name(),
                            Set.of(owner, Project.of(conflict.get())));
                }
                if (installedFiles.isEmpty())
                    continue;
                if (dependency.getVersionId().isPresent()) {
                    RemoteAddon.Version pinned;
                    try {
                        pinned = conflict.isPresent() ? conflict.get() : exactVersion(dependency.getVersionId().get());
                    } catch (PlanningException e) {
                        throw new PlanningException(e.key(), e.getMessage(), Set.of(owner));
                    }
                    if (!sameVersion(pinned, version) && installedFile(pinned).filter(path -> !isDisabled(path)).isPresent())
                        throw new PlanningException("mods.install.dependency_conflict", pinned.name(), Set.of(owner));
                } else if (project.isPresent()) {
                    for (var installed : installedVersions(project.get())) {
                        if (!sameVersion(installed, version) && installedFile(installed).filter(path -> !isDisabled(path)).isPresent())
                            throw new PlanningException("mods.install.dependency_conflict", installed.name(), Set.of(owner));
                    }
                }
            }
        }
    }

    private static boolean sameVersion(RemoteAddon.Version first, RemoteAddon.Version second) {
        return Project.of(first).equals(Project.of(second)) && first.versionId().equals(second.versionId());
    }

    private static Optional<RemoteAddon.Version> selectedPin(RemoteAddon.Dependency dependency,
                                                              Collection<RemoteAddon.Version> selected) {
        return dependency.getVersionId().flatMap(id -> selected.stream()
                .filter(version -> version.source() == dependency.getSource() && version.versionId().equals(id))
                .findFirst());
    }

    private @Unmodifiable List<RemoteAddon.Version> installedVersions(Project project) throws Exception {
        return installedFiles.isEmpty() ? List.of() : projectVersions(project).installed();
    }

    private void preloadProjectVersions(Map<Project, List<Requirement>> unresolved) throws Exception {
        @Unmodifiable List<Project> uncached = unresolved.entrySet().stream()
                .filter(entry -> !projects.containsKey(entry.getKey()))
                .filter(entry -> !installedFiles.isEmpty() || entry.getValue().stream().allMatch(requirement -> requirement.versionId().isEmpty()))
                .map(Map.Entry::getKey).toList();
        if (uncached.size() < 2)
            return;

        var catalogs = context.runAll(uncached.stream().map(this::loadProjectVersions).toList(), 6);
        for (int index = 0; index < uncached.size(); index++)
            rememberProjectVersions(uncached.get(index), catalogs.get(index));
    }

    private Task<@Unmodifiable List<RemoteAddon.Version>> loadProjectVersions(Project project) {
        return RemoteModPreview.loadVersions(provider, project.source(), project.id(),
                installedFiles.isEmpty() ? gameVersion : Optional.empty());
    }

    private ProjectVersions projectVersions(Project project) throws Exception {
        var known = projects.get(project);
        return known != null ? known : rememberProjectVersions(project, context.run(loadProjectVersions(project)));
    }

    private ProjectVersions rememberProjectVersions(Project project, @Unmodifiable List<RemoteAddon.Version> versions)
            throws IOException {
        List<RemoteAddon.Version> forGameVersion = new ArrayList<>();
        List<RemoteAddon.Version> installed = new ArrayList<>();
        for (var version : versions) {
            context.checkCancellation();
            if (installedFile(version).isPresent())
                installed.add(version);
            if (matchesTargetGame(version))
                forGameVersion.add(version);
        }
        var result = new ProjectVersions(forGameVersion.stream().sorted(PREFERRED_VERSION).toList(), List.copyOf(installed));
        projects.put(project, result);
        return result;
    }

    private static Optional<FileDownloadTask.IntegrityCheck> checksum(RemoteAddon.File file) {
        return Optional.ofNullable(FileDownloadTask.IntegrityCheck.of("SHA-1", file.hashes().get("sha1")))
                .or(() -> Optional.ofNullable(file.getIntegrityCheck()))
                .filter(check -> !check.checksum().isEmpty());
    }

    private Optional<Path> installedFile(RemoteAddon.Version version) throws IOException {
        if (installedFiles.isEmpty())
            return Optional.empty();

        Path disabled = null;
        for (var file : version.files()) {
            var checksum = checksum(file);
            if (checksum.isEmpty())
                continue;
            Path match = findInstalledFile(checksum.get());
            if (match == null)
                continue;
            if (!isDisabled(match))
                return Optional.of(match);
            disabled = match;
        }
        return Optional.ofNullable(disabled);
    }

    private Path findInstalledFile(FileDownloadTask.IntegrityCheck check) throws IOException {
        String algorithm = check.algorithm();
        if (!installedHashes.containsKey(algorithm)) {
            Map<String, Path> files = new HashMap<>();
            for (Path path : installedFiles) {
                context.checkCancellation();
                files.putIfAbsent(DigestUtils.digestToString(algorithm, path), path);
            }
            installedHashes.put(algorithm, files);
        }
        return installedHashes.get(algorithm).get(check.checksum().toLowerCase(Locale.ROOT));
    }

    private static boolean isDisabled(Path path) {
        return path.getFileName().toString().endsWith(DISABLED_EXTENSION);
    }

    public static Task<Plan> install(DownloadProvider provider, Plan plan) {
        return ioTask(context -> {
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
                checkDestination(plan.directory().resolve(file.filename()), Set.of());
                var task = new FileDownloadTask(provider.getDownloadCandidates(file.url()), staging.resolve(file.filename()),
                        checksum(file).orElse(null));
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
                    checkDestination(destination, Set.of());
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

    private static void checkDestination(Path destination, Set<Project> conflicts) throws PlanningException {
        String name = destination.getFileName().toString();
        String disabled = name + DISABLED_EXTENSION;
        if (Files.exists(destination.resolveSibling(disabled), LinkOption.NOFOLLOW_LINKS))
            throw new PlanningException("mods.install.disabled", disabled, conflicts);
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS))
            throw new PlanningException("mods.install.file_conflict", name, conflicts);
    }

    private static void verifyInstalledFiles(List<Entry> entries) throws IOException {
        for (Entry entry : entries) {
            if (entry.installedFile().isEmpty())
                continue;
            Path installed = entry.installedFile().get();
            if (!Files.isRegularFile(installed) || !matchesVersion(installed, entry.version())) {
                var disabled = installed.resolveSibling(installed.getFileName() + DISABLED_EXTENSION);
                if (Files.exists(disabled, LinkOption.NOFOLLOW_LINKS))
                    throw new PlanningException("mods.install.disabled", disabled.getFileName().toString());
                throw new PlanningException("mods.install.file_conflict", installed.getFileName().toString());
            }
        }
    }

    private static boolean matchesVersion(Path installed, RemoteAddon.Version version) throws IOException {
        for (var file : version.files()) {
            var check = checksum(file);
            if (check.isEmpty())
                continue;
            try {
                ChecksumMismatchException.verifyChecksum(installed, check.get().algorithm(), check.get().checksum());
                return true;
            } catch (ChecksumMismatchException ignored) {
            } catch (NoSuchFileException ignored) {
                return false;
            }
        }
        return false;
    }
}
