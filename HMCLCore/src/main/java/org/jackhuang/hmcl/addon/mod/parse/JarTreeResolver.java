// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.parse;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.Manifest;
import java.util.zip.ZipException;

/// Walks a mod file and the jars embedded in it, depth first.
///
/// Only an unreadable root file throws. Everything else becomes a [JarProblem] on the affected
/// node, so one broken jar never hides the rest of the tree.
@NotNullByDefault
final class JarTreeResolver {
    /// The manifest entry path.
    private static final String MANIFEST_PATH = "META-INF/MANIFEST.MF";
    /// How many decompressed bytes of embedded jars may be held at once while walking one tree.
    ///
    /// Only the jars on the current path stay in memory, so this bounds the memory a chain of
    /// nested jars can take, not the total size of a tree.
    private static final long MAX_RETAINED_NESTED_BYTES = 512L * 1024 * 1024;
    /// The configured limits and readers.
    private final JarParserOptions options;

    JarTreeResolver(JarParserOptions options) {
        this.options = options;
    }

    /// Reads a mod file and everything embedded in it.
    ///
    /// @throws IOException if the file cannot be opened or read
    JarNode resolve(Path file) throws IOException {
        long size = Files.size(file);
        try (JarArchive archive = ZipJarArchive.open(file)) {
            return resolveJar(archive, file.toString(), size, Set.of(), null, 0, new Retention());
        }
    }

    /// Reads one jar that is already open.
    private JarNode resolveJar(JarArchive archive,
                               String path,
                               long size,
                               Set<JiJSource> sources,
                               @Nullable MavenArtifact artifact,
                               int depth,
                               Retention retention) {
        List<JarProblem> problems = new ArrayList<>(0);
        Map<String, byte[]> contents = new HashMap<>(4);

        JarMetadataCollector collector = new JarMetadataCollector(readJarVersion(archive, contents, problems));
        for (IJarMetadataReader reader : options.getReaders()) {
            byte[] content = readEntry(archive, reader.entryPath(), options.getMaxMetadataSize(), contents, problems);
            if (content == null)
                continue;

            try {
                reader.read(content, collector);
            } catch (Exception e) {
                problems.add(new JarProblem(JarProblemKind.MALFORMED_METADATA, reader.entryPath(), message(e)));
            }
        }

        List<JarNode> children = options.isScanNestedJars()
                ? resolveNestedJars(archive, collector, depth, problems, retention)
                : List.of();

        return new JarNode(path, size, sources, artifact, collector.getMods(), children, problems);
    }

    /// Reads every jar the metadata of this jar declares, plus the undeclared ones when configured.
    private List<JarNode> resolveNestedJars(JarArchive archive,
                                            JarMetadataCollector collector,
                                            int depth,
                                            List<JarProblem> problems,
                                            Retention retention) {
        List<JarNode> children = new ArrayList<>();
        Set<String> declared = new HashSet<>();

        for (JarMetadataCollector.NestedJar nested : collector.getNestedJars()) {
            declared.add(nested.path());
            children.add(resolveNested(archive, nested.path(), nested.sources(), nested.artifact(), depth, problems,
                    retention));
        }

        if (options.isIncludeUndeclaredJars()) {
            for (String name : archive.entryNames()) {
                if (name.endsWith(".jar") && !declared.contains(name))
                    children.add(resolveNested(archive, name, Set.of(), null, depth, problems, retention));
            }
        }

        return children;
    }

    /// Reads one jar embedded in the given archive.
    private JarNode resolveNested(JarArchive parent,
                                  String entryPath,
                                  Set<JiJSource> sources,
                                  @Nullable MavenArtifact artifact,
                                  int parentDepth,
                                  List<JarProblem> problems,
                                  Retention retention) {
        if (!parent.hasEntry(entryPath)) {
            problems.add(new JarProblem(JarProblemKind.MISSING_ENTRY, entryPath, "The declared embedded jar is missing"));
            return new JarNode(entryPath, -1, sources, artifact, List.of(), List.of(), List.of());
        }

        long size = parent.entrySize(entryPath);

        // Deeper jars are listed, but neither opened nor inflated.
        if (parentDepth + 1 > options.getMaxDepth())
            return new JarNode(entryPath, size, sources, artifact, List.of(), List.of(), List.of());

        if (size > options.getMaxNestedJarSize()) {
            problems.add(new JarProblem(JarProblemKind.TOO_LARGE, entryPath,
                    "The embedded jar is larger than " + options.getMaxNestedJarSize() + " bytes"));
            return new JarNode(entryPath, size, sources, artifact, List.of(), List.of(), List.of());
        }

        // The jars on the current path stay in memory, so a deep chain is bounded as a whole.
        if (size > 0 && retention.bytes + size > MAX_RETAINED_NESTED_BYTES) {
            problems.add(new JarProblem(JarProblemKind.TOO_LARGE, entryPath,
                    "The jars embedded along this path exceed " + MAX_RETAINED_NESTED_BYTES + " bytes"));
            return new JarNode(entryPath, size, sources, artifact, List.of(), List.of(), List.of());
        }

        // The jars on the current path stay in memory, so a deep chain is bounded as a whole.
        if (size > 0 && retention.bytes + size > MAX_RETAINED_NESTED_BYTES) {
            problems.add(new JarProblem(JarProblemKind.TOO_LARGE, entryPath,
                    "The jars embedded along this path exceed " + MAX_RETAINED_NESTED_BYTES + " bytes"));
            return new JarNode(entryPath, size, sources, artifact, List.of(), List.of(), List.of());
        }

        byte[] content;
        try (InputStream input = parent.openEntry(entryPath)) {
            if (input == null) {
                problems.add(new JarProblem(JarProblemKind.MISSING_ENTRY, entryPath, "The declared embedded jar is missing"));
                return new JarNode(entryPath, size, sources, artifact, List.of(), List.of(), List.of());
            }

            content = readAllBytes(input, options.getMaxNestedJarSize(), size);
        } catch (IOException e) {
            JarProblem problem = new JarProblem(JarProblemKind.IO_ERROR, entryPath, message(e));
            problems.add(problem);
            return new JarNode(entryPath, size, sources, artifact, List.of(), List.of(), List.of(problem));
        }

        if (content == null) {
            problems.add(new JarProblem(JarProblemKind.TOO_LARGE, entryPath,
                    "The embedded jar is larger than " + options.getMaxNestedJarSize() + " bytes"));
            return new JarNode(entryPath, size, sources, artifact, List.of(), List.of(), List.of());
        }

        // The zip reader tolerates non-archive input, so reject obvious garbage before walking it.
        if (!looksLikeZip(content)) {
            JarProblem problem = new JarProblem(JarProblemKind.CORRUPT, entryPath, "The embedded jar is not a zip archive");
            problems.add(problem);
            return new JarNode(entryPath, size, sources, artifact, List.of(), List.of(), List.of(problem));
        }

        retention.bytes += content.length;
        try (JarArchive nested = ZipJarArchive.open(content)) {
            return resolveJar(nested, entryPath, size >= 0 ? size : content.length, sources, artifact, parentDepth + 1,
                    retention);
        } catch (IOException e) {
            JarProblem problem = new JarProblem(JarProblemKind.CORRUPT, entryPath, message(e));
            return new JarNode(entryPath, size, sources, artifact, List.of(), List.of(), List.of(problem));
        } finally {
            retention.bytes -= content.length;
        }
    }

    /// How many decompressed bytes of embedded jars the current path holds.
    private static final class Retention {
        /// The summed length of the embedded jars on the path being walked.
        private long bytes;
    }

    /// Returns the manifest `Implementation-Version`, or `null` when the jar declares none.
    private @Nullable String readJarVersion(JarArchive archive, Map<String, byte[]> contents, List<JarProblem> problems) {
        byte[] content = readEntry(archive, MANIFEST_PATH, options.getMaxMetadataSize(), contents, problems);
        if (content == null)
            return null;

        try {
            Attributes attributes = new Manifest(new ByteArrayInputStream(content)).getMainAttributes();
            return attributes.getValue(Attributes.Name.IMPLEMENTATION_VERSION);
        } catch (IOException e) {
            problems.add(new JarProblem(JarProblemKind.MALFORMED_METADATA, MANIFEST_PATH, message(e)));
            return null;
        }
    }

    /// Reads one metadata entry, reusing the content already read for this jar.
    private byte @Nullable [] readEntry(JarArchive archive,
                                        String entryPath,
                                        int limit,
                                        Map<String, byte[]> contents,
                                        List<JarProblem> problems) {
        byte[] cached = contents.get(entryPath);
        if (cached != null)
            return cached;

        if (!archive.hasEntry(entryPath))
            return null;

        if (archive.entrySize(entryPath) > limit) {
            problems.add(new JarProblem(JarProblemKind.TOO_LARGE, entryPath, "The entry is larger than " + limit + " bytes"));
            return null;
        }

        try (InputStream input = archive.openEntry(entryPath)) {
            if (input == null)
                return null;

            byte[] content = readAllBytes(input, limit, archive.entrySize(entryPath));
            if (content == null) {
                problems.add(new JarProblem(JarProblemKind.TOO_LARGE, entryPath, "The entry is larger than " + limit + " bytes"));
                return null;
            }

            contents.put(entryPath, content);
            return content;
        } catch (ZipException e) {
            problems.add(new JarProblem(JarProblemKind.CORRUPT, entryPath, message(e)));
            return null;
        } catch (IOException e) {
            problems.add(new JarProblem(JarProblemKind.IO_ERROR, entryPath, message(e)));
            return null;
        }
    }

    /// Reads the stream, returning `null` when it yields more than the limit.
    ///
    /// The zip directory knows the uncompressed size of almost every entry, so the content is
    /// allocated once at its final length instead of being grown by a byte array stream.
    private static byte @Nullable [] readAllBytes(InputStream input, int limit, long knownSize) throws IOException {
        if (knownSize > 0 && knownSize <= limit) {
            byte[] content = new byte[(int) knownSize];
            int total = 0;
            while (total < content.length) {
                int read = input.read(content, total, content.length - total);
                if (read < 0)
                    return total == 0 ? null : Arrays.copyOf(content, total);
                total += read;
            }

            // A size that understates the entry leaves content that cannot be read; the truncated
            // result is returned so the caller reports a malformed entry instead of a silent skip.
            return content;
        }

        ByteArrayOutputStream output = new ByteArrayOutputStream(Math.min(limit, 65536));
        byte[] buffer = new byte[8192];
        int total = 0;
        for (int read; (read = input.read(buffer)) >= 0; ) {
            total += read;
            if (total > limit)
                return null;
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }

    /// Returns whether the bytes start with a zip signature: a local file header or an empty archive.
    private static boolean looksLikeZip(byte[] content) {
        return content.length >= 4 && content[0] == 'P' && content[1] == 'K';
    }

    /// Describes an exception for a [JarProblem] without a stack trace.
    private static String message(Throwable throwable) {
        String message = throwable.getMessage();
        return message != null && !message.isBlank()
                ? throwable.getClass().getSimpleName() + ": " + message
                : throwable.getClass().getSimpleName();
    }
}
