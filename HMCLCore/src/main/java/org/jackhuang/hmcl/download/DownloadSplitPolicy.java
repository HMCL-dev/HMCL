// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download;

import org.glavo.url.WebURL;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.io.NetworkUtils;
import org.jetbrains.annotations.NotNullByDefault;

/// Limits parallel range requests for a single download candidate.
/// A transfer may use fewer requests depending on its progress and available capacity.
///
/// @param maxConnections maximum number of simultaneous requests, including the original request
/// @param minSplitSize minimum number of bytes in each part when dividing an unfinished range
@NotNullByDefault
public record DownloadSplitPolicy(int maxConnections, long minSplitSize) {
    /// Disables parallel requests while allowing sequential resumption.
    public static final DownloadSplitPolicy NEVER = new DownloadSplitPolicy(1, 0);

    /// Allows up to four requests with at least 2 MiB per part.
    public static final DownloadSplitPolicy NORMAL = new DownloadSplitPolicy(4, 2L * 1024 * 1024);

    /// Allows up to 32 requests with at least 512 KiB per part.
    /// Splitting therefore requires a response larger than the JDK keep-alive drain threshold.
    public static final DownloadSplitPolicy AGGRESSIVE = new DownloadSplitPolicy(32, 512L * 1024);

    /// Creates a set of per-download limits.
    ///
    /// @throws IllegalArgumentException if the request limit is not positive, the size is
    ///         negative, or the size is zero when parallel requests are allowed
    public DownloadSplitPolicy {
        if (maxConnections < 1)
            throw new IllegalArgumentException("maxConnections must be positive");
        if (minSplitSize < 0 || (maxConnections > 1 && minSplitSize == 0))
            throw new IllegalArgumentException("Invalid minimum split size: " + minSplitSize);
    }

    /// Returns the default limits for a file URL. Unknown sources and BMCLAPI
    /// use [#NEVER]. A mirror is classified independently of its upstream URL.
    public static DownloadSplitPolicy forUrl(WebURL url) {
        if (!NetworkUtils.isHttpUri(url) || isBmclapi(url))
            return NEVER;

        return switch (url.getWebHostname()) {
            case "cdn.modrinth.com" -> AGGRESSIVE;
            case "piston-data.mojang.com", "launcher.mojang.com", "libraries.minecraft.net",
                    "resources.download.minecraft.net", "files.minecraftforge.net", "maven.minecraftforge.net",
                    "edge.forgecdn.net", "mediafilez.forgecdn.net", "media.forgecdn.net" -> NORMAL;
            case "maven.neoforged.net", "neoforged.forgecdn.net" ->
                url.getPath().startsWith("/api/") ? NEVER : NORMAL;
            case "mod.mcimirror.top" ->
                url.getPath().startsWith("/data/") || url.getPath().startsWith("/files/") ? NORMAL : NEVER;
            default -> NEVER;
        };
    }

    /// Returns whether the URL targets the default BMCLAPI host or the configured BMCLAPI root.
    public static boolean isBmclapi(WebURL url) {
        if (!NetworkUtils.isHttpUri(url))
            return false;
        return "bmclapi2.bangbang93.com".equals(hostname(url))
                || matchesRoot(url, DownloadProvider.BMCLAPI_ROOT);
    }

    /// Ignores the DNS root label when comparing mirror hostnames.
    private static String hostname(WebURL url) {
        return StringUtils.removeSuffix(url.getWebHostname(), ".");
    }

    /// Tests the host, port and path boundary of a mirror root, ignoring query parameters.
    static boolean matchesRoot(WebURL url, WebURL root) {
        if (!hostname(url).equals(hostname(root)) || url.getPort() != root.getPort())
            return false;
        String path = root.getPath();
        int end = path.length();
        while (end > 0 && path.charAt(end - 1) == '/')
            end--;
        path = path.substring(0, end);
        return path.isEmpty() || url.getPath().equals(path) || url.getPath().startsWith(path + "/");
    }

    /// Returns limits that satisfy both policies, preventing a redirect from enabling
    /// or expanding parallel downloads.
    public DownloadSplitPolicy restrict(DownloadSplitPolicy other) {
        if (maxConnections == 1 || other.maxConnections == 1)
            return NEVER;
        return new DownloadSplitPolicy(Math.min(maxConnections, other.maxConnections),
                Math.max(minSplitSize, other.minSplitSize));
    }
}
