// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util;

import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/// Computes message digests of byte arrays, files and streams.
///
/// @author huangyuhui
public final class DigestUtils {

    /// Prevents instantiation.
    private DigestUtils() {
    }

    /// Scratch storage shared by sequential digest operations on the same thread.
    private static final ThreadLocal<byte[]> BUFFER = ThreadLocal.withInitial(() -> new byte[8192]);

    /// Returns whether `digest` consists of exactly 40 hexadecimal digits.
    public static boolean isSha1Digest(@Nullable String digest) {
        if (digest == null || digest.length() != 40) return false;

        for (int i = 0; i < digest.length(); i++) {
            char ch = digest.charAt(i);
            if ((ch < '0' || ch > '9') && (ch < 'a' || ch > 'f') && (ch < 'A' || ch > 'F')) {
                return false;
            }
        }

        return true;
    }

    /// Returns whether `digest` is a 512-bit hexadecimal SHA-512 digest (128 hex digits).
    ///
    /// @param digest the digest string to check, or `null`
    /// @return `true` when `digest` is a valid SHA-512 hex digest
    public static boolean isSha512Digest(@Nullable String digest) {
        if (digest == null || digest.length() != 128) return false;

        for (int i = 0; i < digest.length(); i++) {
            char ch = digest.charAt(i);
            if ((ch < '0' || ch > '9') && (ch < 'a' || ch > 'f') && (ch < 'A' || ch > 'F')) {
                return false;
            }
        }

        return true;
    }

    /// Creates a digest for the named algorithm.
    ///
    /// @throws IllegalArgumentException if the algorithm is unavailable
    public static MessageDigest getDigest(String algorithm) {
        try {
            return MessageDigest.getInstance(algorithm);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalArgumentException(e);
        }
    }

    /// Returns the digest of the entire byte array using [#getDigest].
    public static byte[] digest(String algorithm, byte[] data) {
        return getDigest(algorithm).digest(data);
    }

    /// Returns the digest of the file using [#getDigest].
    ///
    /// @throws IOException if the file cannot be read or closed
    public static byte[] digest(String algorithm, Path path) throws IOException {
        try (InputStream is = Files.newInputStream(path)) {
            return digest(algorithm, is);
        }
    }

    /// Returns the digest of the remaining bytes using [#getDigest], leaving the stream open.
    ///
    /// @throws IOException if reading fails
    public static byte[] digest(String algorithm, InputStream data) throws IOException {
        return digest(getDigest(algorithm), data);
    }

    /// Appends the remaining bytes to `digest`, then returns its result and resets it.
    /// The stream remains open.
    ///
    /// @throws IOException if reading fails, leaving the digest partially updated
    public static byte[] digest(MessageDigest digest, InputStream data) throws IOException {
        return updateDigest(digest, data).digest();
    }

    /// Returns the lowercase hexadecimal form of [#digest(String, byte[])].
    public static String digestToString(String algorithm, byte[] data) {
        return HexFormat.of().formatHex(digest(algorithm, data));
    }

    /// Returns the lowercase hexadecimal form of [#digest(String, Path)].
    ///
    /// @throws IOException if the file cannot be read or closed
    public static String digestToString(String algorithm, Path path) throws IOException {
        return HexFormat.of().formatHex(digest(algorithm, path));
    }

    /// Reads a file in order and returns its lowercase hexadecimal digest.
    /// Calls `checkCancellation` before opening the file, before each read and after closing the input.
    ///
    /// @throws java.util.concurrent.CancellationException if the check signals cancellation
    /// @throws IllegalArgumentException if the digest algorithm is unavailable
    /// @throws IOException if the file cannot be read or closed
    public static String digestToString(String algorithm, Path path, Runnable checkCancellation) throws IOException {
        MessageDigest digest = getDigest(algorithm);
        checkCancellation.run();
        try (var input = Files.newInputStream(path)) {
            updateDigest(digest, input, checkCancellation);
        }
        checkCancellation.run();
        return HexFormat.of().formatHex(digest.digest());
    }

    /// Returns the lowercase hexadecimal form of [#digest(String, InputStream)], leaving the stream open.
    ///
    /// @throws IOException if reading fails
    public static String digestToString(String algorithm, InputStream data) throws IOException {
        return HexFormat.of().formatHex(digest(algorithm, data));
    }

    /// Reads to EOF without closing the stream, returning the updated digest.
    /// Bytes read before an I/O failure remain incorporated in the digest.
    public static MessageDigest updateDigest(MessageDigest digest, InputStream data) throws IOException {
        return updateDigest(digest, data, () -> {});
    }

    /// Checks for cancellation before each read without closing or resetting the input.
    private static MessageDigest updateDigest(MessageDigest digest, InputStream data, Runnable checkCancellation)
            throws IOException {
        byte[] buffer = BUFFER.get();
        while (true) {
            checkCancellation.run();
            int read = data.read(buffer, 0, buffer.length);
            if (read < 0)
                return digest;
            digest.update(buffer, 0, read);
        }
    }

}
