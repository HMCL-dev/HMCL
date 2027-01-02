// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download;

import org.glavo.url.WebURL;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.time.Duration;
import java.util.Objects;

/// Describes one source and the limits applied while attempting to download it.
///
/// @param url parsed URL, or `null` if parsing failed
/// @param rawUrl original text, required when `url` is `null`
/// @param retry retries after the initial attempt, or a negative value for the task default
/// @param connectTimeout HTTP connection timeout, or `null` for the default
/// @param readTimeout HTTP read timeout, or `null` for the default
/// @param splitPolicy limits on parallel range requests, forced to [DownloadSplitPolicy#NEVER]
///        for BMCLAPI and unparsed URLs
/// @author Glavo
@NotNullByDefault
public record DownloadCandidate(
        @Nullable WebURL url,
        @Nullable String rawUrl,
        int retry,
        @Nullable Duration connectTimeout,
        @Nullable Duration readTimeout,
        DownloadSplitPolicy splitPolicy
) {

    /// Creates a candidate with the default retry, timeout and source policies.
    public static DownloadCandidate of(WebURL url) {
        return new DownloadCandidate(url, null, -1, null, null);
    }

    /// Creates a candidate with default policies, retaining the input even if parsing fails.
    public static DownloadCandidate of(String url) {
        return new DownloadCandidate(WebURL.tryParse(url), url, -1, null, null);
    }

    /// Selects the default split policy for the parsed URL.
    public DownloadCandidate(@Nullable WebURL url, @Nullable String rawUrl, int retry,
                             @Nullable Duration connectTimeout, @Nullable Duration readTimeout) {
        this(url, rawUrl, retry, connectTimeout, readTimeout,
                url == null ? DownloadSplitPolicy.NEVER : DownloadSplitPolicy.forUrl(url));
    }

    /// Creates a candidate with explicit download limits.
    ///
    /// @throws NullPointerException if both URL representations are absent or the policy is null
    public DownloadCandidate {
        if (url == null)
            Objects.requireNonNull(rawUrl, "Missing download URL");
        Objects.requireNonNull(splitPolicy);
        if (url == null || DownloadSplitPolicy.isBmclapi(url))
            splitPolicy = DownloadSplitPolicy.NEVER;
    }

    /// Returns a candidate with the same URL and retry settings and no parallel requests.
    public DownloadCandidate withoutSplitting() {
        return splitPolicy.maxConnections() == 1 ? this
                : new DownloadCandidate(url, rawUrl, retry, connectTimeout, readTimeout, DownloadSplitPolicy.NEVER);
    }

    /// Returns the serialized URL or the original input if parsing failed.
    public String displayUrl() {
        return url != null ? url.href() : Objects.requireNonNull(rawUrl);
    }
}
