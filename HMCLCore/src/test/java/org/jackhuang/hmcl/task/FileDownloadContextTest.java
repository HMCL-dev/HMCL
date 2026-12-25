// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.jackhuang.hmcl.download.DownloadCandidates;
import org.jackhuang.hmcl.util.CacheRepository;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.io.ChecksumMismatchException;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/// Exercises the transition from a sequential prefix to out-of-order file writes.
@NotNullByDefault
class FileDownloadContextTest {
    /// Supplies a prefix, then writes the suffix before filling the gap from the same buffer.
    private static void writeRanges(FileDownloadContext<?> context) throws IOException {
        byte[] bytes = "_abefcd".getBytes(StandardCharsets.US_ASCII);
        context.write(bytes, 1, 2);
        context.beginSplit();
        context.writeAt(4, bytes, 3, 2);
        context.writeAt(2, bytes, 5, 2);
    }

    /// Only the checksum of the assembled file in byte order permits installation.
    @Test
    void verifyAssembledFile(@TempDir Path directory) throws IOException {
        Path destination = directory.resolve("artifact");
        String hash = DigestUtils.digestToString("SHA-512", "abcdef".getBytes(StandardCharsets.US_ASCII));
        var task = new FileDownloadTask("https://example.org/", destination,
                new FileDownloadTask.IntegrityCheck("SHA-512", hash));
        try (var context = (FileDownloadContext<?>) task.getContext(null, false, null)) {
            assertTrue(context.hasExpectedChecksum());
            writeRanges(context);
            assertFalse(Files.exists(destination));
            context.finish();
        }
        assertEquals("abcdef", Files.readString(destination));
    }

    /// A matching prefix digest cannot publish the full file or replace an existing destination.
    @Test
    void rejectPrefixDigest(@TempDir Path directory) throws IOException {
        Path destination = Files.writeString(directory.resolve("artifact"), "previous");
        String hash = DigestUtils.digestToString("SHA-512", "ab".getBytes(StandardCharsets.US_ASCII));
        var task = new FileDownloadTask("https://example.org/", destination,
                new FileDownloadTask.IntegrityCheck("SHA-512", hash));
        Path temp;
        try (var context = (FileDownloadContext<?>) task.getContext(null, false, null)) {
            temp = context.temp;
            writeRanges(context);
            assertThrows(ChecksumMismatchException.class, context::finish);
        }
        assertFalse(Files.exists(temp));
        assertEquals("previous", Files.readString(destination));
    }

    /// Cache publication retains the verified copy when the temporary file is deleted.
    @Test
    void cacheAssembledFile(@TempDir Path directory) throws IOException {
        var repository = new CacheRepository();
        repository.changeDirectory(directory);
        String hash = DigestUtils.digestToString(CacheRepository.SHA1, "abcdef".getBytes(StandardCharsets.US_ASCII));
        var task = new CacheFileTask(DownloadCandidates.of("https://example.org/"), hash);
        task.setCacheRepository(repository);
        Path temp;
        Path cached;
        try (var context = (FileDownloadContext<?>) task.getContext(null, false, null)) {
            temp = context.temp;
            assertTrue(context.hasExpectedChecksum());
            writeRanges(context);
            cached = assertInstanceOf(Path.class, context.finish());
        }
        assertFalse(Files.exists(temp));
        assertEquals("abcdef", Files.readString(cached));
    }

    /// A hash from the response cannot authorize splitting without an independent validator.
    @Test
    void responseHashIsNotAnExpectedChecksum(@TempDir Path directory) throws IOException {
        var task = new FileDownloadTask("https://example.org/", directory.resolve("artifact"));
        try (var context = (FileDownloadContext<?>) task.getContext(null, false, "0".repeat(40))) {
            assertFalse(context.hasExpectedChecksum());
        }
    }
}
