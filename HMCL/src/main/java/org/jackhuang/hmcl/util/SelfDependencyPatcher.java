// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
/*
 * The MIT License (MIT)
 *
 * Copyright (c) 2017-2021 Matthew Coley
 *
 * Permission is hereby granted, free of charge, to any person obtaining
 * a copy of this software and associated documentation files (the
 * "Software"), to deal in the Software without restriction, including
 * without limitation the rights to use, copy, modify, merge, publish,
 * distribute, sublicense, and/or sell copies of the Software, and to
 * permit persons to whom the Software is furnished to do so, subject to
 * the following conditions:
 *
 * The above copyright notice and this permission notice shall be
 * included in all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND,
 * EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF
 * MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
 * NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE
 * LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION
 * OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION
 * WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */
package org.jackhuang.hmcl.util;

import com.google.gson.reflect.TypeToken;
import org.jackhuang.hmcl.EntryPoint;
import org.jackhuang.hmcl.Metadata;
import org.jackhuang.hmcl.java.JavaRuntime;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.io.ChecksumMismatchException;
import org.jackhuang.hmcl.util.io.IOUtils;
import org.jackhuang.hmcl.util.io.JarUtils;
import org.jackhuang.hmcl.util.platform.SystemInfo;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import javax.swing.*;
import java.awt.*;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.*;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.List;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.util.stream.Collectors.toSet;
import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

// From: https://github.com/Col-E/Recaf/blob/7378b397cee664ae81b7963b0355ef8ff013c3a7/src/main/java/me/coley/recaf/util/self/SelfDependencyPatcher.java
/// Downloads and loads JavaFX modules when JavaFX is missing from the launcher's runtime.
@NotNullByDefault
public final class SelfDependencyPatcher {
    /// Modules selected for the current platform and Java feature version.
    private final @Unmodifiable List<DependencyDescriptor> dependencies;
    /// Download sources available in the repository chooser.
    private final @Unmodifiable List<Repository> repositories;
    /// Initial source for downloads and initial selection in the repository chooser.
    private final Repository defaultRepository;
    /// Scratch space shared by downloads and checksum verification.
    private final byte[] buffer = new byte[IOUtils.DEFAULT_BUFFER_SIZE];
    /// Digest reused when verifying cached and downloaded JARs.
    private final MessageDigest digest = DigestUtils.getDigest("SHA-1");

    /// Selects the modules and repositories for the current runtime.
    ///
    /// @throws PatchException if the manifest has no compatible entry
    private SelfDependencyPatcher() throws PatchException {
        @Nullable @Unmodifiable List<DependencyDescriptor> selected = DependencyDescriptor.readDependencies(
                SystemInfo.CURRENT_PLATFORM.toString(), JavaRuntime.CURRENT_VERSION);
        if (selected == null) {
            throw new PatchException("No JavaFX dependencies for %s on Java %d".formatted(
                    SystemInfo.CURRENT_PLATFORM, JavaRuntime.CURRENT_VERSION));
        }
        dependencies = selected;

        final @Nullable String customUrl = System.getProperty("hmcl.openjfx.repo");
        if (customUrl == null) {
            if (System.getProperty("user.country", "").equalsIgnoreCase("CN")) {
                defaultRepository = Repository.TENCENTCLOUD_MIRROR;
            } else {
                defaultRepository = Repository.MAVEN_CENTRAL;
            }
            repositories = List.of(Repository.MAVEN_CENTRAL, Repository.TENCENTCLOUD_MIRROR);
        } else {
            defaultRepository = new Repository(String.format(i18n("repositories.custom"), customUrl), customUrl);
            repositories = List.of(Repository.MAVEN_CENTRAL, Repository.TENCENTCLOUD_MIRROR, defaultRepository);
        }
    }

    /// Identifies a JavaFX module and its expected contents in the dependency manifest.
    ///
    /// @param module the Java module name
    /// @param groupId the Maven group
    /// @param artifactId the Maven artifact name
    /// @param version the artifact version
    /// @param classifier the Maven classifier, or `null` for an unclassified JAR
    /// @param sha1 the hexadecimal SHA-1 digest of the JAR
    record DependencyDescriptor(String module, String groupId, String artifactId, String version,
                                @Nullable String classifier, String sha1) {
        /// Bundled manifest of JavaFX modules.
        private static final String DEPENDENCIES_LIST_FILE = "/assets/openjfx-dependencies.json";
        /// Cache directory for the current platform's JavaFX JARs.
        private static final Path DEPENDENCIES_DIR_PATH = Metadata.DEPENDENCIES_DIRECTORY.resolve(SystemInfo.CURRENT_PLATFORM.toString()).resolve("openjfx");

        /// Selects platform-specific modules, falling back to PureFX if the platform is absent
        /// or has no compatible entry. Each lookup uses the highest key at most `javaVersion`.
        ///
        /// @param platform the platform key in the manifest
        /// @param javaVersion the Java feature version
        /// @return an unmodifiable list in manifest order, or `null` if no entry matches
        /// @throws ResourceNotFoundError if the bundled manifest is missing
        /// @throws com.google.gson.JsonParseException if the manifest cannot be parsed
        /// @throws UncheckedIOException if the manifest stream cannot be closed
        static @Nullable @Unmodifiable List<DependencyDescriptor> readDependencies(String platform, int javaVersion) {
            try {
                var allDependencies = JsonUtils.fromNonNullJsonFully(
                        ResourceNotFoundError.getResourceAsStream(DEPENDENCIES_LIST_FILE),
                        new TypeToken<Map<String, NavigableMap<Integer, List<DependencyDescriptor>>>>() {});
                for (String candidate : List.of(platform, "purefx")) {
                    @Nullable NavigableMap<Integer, List<DependencyDescriptor>> versions = allDependencies.get(candidate);
                    if (versions == null)
                        continue;

                    Map.@Nullable Entry<Integer, List<DependencyDescriptor>> entry = versions.floorEntry(javaVersion);
                    if (entry != null)
                        return List.copyOf(entry.getValue());
                }
                return null;
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        /// Returns the JAR file name used by both the repository and the local cache.
        String filename() {
            return artifactId + "-" + version + (classifier == null ? "" : "-" + classifier) + ".jar";
        }

        /// Returns the cache path without checking whether the JAR exists.
        Path localPath() {
            return DEPENDENCIES_DIR_PATH.resolve(filename());
        }
    }

    /// A Maven repository offered as a JavaFX download source.
    ///
    /// @param name the display name in the repository chooser
    /// @param url the repository root URL
    private record Repository(String name, String url) {
        /// Upstream repository for the modules in the manifest.
        public static final Repository MAVEN_CENTRAL = new Repository(i18n("repositories.maven_central"), "https://repo1.maven.org/maven2");
        /// Mirror selected by default for country code `CN` when no custom repository is set.
        public static final Repository TENCENTCLOUD_MIRROR = new Repository(i18n("repositories.tencentcloud_mirror"), "https://mirrors.cloud.tencent.com/nexus/repository/maven-public");

        /// Returns the JAR URL for the module's Maven coordinates.
        public String resolveDependencyURL(DependencyDescriptor descriptor) {
            return String.format("%s/%s/%s/%s/%s",
                    url,
                    descriptor.groupId.replace('.', '/'),
                    descriptor.artifactId, descriptor.version,
                    descriptor.filename());
        }
    }

    /// Returns immediately if `javafx.application.Application` loads successfully.
    /// Otherwise verifies the cached modules, downloads missing or corrupt JARs,
    /// and loads the selected modules into the running JVM.
    ///
    /// @throws PatchException if no compatible entry exists or downloading or loading the modules fails
    /// @throws CancellationException if the download is cancelled without switching repositories
    /// @throws UncheckedIOException if a cached JAR cannot be read during verification
    public static void patch() throws PatchException, CancellationException {
        // Do nothing if JavaFX is detected
        try {
            Class.forName("javafx.application.Application");
            return;
        } catch (Exception ignored) {
        }

        SelfDependencyPatcher patcher = new SelfDependencyPatcher();

        LOG.info("Missing JavaFX dependencies, attempting to patch in missing classes");

        // Download missing dependencies
        List<DependencyDescriptor> missingDependencies = patcher.checkMissingDependencies();
        if (!missingDependencies.isEmpty()) {
            try {
                patcher.fetchDependencies(missingDependencies);
            } catch (IOException e) {
                throw new PatchException("Failed to download dependencies", e);
            }
        }

        // Add the dependencies
        try {
            patcher.loadFromCache();
        } catch (IOException ex) {
            throw new PatchException("Failed to load JavaFX cache", ex);
        } catch (ReflectiveOperationException | NoClassDefFoundError ex) {
            throw new PatchException("Failed to add dependencies to classpath!", ex);
        }
        LOG.info(" - Done!");
    }

    /// Returns the chosen repository or exits the launcher if the chooser is dismissed.
    private Repository showChooseRepositoryDialog() {
        final JPanel panel = new JPanel();
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));

        for (String line : i18n("repositories.chooser").split("\n")) {
            panel.add(new JLabel(line));
        }

        final ButtonGroup buttonGroup = new ButtonGroup();

        for (Repository repository : repositories) {
            final JRadioButton button = new JRadioButton(repository.name);
            button.putClientProperty("repository", repository);
            buttonGroup.add(button);
            panel.add(button);
            if (repository == defaultRepository) {
                button.setSelected(true);
            }
        }

        int res = JOptionPane.showConfirmDialog(null, panel, i18n("repositories.chooser.title"), JOptionPane.OK_CANCEL_OPTION);

        if (res == JOptionPane.OK_OPTION) {
            final Enumeration<AbstractButton> buttons = buttonGroup.getElements();
            while (buttons.hasMoreElements()) {
                final AbstractButton button = buttons.nextElement();
                if (button.isSelected()) {
                    return (Repository) button.getClientProperty("repository");
                }
            }
        } else {
            LOG.info("User choose not to download JavaFX");
            EntryPoint.exit(0);
        }
        throw new AssertionError();
    }

    /// Loads the selected JARs and applies the launcher's package opens.
    ///
    /// @throws ReflectiveOperationException if the package opens cannot be applied
    private void loadFromCache() throws IOException, ReflectiveOperationException {
        LOG.info(" - Loading dependencies...");

        Set<String> modules = dependencies.stream()
                .map(DependencyDescriptor::module)
                .collect(toSet());

        Path[] jars = dependencies.stream()
                .map(DependencyDescriptor::localPath)
                .toArray(Path[]::new);

        @Nullable String addOpens = JarUtils.getAttribute("hmcl.add-opens", null);
        JavaFXPatcher.patch(modules, jars, addOpens != null ? addOpens.split(" ") : new String[0]);
    }

    /// Downloads and verifies the requested JARs in order. Switching repositories
    /// resumes with the first unverified JAR. An I/O failure may leave a partial file.
    ///
    /// @throws IOException if a JAR cannot be fetched, saved, or verified
    /// @throws CancellationException if cancellation is detected without a repository change
    private void fetchDependencies(List<DependencyDescriptor> dependencies) throws IOException {
        SwingUtils.initLookAndFeel();

        boolean isFirstTime = true;

        Repository repository = defaultRepository;

        int count = 0;
        while (true) {
            AtomicBoolean isCancelled = new AtomicBoolean();
            AtomicBoolean showDetails = new AtomicBoolean();

            ProgressFrame dialog;
            try {
                dialog = new SwingProgressFrame(i18n("download.javafx"));
            } catch (HeadlessException e) {
                LOG.warning("Failed to open dialog", e);
                dialog = new FakeProgressFrame();
            }

            dialog.setProgressMaximum(dependencies.size() + 1);
            dialog.setProgress(count);
            dialog.setOnCancel(() -> isCancelled.set(true));
            dialog.setOnChangeSource(() -> {
                isCancelled.set(true);
                showDetails.set(true);
            });
            dialog.setVisible(true);
            try {
                if (isFirstTime) {
                    isFirstTime = false;
                    try {
                        //noinspection BusyWait
                        Thread.sleep(1000);
                    } catch (InterruptedException ignored) {
                    }
                }
                Files.createDirectories(DependencyDescriptor.DEPENDENCIES_DIR_PATH);
                for (int i = count; i < dependencies.size(); i++) {
                    if (isCancelled.get()) {
                        throw new CancellationException();
                    }

                    DependencyDescriptor dependency = dependencies.get(i);

                    final String url = repository.resolveDependencyURL(dependency);
                    ProgressFrame finalDialog = dialog;
                    SwingUtilities.invokeLater(() -> {
                        finalDialog.setCurrent(dependency.module);
                        finalDialog.incrementProgress();
                    });

                    LOG.info("Downloading " + url);

                    try (InputStream is = new URL(url).openStream();
                         OutputStream os = Files.newOutputStream(dependency.localPath())) {

                        int read;
                        while ((read = is.read(buffer, 0, IOUtils.DEFAULT_BUFFER_SIZE)) >= 0) {
                            if (isCancelled.get()) {
                                try {
                                    os.close();
                                } finally {
                                    Files.deleteIfExists(dependency.localPath());
                                }
                                throw new CancellationException();
                            }
                            os.write(buffer, 0, read);
                        }
                    }
                    verifyChecksum(dependency);
                    count++;
                }
            } catch (CancellationException e) {
                dialog.dispose();
                if (showDetails.get()) {
                    repository = showChooseRepositoryDialog();
                    continue;
                } else {
                    throw e;
                }
            }
            dialog.dispose();
            return;
        }
    }

    /// Returns the modules whose cached JAR is missing or has an unexpected digest.
    ///
    /// @throws UncheckedIOException if a cached JAR cannot be read
    private List<DependencyDescriptor> checkMissingDependencies() {
        List<DependencyDescriptor> missing = new ArrayList<>();

        for (DependencyDescriptor dependency : dependencies) {
            if (!Files.exists(dependency.localPath())) {
                missing.add(dependency);
                continue;
            }

            try {
                verifyChecksum(dependency);
            } catch (ChecksumMismatchException e) {
                LOG.warning("Corrupted dependency " + dependency.filename() + ": " + e.getMessage());
                missing.add(dependency);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        return missing;
    }

    /// Compares a cached JAR's SHA-1 digest with the manifest.
    ///
    /// @throws ChecksumMismatchException if the digests differ
    /// @throws IOException if the JAR cannot be read
    private void verifyChecksum(DependencyDescriptor dependency) throws IOException, ChecksumMismatchException {
        digest.reset();
        try (InputStream is = Files.newInputStream(dependency.localPath())) {
            int read;
            while ((read = is.read(buffer, 0, IOUtils.DEFAULT_BUFFER_SIZE)) > -1) {
                digest.update(buffer, 0, read);
            }
        }

        String sha1 = HexFormat.of().formatHex(digest.digest());
        if (!dependency.sha1().equalsIgnoreCase(sha1))
            throw new ChecksumMismatchException("SHA-1", dependency.sha1(), sha1);
    }

    /// Indicates a failure to select, download, or load JavaFX modules.
    public static class PatchException extends Exception {
        /// Creates an exception with a diagnostic message.
        PatchException(String message) {
            super(message);
        }

        /// Creates an exception retaining the underlying failure.
        PatchException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /// Reports JavaFX download progress and accepts requests to cancel or switch repositories.
    public sealed interface ProgressFrame {
        /// Sets the name of the module being downloaded.
        void setCurrent(String component);

        /// Sets the upper bound of the progress indicator.
        void setProgressMaximum(int total);

        /// Sets the absolute progress in steps.
        void setProgress(int n);

        /// Advances progress by one step.
        void incrementProgress();

        /// Registers an action for user requests to cancel the download.
        void setOnCancel(Runnable action);

        /// Registers an action for user requests to choose another repository.
        void setOnChangeSource(Runnable action);

        /// Shows or hides the progress display.
        void setVisible(boolean visible);

        /// Releases resources held by the progress display.
        void dispose();
    }

    /// Displays progress in a Swing dialog with cancellation and repository controls.
    public static final class SwingProgressFrame extends JDialog implements ProgressFrame {

        /// Displays progress through the module list.
        private final JProgressBar progressBar;
        /// Displays the preparation message or the current module name.
        private final JLabel progressText;
        /// Requests a repository change.
        private final JButton btnChangeSource;
        /// Requests cancellation of the download.
        private final JButton btnCancel;

        /// Creates a hidden dialog with the given title.
        ///
        /// @throws HeadlessException if the graphics environment is headless
        public SwingProgressFrame(String title) {
            JPanel panel = new JPanel();

            setResizable(false);
            setTitle(title);
            setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
            setBounds(100, 100, 500, 200);
            setContentPane(panel);
            setLocationRelativeTo(null);

            JPanel content = new JPanel();
            content.setLayout(new BoxLayout(content, BoxLayout.Y_AXIS));

            for (String note : i18n("download.javafx.notes").split("\n")) {
                content.add(new JLabel(note));
            }
            content.add(new JLabel("<html><br/></html>"));
            progressText = new JLabel(i18n("download.javafx.prepare"));
            content.add(progressText);
            progressBar = new JProgressBar();
            content.add(progressBar);

            final JPanel buttonBar = new JPanel();
            btnChangeSource = new JButton(i18n("button.change_source"));
            btnCancel = new JButton(i18n("button.cancel"));
            buttonBar.add(btnChangeSource);
            buttonBar.add(btnCancel);

            panel.setLayout(new BorderLayout());
            panel.setBorder(BorderFactory.createEmptyBorder(10, 5, 0, 5));
            panel.add(content, BorderLayout.CENTER);
            panel.add(buttonBar, BorderLayout.SOUTH);
        }

        public void setCurrent(String component) {
            progressText.setText(i18n("download.javafx.component", component));
        }

        public void setProgressMaximum(int total) {
            progressBar.setMaximum(total);
        }

        public void setProgress(int n) {
            progressBar.setValue(n);
        }

        public void incrementProgress() {
            progressBar.setValue(progressBar.getValue() + 1);
        }

        /// Invokes the action both for the cancel button and for window close requests.
        public void setOnCancel(Runnable action) {
            btnCancel.addActionListener(e -> action.run());
            addWindowListener(new WindowAdapter() {
                /// Forwards a window close request to the cancellation handler.
                @Override
                public void windowClosing(WindowEvent e) {
                    action.run();
                }
            });
        }

        public void setOnChangeSource(Runnable action) {
            btnChangeSource.addActionListener(e -> action.run());
        }
    }

    /// Ignores progress updates and callbacks when no graphical display is available.
    public static final class FakeProgressFrame implements ProgressFrame {

        @Override
        public void setCurrent(String component) {
        }

        @Override
        public void setProgressMaximum(int total) {
        }

        @Override
        public void setProgress(int n) {
        }

        @Override
        public void incrementProgress() {
        }

        @Override
        public void setOnCancel(Runnable action) {
        }

        @Override
        public void setOnChangeSource(Runnable action) {
        }

        @Override
        public void setVisible(boolean visible) {
        }

        @Override
        public void dispose() {
        }
    }
}
