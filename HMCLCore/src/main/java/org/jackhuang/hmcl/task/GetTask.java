// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import com.google.gson.reflect.TypeToken;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.download.DownloadCandidates;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.io.NetworkUtils;
import org.jackhuang.hmcl.util.io.UrlResponseInfo;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/// Downloads text, decoding HTTP responses using their declared charset or UTF-8.
public final class GetTask extends FetchTask<String> {

    /// Creates a text download task for one URL.
    public GetTask(WebURL url) {
        this(List.of(url));
        setName(url.toString());
    }

    /// Creates a text download task with a snapshot of nonempty candidate URLs in attempt order.
    public GetTask(List<WebURL> url) {
        super(DownloadCandidates.ofUrls(url));
        setName(url.get(0).toString());
    }

    /// Creates a text download task using the supplied candidate order and retry settings.
    public GetTask(DownloadCandidates candidates) {
        super(candidates);
        setName(candidates.getPrimaryCandidate().displayUrl());
    }

    /// {@inheritDoc}
    @Override
    protected String useCachedResult(Path cachedFile, String contentType) throws IOException {
        return new String(Files.readAllBytes(cachedFile), NetworkUtils.getCharsetFromContentType(contentType));
    }

    /// Text decoding requires the Content-Type of the original response.
    @Override
    protected boolean supportsHashLookup(String sha1) {
        return false;
    }

    /// {@inheritDoc}
    @Override
    protected Context<String> getContext(@Nullable UrlResponseInfo response) {
        long length = -1;
        if (response != null)
            length = response.headers().firstValueAsLong("content-length").orElse(-1L);
        final var baos = new ByteArrayOutputStream(length <= 0 ? 8192 : (int) length);

        return new Context<>() {
            /// {@inheritDoc}
            @Override
            public void write(byte[] buffer, int offset, int len) {
                baos.write(buffer, offset, len);
            }

            /// {@inheritDoc}
            @Override
            public String finish(@Nullable UrlResponseInfo response) {
                byte @Unmodifiable [] bytes = baos.toByteArray();
                if (response != null)
                    tryCache(() -> repository.cacheBytes(response, bytes));
                return new String(bytes, NetworkUtils.getCharsetFromContentType(response == null ? "" : response.contentType()));
            }
        };
    }

    /// Parses the downloaded text as a non-null JSON value of the given class.
    public <T> Task<T> thenGetJsonAsync(Class<T> type) {
        return thenGetJsonAsync(TypeToken.get(type));
    }

    /// Parses the downloaded text as a non-null JSON value of the specified generic type.
    public <T> Task<T> thenGetJsonAsync(TypeToken<T> type) {
        return thenApplyAsync(jsonString -> JsonUtils.fromNonNullJson(jsonString, type));
    }
}
