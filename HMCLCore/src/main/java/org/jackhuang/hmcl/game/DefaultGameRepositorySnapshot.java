// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.game;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Default implementation of a repository index snapshot for [DefaultGameRepository].
///
/// Package-private repository code assembles an instance in an unpublished construction phase and
/// calls [#seal()] before exposing it as a [GameRepositorySnapshot]. Once sealed, its contents never
/// change.
///
/// Mutation methods are package-private: only code in `org.jackhuang.hmcl.game` may assemble a
/// snapshot. Subclasses such as HMCL-specific snapshots may override [#newEmpty()] to preserve
/// concrete type through [#mutableCopy()], analogous to
/// [DefaultGameInstance#withNewSnapshot(DefaultGameRepositorySnapshot)].
@NotNullByDefault
public class DefaultGameRepositorySnapshot implements GameRepositorySnapshot {
    protected final DefaultGameRepository repository;
    protected final DefaultGameRepositoryLayout layout;
    private Map<GameInstanceID, DefaultGameInstance> instances;
    /// Installation tokens retained across snapshot copies until the corresponding entry is replaced.
    private final Map<GameInstanceID, Installation> installations = new HashMap<>();
    private boolean sealed;

    /// Creates an empty unsealed snapshot for building a new snapshot.
    ///
    /// @param repository the owning repository
    /// @param layout     the layout for this snapshot
    public DefaultGameRepositorySnapshot(DefaultGameRepository repository, DefaultGameRepositoryLayout layout) {
        this.repository = repository;
        this.layout = layout;
        this.instances = new TreeMap<>();
        this.sealed = false;
    }

    /// Creates an empty unsealed snapshot of the same concrete type as this snapshot.
    ///
    /// @return a new empty unsealed snapshot
    protected DefaultGameRepositorySnapshot newEmpty() {
        return new DefaultGameRepositorySnapshot(repository, layout);
    }

    /// Freezes this snapshot so its instance map can no longer be modified.
    void seal() {
        if (!sealed) {
            instances = Collections.unmodifiableMap(new TreeMap<>(instances));
            sealed = true;
        }
    }

    private void checkMutable() {
        if (sealed) {
            throw new IllegalStateException("Snapshot has been published and cannot be modified");
        }
    }

    /// {@inheritDoc}
    @Override
    public DefaultGameRepository getRepository() {
        return repository;
    }

    /// {@inheritDoc}
    @Override
    public DefaultGameRepositoryLayout getLayout() {
        return layout;
    }

    /// Returns the instance with the given id.
    ///
    /// @param id the instance id
    /// @return the instance, or `null` when absent
    public @Nullable DefaultGameInstance get(GameInstanceID id) {
        return instances.get(id);
    }

    /// Returns the registered instance with the given id.
    ///
    /// @param id the instance id
    /// @return the registered instance
    /// @throws NoSuchGameInstanceException if the instance is absent
    public DefaultGameInstance getRegistered(GameInstanceID id) throws NoSuchGameInstanceException {
        DefaultGameInstance instance = instances.get(id);
        if (instance != null) {
            return instance;
        }
        throw new NoSuchGameInstanceException(id);
    }

    /// {@inheritDoc}
    @Override
    public boolean hasInstance(GameInstanceID instanceId) {
        return instances.containsKey(instanceId);
    }

    /// {@inheritDoc}
    @Override
    public DefaultGameInstance getInstance(GameInstanceID instanceId) throws NoSuchGameInstanceException {
        return getRegistered(instanceId);
    }

    /// {@inheritDoc}
    @Override
    public @Nullable DefaultGameInstance findInstance(GameInstanceID instanceId) {
        return instances.get(instanceId);
    }

    /// {@inheritDoc}
    @Override
    public int getInstanceCount() {
        return instances.size();
    }

    /// {@inheritDoc}
    @Override
    public Collection<? extends DefaultGameInstance> getInstances() {
        return List.copyOf(instances.values());
    }

    /// {@inheritDoc}
    @Override
    public Collection<GameInstanceManifest> getInstanceManifests() {
        return instances.values().stream()
                .map(instance -> instance.manifest)
                .toList();
    }

    /// Adds or replaces an instance in this unsealed snapshot.
    ///
    /// @param instance the instance bound to this snapshot
    void put(DefaultGameInstance instance) {
        checkMutable();
        instances.put(instance.getId(), instance);
        installations.remove(instance.getId());
    }

    /// Identifies a creating draft's publication by reference, independently of file metadata equality.
    ///
    /// @param attributes the new manifest's attributes immediately after it was written
    private record Installation(BasicFileAttributes attributes) {
        /// Returns whether the manifest still has the recorded file key, timestamps and size.
        boolean matches(BasicFileAttributes current) {
            return current.isRegularFile() && Objects.equals(attributes.fileKey(), current.fileKey())
                    && attributes.creationTime().equals(current.creationTime())
                    && attributes.lastModifiedTime().equals(current.lastModifiedTime())
                    && attributes.size() == current.size();
        }
    }

    /// Records the newly written manifest for later cleanup if the instance survived validation.
    void recordInstallation(GameInstanceID id) {
        checkMutable();
        @Nullable DefaultGameInstance instance = get(id);
        if (instance != null) {
            try {
                installations.put(id, new Installation(readManifestAttributes(instance.getManifestFile())));
            } catch (IOException e) {
                LOG.warning("Unable to record installation identity for " + id, e);
            }
        }
    }

    /// Reads the manifest's own attributes without following a replacement symbolic link.
    private static BasicFileAttributes readManifestAttributes(Path file) throws IOException {
        return Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }

    /// Carries the original installation identity across a reload of its manifest path.
    void putReloaded(DefaultGameInstance instance, DefaultGameRepositorySnapshot previous) {
        put(instance);
        GameInstanceID id = instance.getId();
        @Nullable Installation installation = previous.installations.get(id);
        if (installation == null || layout != previous.layout)
            return;

        @Nullable DefaultGameInstance original = previous.get(id);
        if (original != null && original.getManifestFile().equals(instance.getManifestFile())) {
            installations.put(id, installation);
        }
    }

    /// Checks the creating draft's identity, the reloaded manifest, and the file attributes
    /// before removing an installation. File keys, when available, distinguish identical copies.
    ///
    /// @throws IOException if the current manifest's attributes cannot be read
    boolean containsInstallation(DefaultGameInstance installed) throws IOException {
        GameInstanceID id = installed.getId();
        @Nullable Installation installation = installations.get(id);
        if (installation == null || installation != installed.getSnapshot().installations.get(id))
            return false;
        // Compare the persisted representation only during cleanup, not on every refresh.
        GameInstanceManifest manifest = getInstance(id).getManifest();
        if (manifest != installed.getManifest() && !installed.getManifest().toJsonObject().equals(manifest.rawJson()))
            return false;
        return installation.matches(readManifestAttributes(installed.getManifestFile()));
    }

    /// Removes the instance with the given id.
    ///
    /// @param id the instance id
    void remove(GameInstanceID id) {
        checkMutable();
        instances.remove(id);
        installations.remove(id);
    }

    /// Remove invalid instances.
    /// TODO: In the future we could retain these instances and show their status in the UI.
    void removeInvalidInstances() {
        checkMutable();

        HashSet<GameInstanceID> visited = null;
        loop:
        for (DefaultGameInstance instance : List.copyOf(instances.values())) {
            if (instance.getManifest().inheritsFrom() == null) {
                continue;
            }

            if (visited != null)
                visited.clear();
            else
                visited = new HashSet<>();

            DefaultGameInstance current = instance;
            visited.add(current.getId());
            while (current.getManifest().inheritsFrom() != null) {
                GameInstanceID parentId = current.getManifest().inheritsFrom();
                if (!visited.add(parentId)) {
                    // DefaultGameRepositorySnapshot.resolve can handle circular references
                    continue loop;
                }

                DefaultGameInstance parent = instances.get(parentId);
                if (parent == null) {
                    LOG.warning("Instance " + current.getId() + " inherits from missing instance " + parentId);

                    for (DefaultGameInstance toRemoved = instance; toRemoved != null; ) {
                        remove(toRemoved.getId());
                        toRemoved = toRemoved.getManifest().inheritsFrom() != null
                                ? instances.get(toRemoved.getManifest().inheritsFrom())
                                : null;
                    }

                    break;
                }
                current = parent;
            }
        }

    }

    /// Creates an unpublished mutable copy with instances rebound to the copy.
    ///
    /// The caller must call [#seal()] before retaining or publishing the result as a snapshot.
    ///
    /// @return the mutable construction copy
    DefaultGameRepositorySnapshot mutableCopy() {
        DefaultGameRepositorySnapshot newSnapshot = newEmpty();
        for (DefaultGameInstance instance : instances.values()) {
            newSnapshot.put(instance.withNewSnapshot(newSnapshot));
        }
        newSnapshot.installations.putAll(installations);
        return newSnapshot;
    }

    public GameInstanceManifest resolve(GameInstanceManifest manifest) throws NoSuchGameInstanceException {
        return resolve(manifest, new HashSet<>());
    }

    /// Resolves official-layout inheritance and patches without launch-library deduplication.
    ///
    /// @param manifest      the manifest to resolve
    /// @param resolvedSoFar instance ids already visited in the inheritance chain
    /// @return the resolved manifest views
    /// @throws NoSuchGameInstanceException if an inherited parent is missing from this snapshot
    private GameInstanceManifest resolve(
            GameInstanceManifest manifest,
            @Nullable Set<GameInstanceID> resolvedSoFar) throws NoSuchGameInstanceException {
        GameInstanceManifest resolvedManifest;

        if (manifest.inheritsFrom() == null) {
            if (manifest.isRoot()) {
                resolvedManifest = manifest.patches() != null
                        ? new GameInstanceManifest(manifest.id()).withPatches(manifest.patches())
                        : manifest;
            } else {
                resolvedManifest = manifest;
            }
            resolvedManifest = resolvedManifest.withJar(manifest.jar() == null ? manifest.id() : manifest.jar());
        } else {
            if (resolvedSoFar == null) {
                resolvedSoFar = new HashSet<>();
            }

            // To maximize the compatibility.
            if (!resolvedSoFar.add(manifest.id())) {
                LOG.warning("Found circular dependency instances: " + resolvedSoFar);
                resolvedManifest = (manifest.jar() == null ? manifest.withJar(manifest.id()) : manifest)
                        .withInheritsFrom(null);
            } else {
                DefaultGameInstance parentInstance = instances.get(manifest.inheritsFrom());
                if (parentInstance == null) {
                    throw new NoSuchGameInstanceException(manifest.inheritsFrom());
                }

                // It is supposed to auto-install a version in getVersion.
                GameInstanceManifest parentResolved = resolve(parentInstance.getManifest(), resolvedSoFar);
                resolvedManifest = manifest.merge(parentResolved);
            }
        }

        var builder = new GameInstanceManifest.Builder(resolvedManifest);

        if (manifest.patches() != null && !manifest.patches().isEmpty()) {
            // Assume patches themselves do not have patches recursively.
            List<GameInstancePatch> sortedPatches = manifest.patches().stream()
                    .sorted(Comparator.comparing(GameInstancePatch::getPriority))
                    .toList();
            for (GameInstancePatch patch : sortedPatches) {
                builder.merge(patch);
            }
        }

        builder.setId(manifest.id());
        builder.setPatches(null);
        return builder.toManifest();
    }

}
