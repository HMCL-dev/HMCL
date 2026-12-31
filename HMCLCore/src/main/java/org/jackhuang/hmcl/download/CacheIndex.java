// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download;

import com.google.gson.JsonIOException;
import com.google.gson.JsonParseException;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.MalformedJsonException;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.BufferedWriter;
import java.io.EOFException;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.UUID;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// A JSON index published by atomic replacement under the cache directory lock.
@NotNullByDefault
abstract class CacheIndex {
    /// Persistent snapshot for this index.
    final Path file;
    /// Whether a lookup has already checked the directory, including an initial miss.
    volatile boolean loaded;
    /// Last successfully read or written snapshot, or `null` for a missing file.
    private @Nullable Version version;

    /// Selects the file without opening it.
    CacheIndex(Path file) {
        this.file = file;
    }

    /// Fast path for file systems with stable file keys. On Windows the revision
    /// must be read under the lock so an open handle cannot block a replacement.
    final boolean needsRefresh() throws IOException {
        if (version == null)
            return Files.isRegularFile(file);
        return version.fileKey == null || !version.equals(readVersion());
    }

    /// Corrupt JSON or UTF-8 can be rebuilt on the next write, but cannot establish which files are unused.
    /// File system errors propagate so a writer never replaces an index it could not read.
    final boolean reload() throws IOException {
        try {
            @Nullable Version current = readVersion();
            if (!Objects.equals(version, current)) {
                read(current == null ? "" : Files.readString(file));
                version = current;
            }
            loaded = true;
            return true;
        } catch (JsonParseException | CharacterCodingException e) {
            invalidate();
            LOG.warning("Rebuilding invalid cache index " + file, e);
            return false;
        }
    }

    /// Discards stale entries so the next lookup reads the directory again.
    final void invalidate() {
        read("");
        version = null;
        loaded = false;
    }

    /// Replaces the in-memory entries from a complete document, empty if deleted.
    abstract void read(String json);

    /// Publishes the entries with an explicit leading revision for file systems without file keys.
    final void write(String name, Collection<?> entries) throws IOException {
        var document = new LinkedHashMap<String, Object>();
        document.put("revision", UUID.randomUUID().toString());
        document.put(name, entries);
        FileUtils.replaceFile(file, temp -> {
            try (FileChannel output = FileChannel.open(temp, StandardOpenOption.WRITE);
                 var writer = new BufferedWriter(Channels.newWriter(output, UTF_8))) {
                JsonUtils.GSON.toJson(document, writer);
                writer.flush();
                output.force(true);
            } catch (JsonIOException e) {
                if (e.getCause() instanceof IOException io)
                    throw io;
                throw e;
            }
        });
        version = readVersion();
        loaded = true;
    }

    /// Identifies a replacement even when size and timestamp are unchanged.
    @NotNullByDefault
    private record Version(@Nullable Object fileKey, long size, FileTime modified, @Nullable String revision) {
    }

    /// Distinguishes a missing index from an unreadable one.
    private @Nullable Version readVersion() throws IOException {
        try {
            var attrs = Files.readAttributes(file, BasicFileAttributes.class);
            return new Version(attrs.fileKey(), attrs.size(), attrs.lastModifiedTime(),
                    attrs.fileKey() == null ? readRevision() : null);
        } catch (NoSuchFileException e) {
            return null;
        }
    }

    /// Reads just the first member. Legacy indexes have no revision.
    private @Nullable String readRevision() throws IOException {
        try (var reader = new JsonReader(Files.newBufferedReader(file))) {
            if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                reader.beginObject();
                if (reader.hasNext() && reader.nextName().equals("revision") && reader.peek() == JsonToken.STRING)
                    return reader.nextString();
            }
        } catch (EOFException | MalformedJsonException ignored) {
            // Leave invalid input to the normal index reader.
        }
        return null;
    }
}
