// SPDX-FileCopyrightText: Copyright (C) 2025 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.terracotta;

import kala.compress.archivers.tar.TarArchiveEntry;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.download.ArtifactMalformedException;
import org.jackhuang.hmcl.task.FetchTask;
import org.jackhuang.hmcl.task.FileDownloadTask;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.terracotta.provider.AbstractTerracottaProvider;
import org.jackhuang.hmcl.util.CacheRepository;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.io.ChecksumMismatchException;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.UrlResponseInfo;
import org.jackhuang.hmcl.util.platform.SystemInfo;
import org.jackhuang.hmcl.util.tree.TarFileTree;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

public final class TerracottaBundle {
    private final Path root;

    /// Candidate bundle URLs in attempt order.
    private final List<WebURL> links;

    private final FileDownloadTask.IntegrityCheck hash;

    private final Map<String, FileDownloadTask.IntegrityCheck> files;

    /// Creates a bundle using the supplied download candidates and archive/file integrity metadata.
    /// The candidate list and file map are retained without copying.
    public TerracottaBundle(Path root, List<WebURL> links, FileDownloadTask.IntegrityCheck hash, Map<String, FileDownloadTask.IntegrityCheck> files) {
        this.root = root;
        this.links = links;
        this.hash = hash;
        this.files = files;
    }

    /// Downloads the bundle to a temporary archive, reporting progress through the supplied context
    /// and checking cancellation before writes and publication.
    public Task<Path> download(AbstractTerracottaProvider.DownloadContext context) {
        return Task.supplyAsync(() -> Files.createTempFile("terracotta-", ".tar.gz"))
                .thenComposeAsync(pkg -> {
                    FileDownloadTask download = new FileDownloadTask(links, pkg, hash) {
                        /// {@inheritDoc}
                        @Override
                        protected Context<@Nullable Void> getContext(@Nullable UrlResponseInfo response, CacheRepository.@Nullable CacheRequest cacheRequest) throws IOException {
                            FetchTask.Context<@Nullable Void> delegate = super.getContext(response, cacheRequest);
                            return new Context<>() {
                                /// {@inheritDoc}
                                @Override
                                public void write(byte[] buffer, int offset, int len) throws IOException {
                                    context.checkCancellation();
                                    delegate.write(buffer, offset, len);
                                }

                                /// {@inheritDoc}
                                @Override
                                public @Nullable Void finish(@Nullable UrlResponseInfo response) throws IOException {
                                    context.checkCancellation();
                                    return delegate.finish(response);
                                }

                                /// {@inheritDoc}
                                @Override
                                public void close() throws IOException {
                                    delegate.close();
                                }
                            };
                        }
                    };

                    context.trackDownload(download);
                    return download.thenSupplyAsync(() -> pkg);
                });
    }

    public Task<?> install(Path pkg) {
        return Task.runAsync(() -> {
            Files.createDirectories(root);
            FileUtils.cleanDirectory(root);

            try (TarFileTree tree = TarFileTree.open(pkg)) {
                for (Map.Entry<String, FileDownloadTask.IntegrityCheck> entry : files.entrySet()) {
                    String file = entry.getKey();
                    FileDownloadTask.IntegrityCheck check = entry.getValue();

                    Path path = root.resolve(file);
                    TarArchiveEntry archive = tree.getEntry("/" + file);
                    if (archive == null) {
                        throw new ArtifactMalformedException(String.format("Expecting %s file in terracotta bundle.", file));
                    }

                    MessageDigest digest = DigestUtils.getDigest(check.algorithm());
                    try (
                            InputStream is = tree.getInputStream(archive);
                            OutputStream os = new DigestOutputStream(Files.newOutputStream(path), digest)
                    ) {
                        is.transferTo(os);
                    }

                    String hash = HexFormat.of().formatHex(digest.digest());
                    if (!check.checksum().equalsIgnoreCase(hash)) {
                        throw new ChecksumMismatchException(check.algorithm(), check.checksum(), hash);
                    }

                    switch (SystemInfo.CURRENT_OS) {
                        case LINUX, MACOS, FREEBSD -> Files.setPosixFilePermissions(path, FileUtils.parsePosixFilePermission(archive.getMode()));
                    }
                }
            }
        }).whenCompleteAsync((ignored, exception) -> {
            if (exception != null) {
                FileUtils.deleteDirectory(root);
            }
        });
    }

    public Path locate(String file) {
        FileDownloadTask.IntegrityCheck check = files.get(file);
        if (check == null) {
            throw new AssertionError(String.format("Expecting %s file in terracotta bundle.", file));
        }
        return root.resolve(file).toAbsolutePath();
    }

    public AbstractTerracottaProvider.Status status() throws IOException {
        if (Files.exists(root) && isLocalBundleValid()) {
            return AbstractTerracottaProvider.Status.READY;
        }

        try {
            if (TerracottaMetadata.hasLegacyVersionFiles()) {
                return AbstractTerracottaProvider.Status.LEGACY_VERSION;
            }
        } catch (IOException e) {
            LOG.warning("Cannot determine whether legacy versions exist.", e);
        }
        return AbstractTerracottaProvider.Status.NOT_EXIST;
    }

    private boolean isLocalBundleValid() throws IOException { // FIXME: Make control flow clearer.
        long total = 0;
        byte[] buffer = new byte[8192];

        for (Map.Entry<String, FileDownloadTask.IntegrityCheck> entry : files.entrySet()) {
            Path path = root.resolve(entry.getKey());
            FileDownloadTask.IntegrityCheck check = entry.getValue();
            if (!Files.isReadable(path)) {
                return false;
            }

            MessageDigest digest = DigestUtils.getDigest(check.algorithm());
            try (InputStream is = new DigestInputStream(Files.newInputStream(path), digest)) {
                int n;
                while ((n = is.read(buffer)) >= 0) {
                    total += n;
                    if (total >= 50 * 1024 * 1024) { // >=50MB
                        return false;
                    }
                }
            }
            if (!HexFormat.of().formatHex(digest.digest()).equalsIgnoreCase(check.checksum())) {
                return false;
            }
        }
        return true;
    }
}
