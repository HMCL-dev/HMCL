// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.update;

import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.addon.LocalAddonFile;
import org.jackhuang.hmcl.addon.RemoteAddon;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.util.Lang;
import org.jackhuang.hmcl.util.Pair;
import org.jackhuang.hmcl.util.SimpleMultimap;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

import static org.jackhuang.hmcl.util.Pair.pair;
import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

public class AddonCheckUpdatesTask extends Task<AddonUpdates> {
    private final Task<List<Pair<AddonUpdate, @Nullable AddonUpdate>>> dependent;

    public AddonCheckUpdatesTask(DownloadProvider downloadProvider, String gameVersion, Collection<? extends LocalAddonFile<?>> addons) {
        dependent = Task.supplyAsync(Schedulers.io(), () -> {
            SimpleMultimap<Path, AddonUpdateConditions, List<AddonUpdateConditions>> addonsToUpdate
                    = new SimpleMultimap<>(Lang.newHashMap(addons.size()), ArrayList::new);
            for (var addon : addons) {
                var condition = addon.getTargetVersionRestrictions();
                if (condition != null) addonsToUpdate.put(addon.getFile(), condition);
            }

            EnumMap<RemoteAddon.Source, Map<Path, Pair<AddonUpdateConditions, RemoteAddon.Version>>> result = new EnumMap<>(RemoteAddon.Source.class);
            for (RemoteAddon.Source source : RemoteAddon.Source.values()) {
                Map<Path, Pair<AddonUpdateConditions, RemoteAddon.Version>> remoteVersions = new HashMap<>();

                if (source.getRepository().isAvailable()) {
                    try {
                        var fetched = source.getRepository().getRemoteVersionsByLocalFiles(addonsToUpdate.keys());
                        for (var entry : fetched.entrySet()) {
                            Path path = entry.getKey();
                            addonsToUpdate.get(path).forEach(addonAndCondition ->
                                    remoteVersions.put(path, pair(addonAndCondition, entry.getValue())));
                        }
                    } catch (Exception e) {
                        LOG.warning("Failed to get remote file from " + source.getFancyName(), e);
                    }
                }

                result.put(source, remoteVersions);
            }

            return result;
        }).setName(i18n("update.checking")).setSignificance(TaskSignificance.MAJOR).thenComposeAsync(result ->
                Task.allOf(addons.stream().map(addon -> Task.supplyAsync(Schedulers.io(), () -> {
                    AddonUpdate candidate = null;
                    AddonUpdate candidateRelease = null;
                    for (RemoteAddon.Source source : RemoteAddon.Source.values()) {
                        AddonUpdate update = null;
                        AddonUpdate updateRelease = null;
                        try {
                            Pair<AddonUpdateConditions, RemoteAddon.Version> conditionsAndVersion
                                    = result.get(source).get(addon.getFile());
                            if (conditionsAndVersion == null) continue;
                            var u = checkAddonUpdates(addon, downloadProvider, gameVersion, source, conditionsAndVersion.key(), conditionsAndVersion.value());
                            if (u != null) {
                                update = u.key();
                                updateRelease = u.value();
                            }
                        } catch (IOException e) {
                            LOG.warning(String.format("Cannot check update for addon %s.", addon.getFileName()), e);
                        }
                        if (update == null) continue;
                        if (candidate == null || candidate.targetVersion().datePublished().isBefore(update.targetVersion().datePublished()))
                            candidate = update;

                        if (updateRelease == null) continue;
                        if (candidateRelease == null || candidateRelease.targetVersion().datePublished().isBefore(updateRelease.targetVersion().datePublished()))
                            candidateRelease = updateRelease;
                    }

                    if (candidate == null) return null; // If there's no candidate for all channels, then no candidate for release channel
                    return pair(candidate, candidateRelease);
                }).setName(addon.getFileName()).setSignificance(TaskSignificance.MAJOR).withCounter("update.checking")).toList(),
                        false)
        );

        setStage("update.checking");
        getProperties().put("total", addons.size());
    }

    @Override
    public boolean doPreExecute() {
        return true;
    }

    @Override
    public void preExecute() {
        notifyPropertiesChanged();
    }

    @Override
    public Collection<? extends Task<?>> getDependents() {
        return Collections.singleton(dependent);
    }

    @Override
    public void execute() throws Exception {
        List<AddonUpdate> commonUpdates = new ArrayList<>(), releaseUpdates = new ArrayList<>();
        dependent.getResult().stream().filter(Objects::nonNull)
                .forEachOrdered(pair -> {
                    commonUpdates.add(pair.key());
                    if (pair.value() != null) releaseUpdates.add(pair.value());
                });
        setResult(new AddonUpdates(commonUpdates, releaseUpdates));
    }

    /// @return A pair of addon update info, the first for all versions and the second for release versions only (might be null).
    @Nullable
    private static Pair<AddonUpdate, @Nullable AddonUpdate> checkAddonUpdates(LocalAddonFile<?> addon, DownloadProvider downloadProvider, String gameVersion, RemoteAddon.Source source, AddonUpdateConditions restrictions, @Nullable RemoteAddon.Version currentVersion) throws IOException {
        if (currentVersion == null) return null;

        if (!source.getRepository().isAvailable()) return null;
        var stream = source.getRepository().getRemoteVersionsById(downloadProvider, currentVersion.projectId())
                .filter(version -> version.gameVersions().contains(gameVersion));
        if (currentVersion.gameVersions().contains(gameVersion)) // Otherwise it means we are upgrading from another game version
            stream = stream.filter(version -> version.datePublished().isAfter(currentVersion.datePublished()));
        for (var p : restrictions.restrictions())
            stream = stream.filter(p);

        List<RemoteAddon.Version> remoteVersions = stream.sorted(Comparator.comparing(RemoteAddon.Version::datePublished).reversed()).toList();
        if (remoteVersions.isEmpty()) return null;
        var release = remoteVersions.stream()
                .filter(v -> v.versionType() == RemoteAddon.VersionType.Release)
                .findFirst().orElse(null);

        return Pair.pair(
                new AddonUpdate(addon, currentVersion, remoteVersions.get(0)), // All channels
                release != null ? new AddonUpdate(addon, currentVersion, release) : null // Release channel
        );
    }
}
