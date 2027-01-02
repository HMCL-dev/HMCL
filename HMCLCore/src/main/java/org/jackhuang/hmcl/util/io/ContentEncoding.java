// SPDX-FileCopyrightText: Copyright (C) 2025 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.io;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLConnection;
import java.net.http.HttpHeaders;
import java.util.List;
import java.util.zip.GZIPInputStream;

/// Decodes a response body with at most one content coding.
///
/// @author Glavo
public enum ContentEncoding {
    /// Reads the original stream without decoding.
    IDENTITY {
        /// Returns the supplied stream.
        @Override
        public InputStream wrap(InputStream inputStream) {
            return inputStream;
        }
    },
    /// Decompresses a gzip stream.
    GZIP {
        /// Opens a [GZIPInputStream] over the supplied stream.
        @Override
        public InputStream wrap(InputStream inputStream) throws IOException {
            return new GZIPInputStream(inputStream);
        }
    };

    /// Reads the content coding as in [#fromHeaders], falling back to
    /// [URLConnection#getContentEncoding()] if the connection exposes no such field.
    ///
    /// @throws IOException if the coding is unsupported or more than one coding is present
    public static @NotNull ContentEncoding fromConnection(URLConnection connection) throws IOException {
        @Unmodifiable List<String> fields = UrlResponseInfo.headers(connection).allValues("content-encoding");
        if (!fields.isEmpty())
            return parse(fields);

        @Nullable String encoding = connection.getContentEncoding();
        return encoding == null ? IDENTITY : parse(List.of(encoding));
    }

    /// Reads all Content-Encoding fields, ignoring empty list elements and
    /// comparing coding names case-insensitively.
    ///
    /// @return [#IDENTITY] for an absent, empty or identity coding, or [#GZIP] for gzip
    /// @throws IOException if the coding is unsupported or more than one coding is present
    public static @NotNull ContentEncoding fromHeaders(HttpHeaders headers) throws IOException {
        return parse(headers.allValues("content-encoding"));
    }

    /// Accepts at most one nonempty coding across all comma-separated lists.
    private static ContentEncoding parse(@Unmodifiable List<String> fields) throws IOException {
        @Nullable String encoding = null;
        for (String field : fields) {
            for (String element : field.split(",")) {
                String coding = element.trim();
                if (coding.isEmpty())
                    continue;
                if (encoding != null)
                    throw new IOException("Multiple content encodings: " + fields);
                encoding = coding;
            }
        }

        if (encoding == null || "identity".equalsIgnoreCase(encoding))
            return IDENTITY;
        if ("gzip".equalsIgnoreCase(encoding))
            return GZIP;
        throw new IOException("Unsupported content encoding: " + encoding);
    }

    /// Returns a stream of decoded bytes. Closing it closes the supplied stream.
    ///
    /// @throws IOException if the decoder cannot read the stream header
    public abstract InputStream wrap(InputStream inputStream) throws IOException;
}
