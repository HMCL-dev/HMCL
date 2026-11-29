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
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

public class AddonCheckUpdatesTask extends Task<AddonUpdates> {
    private final Task<List<Pair<AddonUpdate, @Nullable AddonUpdate>>> dependent;

    public AddonCheckUpdatesTask(DownloadProvider downloadProvider, String gameVersion, Collection<? extends LocalAddonFile<?>> addons) {
        dependent = Task.supplyAsync(Schedulers.io(), () -> {
            Map<Path, LocalAddonFile<?>> localAddons = Lang.newHashMap(addons.size());
            for (var addon : addons) {
                localAddons.put(addon.getFile(), addon);
            }

            EnumMap<RemoteAddon.Source, Map<LocalAddonFile<?>, RemoteAddon.Version>> result = new EnumMap<>(RemoteAddon.Source.class);
            for (RemoteAddon.Source source : RemoteAddon.Source.values()) {
                Map<LocalAddonFile<?>, RemoteAddon.Version> remoteVersions = Map.of();
                try {
                    var fetched = source.getRepository().getRemoteVersionsByLocalFiles(localAddons.keySet());
                    remoteVersions = Lang.newHashMap(fetched.size());
                    for (var entry : fetched.entrySet()) {
                        remoteVersions.put(localAddons.get(entry.getKey()), entry.getValue());
                    }
                } catch (IOException e) {
                    LOG.warning("Failed to get remote file from " + source.getFancyName(), e);
                }

                result.put(source, remoteVersions);
            }

            return result;
        }).setName(i18n("update.checking")).setSignificance(TaskSignificance.MAJOR).thenComposeAsync(result ->
                Task.allOf(addons.stream().map(addon ->
                        Task.supplyAsync(Schedulers.io(), () -> {
                            AddonUpdate candidate = null;
                            AddonUpdate candidateRelease = null;
                            for (RemoteAddon.Source source : RemoteAddon.Source.values()) {
                                AddonUpdate update = null;
                                AddonUpdate updateRelease = null;
                                try {
                                    var u = addon.checkUpdates(downloadProvider, gameVersion, source, result.get(source).get(addon));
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
                            return Pair.pair(candidate, candidateRelease);
                        }).setName(addon.getFileName()).setSignificance(TaskSignificance.MAJOR).withCounter("update.checking")
                ).toList()
        ));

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
    public boolean isRelyingOnDependents() {
        return false;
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
}
