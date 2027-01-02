// SPDX-FileCopyrightText: Copyright (C) 2025 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.io;

import org.glavo.url.WebURL;
import org.jetbrains.annotations.Unmodifiable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URLConnection;
import java.net.http.HttpHeaders;
import java.util.List;
import java.util.Map;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.jackhuang.hmcl.util.Pair.pair;
import static org.jackhuang.hmcl.util.io.NetworkUtils.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * @author Glavo
 */
public class NetworkUtilsTest {

    /// Ensures cache keys retain escaped delimiters, credentials, and non-default ports.
    @Test
    public void dropQueryPreservesEncodedComponents() {
        WebURL url = WebURL.parse("https://user:p%40ss@example.com:8443/a%2Fb%3Fc%23d?q=1#fragment");
        WebURL key = dropQuery(url);
        assertEquals("https://user:p%40ss@example.com:8443/a%2Fb%3Fc%23d", key.toString());
        assertSame(key, dropQuery(key));
        assertNotEquals(dropQuery(WebURL.parse("https://example.com/a%2Fb?q=1")),
                dropQuery(WebURL.parse("https://example.com/a/b?q=1")));
    }

    /// Ensures query replacement does not append parameters inside a fragment or decode the path.
    @Test
    public void withQueryPreservesPathAndFragment() {
        WebURL url = WebURL.parse("https://example.com/a%2Fb?old=1#section");
        assertEquals(List.of(WebURL.parse("https://example.com/a%2Fb?q=a+b%26c#section")),
                withQuery(List.of(url), Map.of("q", "a b&c")));
        assertEquals(List.of(url), withQuery(List.of(url), Map.of()));
    }

    /// Ensures optional URL parsing rejects absent and relative input and normalizes absolute URLs.
    @Test
    public void optionalWebURLParsing() {
        assertNull(toWebURLOrNull(null));
        assertNull(toWebURLOrNull(" "));
        assertNull(toWebURLOrNull("/relative/path"));
        assertNull(toWebURLOrNull("https://[invalid"));
        assertEquals(WebURL.parse("https://example.com/a%20b"),
                toWebURLOrNull("HTTPS://EXAMPLE.COM:443/a b"));
    }

    @Test
    public void testIsLoopbackAddress() {
        assertTrue(isLoopbackAddress(WebURL.parse("https://127.0.0.1/test")));
        assertTrue(isLoopbackAddress(WebURL.parse("https://127.0.0.1:8080/test")));
        assertTrue(isLoopbackAddress(WebURL.parse("https://localhost/test")));
        assertTrue(isLoopbackAddress(WebURL.parse("https://localhost:8080/test")));
        assertTrue(isLoopbackAddress(WebURL.parse("https://[::1]/test")));
        assertTrue(isLoopbackAddress(WebURL.parse("https://[::1]:8080/test")));

        assertFalse(isLoopbackAddress(WebURL.parse("https://www.example.com/test")));
        assertFalse(isLoopbackAddress(WebURL.parse("https://www.example.com:8080/test")));
    }

    @Test
    public void testEncodeLocation() {
        assertEquals("https://github.com", encodeLocation("https://github.com"));
        assertEquals("https://github.com/HMCL-dev/HMCL/commits?author=Glavo", encodeLocation("https://github.com/HMCL-dev/HMCL/commits?author=Glavo"));
        assertEquals("https://www.example.com/file%20with%20space", encodeLocation("https://www.example.com/file with space"));
        assertEquals("https://www.example.com/file%20with%20space", encodeLocation("https://www.example.com/file%20with%20space"));
        assertEquals("https://www.example.com/%5Bfile%5D", encodeLocation("https://www.example.com/[file]"));
        assertEquals("https://www.example.com/%7Bfile%7D", encodeLocation("https://www.example.com/{file}"));
        assertEquals("https://www.example.com/%E6%B5%8B%E8%AF%95", encodeLocation("https://www.example.com/测试"));
        assertEquals("https://www.example.com/%F0%9F%98%87", encodeLocation("https://www.example.com/\uD83D\uDE07"));
        assertEquals("https://www.example.com/test?a=10+20", encodeLocation("https://www.example.com/test?a=10 20"));
        assertEquals("https://www.example.com/test?a=10+20&b=[30]&c={40}", encodeLocation("https://www.example.com/test?a=10 20&b=[30]&c={40}"));
        assertEquals("https://www.example.com/%E6%B5%8B%E8%AF%95?a=10+20", encodeLocation("https://www.example.com/测试?a=10 20"));

        // Invalid surrogate pair
        assertEquals("https://www.example.com/%EF%BF%BD", encodeLocation("https://www.example.com/\uD83D"));
        assertEquals("https://www.example.com/%EF%BF%BD", encodeLocation("https://www.example.com/\uDE07"));
        assertEquals("https://www.example.com/%EF%BF%BDtest", encodeLocation("https://www.example.com/\uD83Dtest"));
        assertEquals("https://www.example.com/%EF%BF%BDtest", encodeLocation("https://www.example.com/\uDE07test"));
    }

    /// Escaped quotes and separators belong to the value, and each escape is decoded once.
    @Test
    void quotedHeaderParameters() {
        assertEquals(List.of(pair("hint", "a\";b\\c"), pair("next", "ok")),
                parseHeaderParameters("hint=\"a\\\";b\\\\c\"; next=ok", ';'));
    }

    /// Only a single, complete quoted string can be unquoted.
    @ParameterizedTest
    @ValueSource(strings = {"\"bar\\\"", "\"a\" \"b\"", "\"trailing\\", "\"a\"tail"})
    void preservesMalformedHeaderValues(String value) {
        assertEquals(List.of(pair("hint", value)), parseHeaderParameters("hint=" + value, ';'));
    }

    /// Only an actual charset parameter can select the decoder.
    @Test
    public void testGetEncodingFromUrl() {
        assertEquals(UTF_8, getCharsetFromContentType(null));
        assertEquals(UTF_8, getCharsetFromContentType(""));
        assertEquals(UTF_8, getCharsetFromContentType("text/html"));
        assertEquals(UTF_8, getCharsetFromContentType("text/html; charset=utf-8"));
        assertEquals(US_ASCII, getCharsetFromContentType("text/html; charset=ascii"));
        assertEquals(US_ASCII, getCharsetFromContentType("text/plain; hint=\"a\\\"; charset=UTF-8; b\"; Charset = \"ascii\""));
        assertEquals(UTF_8, getCharsetFromContentType("text/plain; x-charset=ascii"));
        assertEquals(ISO_8859_1, getCharsetFromContentType("text/plain; charset=\"ISO\\-8859\\-1\""));
        assertEquals(US_ASCII, getCharsetFromContentType("text/plain; charset=' ascii '"));
        assertEquals(US_ASCII, getCharsetFromContentType("text/plain; charset=; charset=\"\"; charset=ascii"));
    }

    /// Empty list elements do not count as content codings, even across fields.
    @Test
    public void testContentEncodingHeaders() throws IOException {
        var identity = HttpHeaders.of(Map.of("Content-Encoding", List.of("Identity")), (k, v) -> true);
        var empty = HttpHeaders.of(Map.of("Content-Encoding", List.of("", " ,\t,")), (k, v) -> true);
        var gzip = HttpHeaders.of(Map.of("Content-Encoding", List.of("", ",\tGZip , ")), (k, v) -> true);
        var repeated = HttpHeaders.of(Map.of("Content-Encoding", List.of("identity", "gzip")), (k, v) -> true);
        assertEquals(ContentEncoding.IDENTITY, ContentEncoding.fromHeaders(identity));
        assertEquals(ContentEncoding.IDENTITY, ContentEncoding.fromHeaders(empty));
        assertEquals(ContentEncoding.GZIP, ContentEncoding.fromHeaders(gzip));
        assertThrows(IOException.class, () -> ContentEncoding.fromHeaders(repeated));
    }

    /// A second coding is unsupported even when it repeats the first.
    @ParameterizedTest
    @ValueSource(strings = {"br", "gzip, gzip", "identity, , gzip"})
    void rejectsUnsupportedContentEncodings(String value) {
        var headers = HttpHeaders.of(Map.of("Content-Encoding", List.of(value)), (k, v) -> true);
        assertThrows(IOException.class, () -> ContentEncoding.fromHeaders(headers));
    }

    /// Creates a connection with explicit fields and a gzip fallback for the single-value accessor.
    private static URLConnection connection(@Unmodifiable Map<String, @Unmodifiable List<String>> fields)
            throws MalformedURLException {
        return new URLConnection(URI.create("file:/test").toURL()) {
            /// No I/O is needed to read these fields.
            @Override
            public void connect() {
            }

            /// Returns the supplied fields with their original capitalization.
            @Override
            public @Unmodifiable Map<String, @Unmodifiable List<String>> getHeaderFields() {
                return fields;
            }

            /// Supplies a coding independently of the header map.
            @Override
            public String getContentEncoding() {
                return "gzip";
            }
        };
    }

    /// The connection accessor is a fallback only when no Content-Encoding field is available.
    @Test
    void connectionContentEncoding() throws IOException {
        assertEquals(ContentEncoding.GZIP, ContentEncoding.fromConnection(connection(Map.of())));
        assertEquals(ContentEncoding.IDENTITY, ContentEncoding.fromConnection(
                connection(Map.of("Content-Encoding", List.of(" , Identity, ")))));
        var repeated = connection(Map.of("Content-Encoding", List.of("gzip"), "content-encoding", List.of("identity")));
        assertThrows(IOException.class, () -> ContentEncoding.fromConnection(repeated));
    }
}
