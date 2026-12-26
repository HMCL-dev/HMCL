// SPDX-FileCopyrightText: Copyright (C) 2024 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.java;

import kala.compress.archivers.ArchiveEntry;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.IOUtils;
import org.jackhuang.hmcl.util.tree.ArchiveFileTree;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/// Installs a Java runtime from an archive and builds its file manifest.
///
/// @author Glavo
@NotNullByDefault
public final class JavaInstallTask extends Task<JavaManifest> {

    /// Directory receiving the contents of the runtime archive's top-level directory.
    private final Path targetDir;
    /// Update metadata retained in the manifest, or `null` if unavailable.
    private final @Nullable Map<String, Object> update;
    /// Archive containing the Java runtime.
    private final Path archiveFile;

    /// Manifest entries keyed by paths relative to the installation directory.
    private final Map<String, JavaLocalFiles.Local> files = new LinkedHashMap<>();
    /// Path segments of the entry being copied, relative to the runtime root.
    private final ArrayList<String> nameStack = new ArrayList<>();
    /// Reusable buffer for copying and hashing file contents.
    private final byte[] buffer = new byte[IOUtils.DEFAULT_BUFFER_SIZE];
    /// SHA-1 digest reset before each regular file is copied.
    private final MessageDigest messageDigest = DigestUtils.getDigest("SHA-1");

    /// Creates an installation task with optional update metadata for the resulting manifest.
    public JavaInstallTask(Path targetDir, @Nullable Map<String, Object> update, Path archiveFile) {
        this.targetDir = targetDir;
        this.update = update;
        this.archiveFile = archiveFile;
    }

    /// Installs the archived runtime and returns the manifest of installed files.
    @Override
    public JavaManifest execute(TaskExecutionContext context) throws Exception {
        JavaInfo info;

        try (ArchiveFileTree<?, ?> tree = ArchiveFileTree.open(archiveFile)) {
            info = JavaInfo.fromArchive(tree);
            copyDirContent(tree, targetDir);
        }

        return new JavaManifest(info, update, files);
    }

    /// Copies the contents of the validated archive's single top-level directory.
    private <F, E extends ArchiveEntry> void copyDirContent(ArchiveFileTree<F, E> tree, Path targetDir) throws IOException {
        copyDirContent(tree, tree.getRoot().getSubDirs().values().iterator().next(), targetDir);
    }

    /// Recursively copies entries and records directories, symbolic links, and file hashes.
    private <F, E extends ArchiveEntry> void copyDirContent(ArchiveFileTree<F, E> tree, ArchiveFileTree.Dir<E> dir, Path targetDir) throws IOException {
        Files.createDirectories(targetDir);

        for (Map.Entry<String, E> pair : dir.getFiles().entrySet()) {
            Path path = targetDir.resolve(pair.getKey());
            E entry = pair.getValue();

            nameStack.add(pair.getKey());
            if (tree.isLink(entry)) {
                String linkTarget = tree.getLink(entry);
                files.put(String.join("/", nameStack), new JavaLocalFiles.LocalLink(linkTarget));
                Files.createSymbolicLink(path, Paths.get(linkTarget));
            } else {
                long size = 0L;

                try (InputStream input = tree.getInputStream(entry);
                     OutputStream output = Files.newOutputStream(path, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
                    messageDigest.reset();

                    int c;
                    while ((c = input.read(buffer)) > 0) {
                        size += c;
                        output.write(buffer, 0, c);
                        messageDigest.update(buffer, 0, c);
                    }
                }

                if (tree.isExecutable(entry))
                    FileUtils.setExecutable(path);

                files.put(String.join("/", nameStack), new JavaLocalFiles.LocalFile(HexFormat.of().formatHex(messageDigest.digest()), size));
            }
            nameStack.remove(nameStack.size() - 1);
        }

        for (Map.Entry<String, ArchiveFileTree.Dir<E>> pair : dir.getSubDirs().entrySet()) {
            nameStack.add(pair.getKey());
            files.put(String.join("/", nameStack), new JavaLocalFiles.LocalDirectory());
            copyDirContent(tree, pair.getValue(), targetDir.resolve(pair.getKey()));
            nameStack.remove(nameStack.size() - 1);
        }
    }
}
