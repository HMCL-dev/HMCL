// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download;

import org.glavo.url.WebURL;
import org.jackhuang.hmcl.download.cleanroom.CleanroomRemoteVersion;
import org.jackhuang.hmcl.download.fabric.FabricRemoteVersion;
import org.jackhuang.hmcl.download.forge.ForgeRemoteVersion;
import org.jackhuang.hmcl.download.game.GameRemoteVersion;
import org.jackhuang.hmcl.download.neoforge.NeoForgeRemoteVersion;
import org.jackhuang.hmcl.download.optifine.OptiFineRemoteVersion;
import org.jackhuang.hmcl.game.AssetObject;
import org.jackhuang.hmcl.game.GameComponentType;
import org.jackhuang.hmcl.game.HMCLCacheRepository;
import org.jackhuang.hmcl.setting.DownloadSource;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.util.RegionUtils;
import org.jackhuang.hmcl.util.versioning.GameVersionNumber;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.util.*;
import java.util.concurrent.CancellationException;

/// Orders original URLs and their mirrors according to the launcher's source preferences.
///
/// @author Glavo
@NotNullByDefault
public final class HMCLDownloadProvider extends DownloadProvider {
    /// Preference for version metadata requests.
    private volatile DownloadSource versionListSource = DownloadSource.DEFAULT;
    /// Preference for file requests, including game assets.
    private volatile DownloadSource fileSource = DownloadSource.DEFAULT;

    /// Orders an official source and a BMCLAPI mirror, disabling splitting for the mirror.
    private static DownloadCandidates getCandidates(
            DownloadSource source,
            WebURL defaultUrl, WebURL bmclapiUrl
    ) {
        DownloadCandidate official = DownloadCandidate.of(defaultUrl);
        DownloadCandidate mirror = DownloadCandidate.of(bmclapiUrl).withoutSplitting();
        if (source == DownloadSource.MIRROR)
            return DownloadCandidates.of(mirror, official);
        return "CN".equals(RegionUtils.MACHINE_REGION)
                ? DownloadCandidates.of(official, mirror)
                : DownloadCandidates.of(official);
    }

    /// Applies the first matching mirror rule per URL and disables parallel requests
    /// for metadata and all files served under this provider's BMCLAPI root.
    private DownloadCandidates getCandidates(DownloadSource source, List<String> urls, boolean metadata) {
        if (urls.isEmpty()) {
            throw new IllegalArgumentException("urls cannot be empty");
        }

        // true means prefer mirror, false means prefer official, null means do not use mirror
        @Nullable Boolean mirrorFirst;
        if ("CN".equals(RegionUtils.MACHINE_REGION)) {
            mirrorFirst = switch (source) {
                case DEFAULT, MIRROR -> true;
                case OFFICIAL -> false;
            };
        } else {
            mirrorFirst = switch (source) {
                case DEFAULT, OFFICIAL -> null;
                case MIRROR -> true;
            };
        }

        var candidates = new ArrayList<DownloadCandidate>(urls.size() * 2);
        for (String url : urls) {
            DownloadCandidate candidate = DownloadCandidate.of(url);
            if (candidate.url() == null || mirrorFirst == null) {
                candidates.add(candidate);
                continue;
            }

            boolean added = false;
            for (MirrorRule rule : rules) {
                @Nullable List<DownloadCandidate> list = rule.getCandidates(candidate, mirrorFirst);
                if (list != null) {
                    candidates.addAll(list);
                    added = true;
                    break;
                }
            }

            if (!added)
                candidates.add(candidate);
        }

        candidates.replaceAll(candidate -> metadata || (candidate.url() != null
                && DownloadSplitPolicy.matchesRoot(candidate.url(), bmclRootUrl))
                ? candidate.withoutSplitting() : candidate);
        return DownloadCandidates.of(List.copyOf(candidates));
    }

    /// Prefix for constructing BMCLAPI endpoints.
    private final String bmclRoot;
    /// Parsed root for recognizing BMCLAPI candidates, including URLs supplied directly.
    private final WebURL bmclRootUrl;
    /// URL rewrite rules in matching order.
    private final @Unmodifiable List<MirrorRule> rules;

    /// Creates a provider with an absolute BMCLAPI root without a trailing slash.
    public HMCLDownloadProvider(String bmclRoot) {
        this.bmclRoot = bmclRoot;
        this.bmclRootUrl = WebURL.parse(bmclRoot);
        this.rules = List.of(
                new SimpleRule("https://bmclapi2.bangbang93.com", bmclRoot),
                new SimpleRule("https://launchermeta.mojang.com", bmclRoot),
                new SimpleRule("https://piston-meta.mojang.com", bmclRoot),
                new SimpleRule("https://piston-data.mojang.com", bmclRoot),
                new SimpleRule("https://launcher.mojang.com", bmclRoot),
                new SimpleRule("https://libraries.minecraft.net", bmclRoot + "/libraries"),
                new SimpleRule("http://files.minecraftforge.net/maven", bmclRoot + "/maven"),
                new SimpleRule("https://files.minecraftforge.net/maven", bmclRoot + "/maven"),
                new SimpleRule("https://maven.minecraftforge.net", bmclRoot + "/maven"),
                (source, mirrorFirst) -> {
                    String neoforgedMaven = "https://maven.neoforged.net/";
                    String neoforgedMavenRelease = "https://maven.neoforged.net/releases/";

                    if (source.url() == null || !source.url().href().startsWith(neoforgedMaven))
                        return null;

                    var candidates = new ArrayList<DownloadCandidate>();

                    if (source.url().href().startsWith(neoforgedMavenRelease)) {
                        DownloadCandidate bmclapiMirror = DownloadCandidate.of(bmclRoot + "/maven/"
                                + source.url().href().substring(neoforgedMavenRelease.length()));

                        if (mirrorFirst) {
                            candidates.add(bmclapiMirror);
                            candidates.add(source);
                        } else {
                            candidates.add(source);
                            candidates.add(bmclapiMirror);
                        }
                    } else {
                        candidates.add(source);
                    }

                    // https://neoforged.forgecdn.net
                    candidates.add(DownloadCandidate.of("https://neoforged.forgecdn.net/" + source.url().href().substring(neoforgedMaven.length())));
                    return candidates;
                },
                new SimpleRule("http://dl.liteloader.com/versions", bmclRoot + "/maven"),
                new SimpleRule("https://dl.liteloader.com/versions", bmclRoot + "/maven"),
                new SimpleRule("https://meta.fabricmc.net", bmclRoot + "/fabric-meta"),
                new SimpleRule("https://maven.fabricmc.net", bmclRoot + "/maven"),
                new SimpleRule("https://authlib-injector.yushi.moe", bmclRoot + "/mirrors/authlib-injector"),
                new SimpleRule("https://repo1.maven.org/maven2", "https://mirrors.cloud.tencent.com/nexus/repository/maven-public"),
                new SimpleRule("https://repo.maven.apache.org/maven2", "https://mirrors.cloud.tencent.com/nexus/repository/maven-public"),
                new SimpleRule("https://hmcl.glavo.site/metadata/cleanroom", "https://alist.8mi.tech/d/mirror/HMCL-Metadata/Auto/cleanroom"),
                new SimpleRule("https://hmcl.glavo.site/metadata/fmllibs", "https://alist.8mi.tech/d/mirror/HMCL-Metadata/Auto/fmllibs"),
                new SimpleRule("https://zkitefly.github.io/unlisted-versions-of-minecraft", "https://alist.8mi.tech/d/mirror/unlisted-versions-of-minecraft/Auto"),

                // https://github.com/mcmod-info-mirror/mcim-rust-api
                new SimpleRule("https://api.modrinth.com", null, "https://mod.mcimirror.top/modrinth"),
                new SimpleRule("https://cdn.modrinth.com", null, "https://mod.mcimirror.top"),
                new SimpleRule("https://api.curseforge.com", null, "https://mod.mcimirror.top/curseforge"),
                new SimpleRule("https://edge.forgecdn.net", null, "https://mod.mcimirror.top")
        );
    }

    @Override
    protected Task<? extends ComponentRemoteVersionList<?>> fetchVersionsAsync(GameComponentType type, @Nullable GameVersionNumber gameVersion) {
        assert (gameVersion == null) == (type == GameComponentType.GAME);
        switch (type) {
            case FORGE -> {
                Task<ComponentRemoteVersionList<ForgeRemoteVersion>> fetchOfficial = ForgeRemoteVersion.fetchAsync(this, gameVersion);

                DownloadSource source = versionListSource;
                if (!"CN".equals(RegionUtils.MACHINE_REGION) && (source == DownloadSource.DEFAULT || source == DownloadSource.OFFICIAL)) {
                    return fetchOfficial;
                }

                Task<ComponentRemoteVersionList<ForgeRemoteVersion>> fetchBMCL = ForgeRemoteVersion.fetchBMCLAsync(this, bmclRoot, gameVersion);
                if (source == DownloadSource.MIRROR) {
                    return new FallbackTask<>(fetchBMCL, fetchOfficial);
                } else {
                    return new FallbackTask<>(fetchOfficial, fetchBMCL);
                }
            }
            case NEO_FORGE -> {
                Task<ComponentRemoteVersionList<NeoForgeRemoteVersion>> fetchOfficial = NeoForgeRemoteVersion.fetchAsync(this, gameVersion);

                DownloadSource source = versionListSource;
                if (!"CN".equals(RegionUtils.MACHINE_REGION) && (source == DownloadSource.DEFAULT || source == DownloadSource.OFFICIAL)) {
                    return fetchOfficial;
                }
                Task<ComponentRemoteVersionList<NeoForgeRemoteVersion>> fetchBMCL = NeoForgeRemoteVersion.fetchBMCLAsync(bmclRoot, gameVersion);
                if (source == DownloadSource.MIRROR || source == DownloadSource.DEFAULT) {
                    return new FallbackTask<>(fetchBMCL, fetchOfficial);
                } else {
                    return new FallbackTask<>(fetchOfficial, fetchBMCL);
                }
            }
            case OPTIFINE -> {
                return OptiFineRemoteVersion.fetchBMCLAsync(this, bmclRoot, gameVersion);
            }
        }

        return super.fetchVersionsAsync(type, gameVersion);
    }

    public void setFileSource(DownloadSource fileSource) {
        this.fileSource = Objects.requireNonNull(fileSource);
    }

    public void setVersionListSource(DownloadSource versionListSource) {
        this.versionListSource = Objects.requireNonNull(versionListSource);
    }

    @Override
    public HMCLCacheRepository getCacheRepository() {
        return HMCLCacheRepository.REPOSITORY;
    }

    @Override
    public DownloadCandidates getGameVersionListCandidates() {
        return getCandidates(
                versionListSource,
                GameRemoteVersion.VERSION_MANIFEST_URL,
                WebURL.parse(bmclRoot + "/mc/game/version_manifest.json")
        );
    }

    @Override
    public FabricLikeVersionListCandidates getFabricVersionListCandidates() {
        DownloadSource source = versionListSource;
        return new FabricLikeVersionListCandidates(
                getCandidates(source, FabricRemoteVersion.LOADER_META_URL, WebURL.parse(bmclRoot + "/fabric-meta/v2/versions/loader")),
                getCandidates(source, FabricRemoteVersion.GAME_META_URL, WebURL.parse(bmclRoot + "/fabric-meta/v2/versions/game"))
        );
    }

    @Override
    public DownloadCandidates getCleanroomVersionListCandidates() {
        return "CN".equals(RegionUtils.MACHINE_REGION)
                ? DownloadCandidates.of(CleanroomRemoteVersion.LOADER_LIST_URL, WebURL.parse("https://alist.8mi.tech/d/mirror/HMCL-Metadata/Auto/cleanroom/index.json"))
                : DownloadCandidates.of(CleanroomRemoteVersion.LOADER_LIST_URL);
    }

    @Override
    public DownloadCandidates getNeoForgeVersionListCandidates() {
        return "CN".equals(RegionUtils.MACHINE_REGION) && versionListSource != DownloadSource.OFFICIAL
                ? DownloadCandidates.of(NeoForgeRemoteVersion.MIRROR_META_URL, NeoForgeRemoteVersion.META_URL)
                : DownloadCandidates.of(NeoForgeRemoteVersion.META_URL, NeoForgeRemoteVersion.MIRROR_META_URL);
    }

    /// Returns candidate file URLs with per-source limits on parallel requests.
    @Override
    public DownloadCandidates getDownloadCandidates(List<String> urls) {
        return getCandidates(fileSource, urls, false);
    }

    /// Returns metadata candidates with parallel requests disabled.
    @Override
    public DownloadCandidates getVersionListCandidates(List<String> urls) {
        return getCandidates(versionListSource, urls, true);
    }

    /// Orders the official object and BMCLAPI mirror according to the file preference.
    @Override
    public DownloadCandidates getAssetObjectCandidates(AssetObject assetObject) {
        return getCandidates(
                fileSource,
                WebURL.parse("https://resources.download.minecraft.net/" + assetObject.getLocation()),
                WebURL.parse(bmclRoot + "/assets/" + assetObject.getLocation())
        );
    }

    @NotNullByDefault
    private static final class FallbackTask<T> extends Task<T> {

        private final Task<? extends T> task;
        private final Task<? extends T> fallback;

        public FallbackTask(Task<? extends T> task, Task<? extends T> fallback) {
            this.task = task;
            this.fallback = fallback;
            setSignificance(Task.Significance.MODERATE);
        }

        /// Tries the alternate source if the primary source fails.
        @Override
        public T execute(TaskExecutionContext context) throws Exception {
            try {
                return context.run(task);
            } catch (Exception failure) {
                if (context.isCancelled() || failure instanceof InterruptedException || failure instanceof CancellationException)
                    throw failure;
                return context.run(fallback);
            }
        }
    }

    @NotNullByDefault
    @FunctionalInterface
    private interface MirrorRule {
        @Nullable List<DownloadCandidate> getCandidates(DownloadCandidate source, boolean mirrorFirst);
    }

    @NotNullByDefault
    private record SimpleRule(String source, @Nullable String first, @Nullable String fallback) implements MirrorRule {
        public SimpleRule(String source, String target) {
            this(source, target, null);
        }

        @Override
        public @Nullable List<DownloadCandidate> getCandidates(DownloadCandidate source, boolean mirrorFirst) {
            if (source.url() == null || !source.url().href().startsWith(this.source))
                return null;

            boolean addSourceFirst = !mirrorFirst || first == null;
            String urlWithoutPrefix = source.url().href().substring(this.source.length());

            var candidates = new ArrayList<DownloadCandidate>();

            if (addSourceFirst)
                candidates.add(source);

            if (first != null)
                candidates.add(DownloadCandidate.of(first + urlWithoutPrefix));

            if (!addSourceFirst)
                candidates.add(source);

            if (fallback != null)
                candidates.add(DownloadCandidate.of(fallback + urlWithoutPrefix));

            return candidates;
        }
    }
}

