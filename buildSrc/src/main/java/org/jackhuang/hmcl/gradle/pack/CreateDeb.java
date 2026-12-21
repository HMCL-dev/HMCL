// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.gradle.pack;

import kala.compress.archivers.ar.ArArchiveEntry;
import kala.compress.archivers.ar.ArArchiveOutputStream;
import kala.compress.archivers.tar.TarArchiveEntry;
import kala.compress.archivers.tar.TarArchiveOutputStream;
import org.gradle.api.DefaultTask;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.logging.Logger;
import org.gradle.api.logging.Logging;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.TaskAction;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.GZIPOutputStream;

/// Creates a Debian package for the current HMCL channel.
///
/// ## Package layout
///
/// The generated `data.tar.gz` contains five installed artifacts:
///
/// - the bundled HMCL shell launcher under `/usr/share/java/hmcl/<channel>/`
/// - a `package-info.json` descriptor under `/usr/share/java/hmcl/<channel>/.hmcl/config/`
/// - a channel-specific command under `/usr/bin/`
/// - a desktop entry under `/usr/share/applications/`
/// - the HMCL icon under `/usr/share/icons/hicolor/256x256/apps/`
///
/// ## Channel commands and aliases
///
/// Every package installs a channel-specific executable such as `hmcl-stable`
/// or `hmcl-beta`. The generic `hmcl` command is intentionally not shipped as a
/// plain file. Instead, maintainer scripts register the channel command into
/// the shared `hmcl` alternatives group so multiple channel packages can
/// coexist without file conflicts.
///
/// @author Glavo
@NotNullByDefault
public abstract class CreateDeb extends DefaultTask {
    /// Task logger used for Debian package build progress messages.
    public static final Logger LOGGER = Logging.getLogger(CreateDeb.class);

    /// Directory permission mode written to tar directory entries.
    private static final int DIRECTORY_MODE = 0755;

    /// File permission mode written to executable scripts and launchers.
    private static final int EXECUTABLE_MODE = 0755;

    /// File permission mode written to regular data and metadata files.
    private static final int REGULAR_FILE_MODE = 0644;

    /// Debian version written into the `control` file and output filename.
    @Input
    public abstract Property<String> getVersion();

    /// Release type metadata that controls package name, launcher name, and alias priority.
    @Input
    public abstract Property<ReleaseType> getReleaseType();

    /// Launcher class name for Linux StartupWMClass property in the .desktop file.
    @Input
    public abstract Property<String> getLauncherClassName();

    /// Executable `.sh` artifact produced by `makeExecutables`.
    @InputFile
    public abstract RegularFileProperty getAppShFile();

    /// Desktop icon installed into the hicolor icon theme.
    @InputFile
    public abstract RegularFileProperty getIconFile();

    /// Final `.deb` archive written by this task.
    @OutputFile
    public abstract RegularFileProperty getOutputFile();

    /// Returns the configured release channel for this packaging task.
    private ReleaseType getCurrentType() {
        return getReleaseType().get();
    }

    /// Creates the shared Linux package path helper for this task.
    private LinuxPackageFiles getPackageFiles() {
        return new LinuxPackageFiles(
                getCurrentType(),
                getAppShFile().getAsFile().get().getName(),
                getLauncherClassName().get()
        );
    }

    /// Ensures parent directories exist in the tar stream before child entries are written.
    private static void makeDirectories(Set<String> directories, TarArchiveOutputStream output, String dirName) throws IOException {
        if (dirName.isEmpty() || ".".equals(dirName) || directories.contains(dirName))
            return;

        int idx = dirName.lastIndexOf('/');
        if (idx > 0) {
            makeDirectories(directories, output, dirName.substring(0, idx));
        }

        TarArchiveEntry entry = new TarArchiveEntry(dirName + "/", true);
        entry.setMode(DIRECTORY_MODE);
        output.putArchiveEntry(entry);
        output.closeArchiveEntry();
        directories.add(dirName);
    }

    /// Writes UTF-8 text content as a tar entry with the requested file mode.
    private static void putEntry(Set<String> directories, TarArchiveOutputStream output, String name, String content, int mode) throws IOException {
        putEntry(directories, output, name, content.getBytes(StandardCharsets.UTF_8), mode);
    }

    /// Writes binary content as a tar entry and creates parent directories on demand.
    private static void putEntry(Set<String> directories, TarArchiveOutputStream output, String name, byte[] content, int mode) throws IOException {
        int idx = name.lastIndexOf('/');
        if (idx > 0) {
            makeDirectories(directories, output, name.substring(0, idx));
        }

        TarArchiveEntry entry = new TarArchiveEntry(name);
        entry.setMode(mode);
        entry.setSize(content.length);
        output.putArchiveEntry(entry);
        output.write(content);
        output.closeArchiveEntry();
    }

    /// Builds a valid `.deb` archive with `debian-binary`, `control.tar.gz`, and `data.tar.gz`.
    @TaskAction
    public void run() throws IOException {
        Path appShFile = getAppShFile().getAsFile().get().toPath();
        if (!Files.isRegularFile(appShFile))
            throw new IOException("Invalid app script file: " + appShFile);

        Path iconFile = getIconFile().getAsFile().get().toPath();
        if (!Files.isRegularFile(iconFile))
            throw new IOException("Invalid icon file: " + iconFile);

        byte[] appShBytes = Files.readAllBytes(appShFile);
        if (appShBytes.length == 0)
            throw new IOException("Empty app script file: " + appShFile);

        byte[] iconBytes = Files.readAllBytes(iconFile);
        if (iconBytes.length == 0)
            throw new IOException("Empty icon file: " + iconFile);

        LinuxPackageFiles files = getPackageFiles();
        byte[] launcherScriptBytes = files.launcherScript().getBytes(StandardCharsets.UTF_8);
        byte[] desktopInfoBytes = files.desktopInfo().getBytes(StandardCharsets.UTF_8);
        byte[] packageInfoBytes = files.packageInfoJson("deb", getVersion().get()).getBytes(StandardCharsets.UTF_8);

        LOGGER.lifecycle("Creating control.tar.gz");
        var controlData = new ByteArrayOutputStream();
        try (var output = new TarArchiveOutputStream(new GZIPOutputStream(controlData))) {
            output.setLongFileMode(TarArchiveOutputStream.LONGFILE_GNU);

            Set<String> directories = new HashSet<>();
            putEntry(directories, output, "./control", getControl(appShBytes.length, packageInfoBytes.length, launcherScriptBytes.length, desktopInfoBytes.length, iconBytes.length), REGULAR_FILE_MODE);
            putEntry(directories, output, "./postinst", getPostinst(files), EXECUTABLE_MODE);
            putEntry(directories, output, "./prerm", getPrerm(files), EXECUTABLE_MODE);
        }

        Path outputFile = getOutputFile().get().getAsFile().toPath();
        @Nullable Path outputParent = outputFile.getParent();
        if (outputParent != null) {
            Files.createDirectories(outputParent);
        }

        LOGGER.lifecycle("Creating data.tar.gz");
        var dataTarBuffer = new ByteArrayOutputStream(12 * 1024 * 1024);
        try (var output = new TarArchiveOutputStream(new GZIPOutputStream(dataTarBuffer))) {
            output.setLongFileMode(TarArchiveOutputStream.LONGFILE_GNU);

            Set<String> directories = new HashSet<>();
            putEntry(directories, output, "." + files.targetPath(), appShBytes, EXECUTABLE_MODE);
            putEntry(directories, output, "." + files.packageInfoTargetPath(), packageInfoBytes, REGULAR_FILE_MODE);
            putEntry(directories, output, "." + files.launcherPath(), launcherScriptBytes, EXECUTABLE_MODE);
            putEntry(directories, output, "." + files.desktopFilePath(), desktopInfoBytes, REGULAR_FILE_MODE);
            putEntry(directories, output, "." + files.iconTargetPath(), iconBytes, REGULAR_FILE_MODE);
        }

        LOGGER.lifecycle("Creating deb file");
        try (var output = new ArArchiveOutputStream(Files.newOutputStream(outputFile,
                StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.CREATE))) {
            putArEntry(output, "debian-binary", "2.0\n".getBytes(StandardCharsets.UTF_8));
            putArEntry(output, "control.tar.gz", controlData.toByteArray());
            putArEntry(output, "data.tar.gz", dataTarBuffer.toByteArray());
        }
    }

    /// Adds one member to the outer ar container used by Debian packages.
    private static void putArEntry(ArArchiveOutputStream output, String name, byte[] content) throws IOException {
        ArArchiveEntry entry = new ArArchiveEntry(name, content.length);
        output.putArchiveEntry(entry);
        output.write(content);
        output.closeArchiveEntry();
    }

    /// Generates the package metadata file.
    ///
    /// `Depends` is deliberately omitted so the package stays policy-light and
    /// leaves runtime dependency resolution to the target environment.
    private String getControl(long appSize, long packageInfoSize, long launcherScriptSize, long desktopInfoSize, long iconSize) {
        long installedSize = (appSize + packageInfoSize + launcherScriptSize + desktopInfoSize + iconSize + 1023) / 1024;

        return """
                Package: %s
                Version: %s
                Section: games
                Priority: optional
                Architecture: all
                Installed-Size: %d
                Maintainer: Glavo <zjx001202@gmail.com>
                Description: Hello Minecraft! Launcher
                Homepage: https://github.com/HMCL-dev/HMCL
                """.formatted(getCurrentType().getPackageName(), getVersion().get(), Math.max(installedSize, 1)) + "\n";
    }

    /// Registers the channel command into the shared `hmcl` alternatives group.
    private String getPostinst(LinuxPackageFiles files) {
        return """
                #!/bin/sh
                set -e
                
                if [ "$1" = configure ]; then
                    update-alternatives --install %s hmcl %s %d
                fi
                """.formatted(LinuxPackageFiles.COMMON_LAUNCHER_PATH, files.launcherPath(), getCurrentType().getAlternativesPriority());
    }

    /// Removes the channel command from the shared `hmcl` alternatives group.
    private String getPrerm(LinuxPackageFiles files) {
        return """
                #!/bin/sh
                set -e
                
                if [ "$1" = remove ] || [ "$1" = deconfigure ]; then
                    update-alternatives --remove hmcl %s
                fi
                """.formatted(files.launcherPath());
    }
}
