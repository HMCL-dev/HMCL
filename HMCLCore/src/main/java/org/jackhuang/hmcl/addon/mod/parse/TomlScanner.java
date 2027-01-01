// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.parse;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/// A forward-only scanner for the TOML that `mods.toml` files actually use.
///
/// Real mod metadata is often sloppy: unquoted keys, stray characters and values the TOML
/// specification rejects. A strict parser discards the whole file then, losing a mod that the game
/// loads without complaint. This scanner instead keeps what it can read and skips the rest, and it
/// never builds a syntax tree, so reading a file costs a few small maps rather than a full document.
///
/// Only the shapes `mods.toml` uses are supported: table and array-of-table headers, string,
/// literal, multi-line string, boolean, number and array values. Nested arrays and inline tables
/// are kept as their raw text.
@NotNullByDefault
final class TomlScanner {
    /// The key under which an array element records the last segment of its header path.
    ///
    /// `[[dependencies.examplemod]]` stores `examplemod` this way, because that segment names the mod
    /// the dependencies belong to rather than an attribute of it.
    static final String OWNER = "@owner";

    /// The text being scanned.
    private final byte[] text;
    /// The offset of the next byte to read.
    private int position;

    private TomlScanner(byte[] text) {
        this.text = text;
    }

    /// Scans the given UTF-8 document.
    static Document parse(byte[] content) {
        return new TomlScanner(content).read();
    }

    /// The scalars and tables of one document.
    static final class Document {
        /// The keys declared before the first header.
        private final Map<String, Object> root = new LinkedHashMap<>(4);
        /// The tables declared by a `[table]` header that is not a list of mods or dependencies.
        private final Map<String, Map<String, Object>> tables = new LinkedHashMap<>(0);
        /// The elements of each array-of-tables, keyed by the first segment of its header path.
        private final Map<String, List<Map<String, Object>>> arrays = new LinkedHashMap<>(2);

        /// Returns the scalar declared at the given path, or `null`.
        @Nullable Object value(String tablePath, String key) {
            if (tablePath.isEmpty())
                return root.get(key);

            Map<String, Object> table = tables.get(tablePath);
            return table != null ? table.get(key) : null;
        }

        /// Returns the elements of the array-of-tables declared at the given path, or an empty list.
        List<Map<String, Object>> array(String path) {
            List<Map<String, Object>> elements = arrays.get(path);
            return elements != null ? elements : List.of();
        }

        /// Adds one element to the array-of-tables at the given path.
        private void add(String path, Map<String, Object> element) {
            arrays.computeIfAbsent(path, key -> new ArrayList<>(2)).add(element);
        }
    }

    /// Reads the document.
    private Document read() {
        Document document = new Document();
        Map<String, Object> target = document.root;

        while (true) {
            skipBlank();
            if (position >= text.length)
                return document;

            if (text[position] == '[') {
                target = readHeader(document);
            } else {
                readPair(document, target);
            }
        }
    }

    /// Reads a `[table]` or `[[array.of.tables]]` header, returning the map its keys belong to.
    private Map<String, Object> readHeader(Document document) {
        position++;
        boolean array = position < text.length && text[position] == '[';
        if (array)
            position++;

        int start = position;
        while (position < text.length && text[position] != ']' && text[position] != '\n')
            position++;
        String path = decode(start, position).trim();

        for (int i = 0; i < 2 && position < text.length && text[position] == ']'; i++)
            position++;
        skipLine();

        // Both `[[mods]]` and `[mods]` declare mods, and both `[[dependencies.x]]` and
        // `[dependencies.x]` declare dependencies of x, so either spelling becomes an array element.
        String name = firstSegment(path);
        if (array || name.equals("mods") || name.equals("dependencies")) {
            Map<String, Object> element = new LinkedHashMap<>(6);
            if (name.equals("dependencies")) {
                String owner = lastSegment(path);
                if (owner != null)
                    element.put(OWNER, owner);
            }
            document.add(name, element);
            return element;
        }

        return document.tables.computeIfAbsent(path, key -> new LinkedHashMap<>(4));
    }

    /// Reads one `key = value` pair into the given table, skipping lines it cannot make sense of.
    private void readPair(Document document, Map<String, Object> target) {
        int start = position;
        int equals = start;
        while (equals < text.length && text[equals] != '=' && text[equals] != '\n')
            equals++;

        if (equals >= text.length || text[equals] != '=') {
            skipLine();
            return;
        }

        String key = decodeKey(start, equals);
        position = equals + 1;

        Object value = readValue();
        if (key != null && !key.isEmpty())
            register(document, target, key, value);

        skipLine();
    }

    /// Stores one value, turning the inline spellings of `mods` and `dependencies` into arrays.
    private static void register(Document document, Map<String, Object> target, String key,
                                 @Nullable Object value) {
        if (target == document.root) {
            // `mods = [{ ... }]` declares the same thing as `[[mods]]`.
            if ("mods".equals(key) && value instanceof List<?> list) {
                addElements(document, "mods", list, null);
                return;
            }

            // `dependencies = { id = [{ ... }] }` declares what `[[dependencies.id]]` does.
            if ("dependencies".equals(key)) {
                if (value instanceof Map<?, ?> inline) {
                    for (Map.Entry<?, ?> entry : inline.entrySet()) {
                        if (entry.getValue() instanceof List<?> list)
                            addElements(document, "dependencies", list, String.valueOf(entry.getKey()));
                    }
                    return;
                }
                if (value instanceof List<?> list) {
                    addElements(document, "dependencies", list, null);
                    return;
                }
            }
        }

        target.put(key, value);
    }

    /// Adds the table elements of a list to the array-of-tables at the given path.
    private static void addElements(Document document, String path, List<?> list, @Nullable String owner) {
        for (Object element : list) {
            if (!(element instanceof Map<?, ?> source))
                continue;

            Map<String, Object> table = new LinkedHashMap<>(source.size() + 1);
            for (Map.Entry<?, ?> entry : source.entrySet()) {
                table.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            if (owner != null)
                table.put(OWNER, owner);

            document.add(path, table);
        }
    }

    /// Reads one value, returning its text for scalars, a list for arrays and a table for `{ ... }`.
    private @Nullable Object readValue() {
        skipSpaces();
        if (position >= text.length)
            return null;

        byte first = text[position];
        if (first == '"' || first == '\'')
            return readString();
        if (first == '[')
            return readArray();
        if (first == '{')
            return readInlineTable();

        int start = position;
        while (position < text.length) {
            byte current = text[position];
            if (current == '\n' || current == '#' || current == ',' || current == ']' || current == '}')
                break;
            position++;
        }

        String raw = decode(start, position).trim();
        if ("true".equals(raw))
            return Boolean.TRUE;
        if ("false".equals(raw))
            return Boolean.FALSE;
        return raw;
    }

    /// Reads a `{ key = value, ... }` inline table.
    private Map<String, Object> readInlineTable() {
        position++;
        Map<String, Object> table = new LinkedHashMap<>(6);

        while (position < text.length) {
            skipSpaces();
            if (position >= text.length)
                break;

            byte current = text[position];
            if (current == '}') {
                position++;
                break;
            }
            if (current == ',') {
                position++;
                continue;
            }

            int keyStart = position;
            int equals = keyStart;
            while (equals < text.length && text[equals] != '=' && text[equals] != '}' && text[equals] != '\n')
                equals++;

            if (equals >= text.length || text[equals] != '=') {
                // Not a key/value pair: step over the byte so the loop always advances.
                position = Math.max(position + 1, equals);
                continue;
            }

            String key = decodeKey(keyStart, equals);
            position = equals + 1;

            Object value = readValue();
            if (key != null && !key.isEmpty())
                table.put(key, value);

            skipSpaces();
            if (position < text.length && text[position] == ',')
                position++;
        }

        return table;
    }

    /// Reads a basic, literal or multi-line string.
    private String readString() {
        byte quote = text[position];
        boolean multiline = position + 2 < text.length
                && text[position + 1] == quote && text[position + 2] == quote;

        if (multiline) {
            position += 3;
            int start = position;
            while (position + 2 < text.length
                    && !(text[position] == quote && text[position + 1] == quote && text[position + 2] == quote))
                position++;

            String value = decode(start, position);
            position = Math.min(text.length, position + 3);
            // The line break after the opening delimiter is not part of the value.
            return value.strip();
        }

        position++;
        int start = position;
        StringBuilder escaped = null;

        while (position < text.length) {
            byte current = text[position];

            if (current == quote) {
                String value = apply(escaped, start, position);
                position++;
                return value;
            }

            if (current == '\n')
                break;

            if (current == '\\' && quote == '"') {
                if (escaped == null)
                    escaped = new StringBuilder(64);
                escaped.append(decode(start, position));
                position++;

                if (position >= text.length)
                    break;

                byte escape = text[position++];
                switch (escape) {
                    case 'n' -> escaped.append('\n');
                    case 't' -> escaped.append('\t');
                    case 'r' -> escaped.append('\r');
                    case 'b' -> escaped.append('\b');
                    case 'f' -> escaped.append('\f');
                    case 'e' -> escaped.append((char) 27);
                    case '"' -> escaped.append('"');
                    case '\\' -> escaped.append('\\');
                    case 'u' -> appendCodePoint(escaped, 4);
                    case 'U' -> appendCodePoint(escaped, 8);
                    default -> escaped.append((char) escape);
                }
                start = position;
                continue;
            }

            position++;
        }

        return apply(escaped, start, position);
    }

    /// Reads a `[a, b]` array into its elements.
    private List<Object> readArray() {
        position++;
        List<Object> values = new ArrayList<>(2);

        while (position < text.length) {
            skipSpaces();
            if (position >= text.length)
                break;

            byte current = text[position];
            if (current == ']') {
                position++;
                break;
            }
            if (current == ',') {
                position++;
                continue;
            }

            Object value = readValue();
            if (value != null) {
                if (value instanceof String text && text.isEmpty()) {
                    // An empty element adds nothing.
                } else {
                    values.add(value);
                }
            }

            skipSpaces();
            if (position < text.length && text[position] == ',')
                position++;
        }

        return values;
    }

    /// Appends the remaining segment and returns the whole string.
    private String apply(@Nullable StringBuilder escaped, int start, int end) {
        String segment = decode(start, end);
        return escaped == null ? segment : escaped.append(segment).toString();
    }

    /// Appends the code point of a unicode escape.
    private void appendCodePoint(StringBuilder builder, int digits) {
        if (position + digits > text.length) {
            position = text.length;
            return;
        }

        int value = 0;
        for (int i = 0; i < digits; i++) {
            int digit = Character.digit(text[position + i], 16);
            if (digit < 0) {
                builder.append('?');
                position += digits;
                return;
            }
            value = value * 16 + digit;
        }
        position += digits;

        if (Character.isValidCodePoint(value))
            builder.appendCodePoint(value);
    }

    /// Decodes a key, dropping the quotes and surrounding blanks.
    private @Nullable String decodeKey(int start, int end) {
        String key = decode(start, end).trim();
        if (key.isEmpty())
            return null;

        char first = key.charAt(0);
        if (key.length() >= 2 && (first == '"' || first == '\'') && key.charAt(key.length() - 1) == first)
            return key.substring(1, key.length() - 1);

        return key;
    }

    /// Returns the first segment of a dotted header path.
    private static String firstSegment(String path) {
        int dot = path.indexOf('.');
        String segment = dot < 0 ? path : path.substring(0, dot);
        return unquote(segment);
    }

    /// Returns the last segment of a dotted header path, or `null` when there is none.
    private static @Nullable String lastSegment(String path) {
        int dot = path.indexOf('.');
        if (dot < 0)
            return null;

        // The remainder is the mod id, which may itself contain dots, so it is kept whole.
        return unquote(path.substring(dot + 1));
    }

    /// Drops the quotes of a header path segment.
    private static String unquote(String segment) {
        String trimmed = segment.trim();
        if (trimmed.length() >= 2) {
            char first = trimmed.charAt(0);
            if ((first == '"' || first == '\'') && trimmed.charAt(trimmed.length() - 1) == first)
                return trimmed.substring(1, trimmed.length() - 1);
        }
        return trimmed;
    }

    /// Snaps the position to the start of the next line.
    private void skipLine() {
        while (position < text.length && text[position] != '\n')
            position++;
        if (position < text.length)
            position++;
    }

    /// Skips blanks, line breaks and comments.
    private void skipBlank() {
        while (position < text.length) {
            byte current = text[position];
            if (current == '\n' || current == '\r' || current == ' ' || current == '\t') {
                position++;
            } else if (current == '#') {
                skipLine();
            } else {
                return;
            }
        }
    }

    /// Skips blanks within a line.
    private void skipSpaces() {
        while (position < text.length) {
            byte current = text[position];
            if (current != ' ' && current != '\t' && current != '\r' && current != '\n')
                return;
            position++;
        }
    }

    /// Decodes a byte range as UTF-8.
    private String decode(int start, int end) {
        return new String(text, start, end - start, StandardCharsets.UTF_8);
    }
}
