/*
 * Hello Minecraft! Launcher
 * Copyright (C) 2026 huangyuhui <huanghongxun2008@126.com> and contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.jackhuang.hmcl.gradle.pack;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNullByDefault;

/// Shared Linux package paths and generated file contents for HMCL packages.
///
/// Debian and RPM packages intentionally install the same launcher layout so
/// channel-specific commands, `package-info.json` descriptors, desktop entries,
/// and alternatives registration behave consistently across package formats.
@NotNullByDefault
final class LinuxPackageFiles {
    /// Root directory containing channel-isolated HMCL installations.
    static final String INSTALL_DIRECTORY = "/usr/share/java/hmcl";

    /// Generic command managed by the alternatives system.
    static final String COMMON_LAUNCHER_PATH = "/usr/bin/hmcl";

    /// JSON schema URL written to the bundled `package-info.json` descriptor.
    private static final String PACKAGE_INFO_SCHEMA = "https://schemas.glavo.site/hmcl/package-info/1.0.0";

    /// Official download page opened when manually updating a standalone Linux package.
    private static final String DOWNLOAD_URL = "https://hmcl.huangyuhui.net/download/";

    /// Pretty-printing Gson serializer used to emit `package-info.json`.
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    /// Release channel metadata used for names and alternatives priority.
    private final ReleaseType releaseType;

    /// Bundled executable shell artifact produced by `makeExecutables`.
    private final String appFileName;

    /// Launcher class name written to the desktop entry's `StartupWMClass` field.
    private final String launcherClassName;

    /// Creates package path helpers for one release channel and launcher class.
    LinuxPackageFiles(ReleaseType releaseType, String appFileName, String launcherClassName) {
        this.releaseType = releaseType;
        this.appFileName = appFileName;
        this.launcherClassName = launcherClassName;
    }

    /// Returns the channel-specific command installed into `/usr/bin`.
    String launcherPath() {
        return "/usr/bin/hmcl-" + releaseType.getName();
    }

    /// Returns the channel-isolated installation directory under [#INSTALL_DIRECTORY].
    String targetDirectory() {
        return INSTALL_DIRECTORY + "/" + releaseType.getName();
    }

    /// Returns the installed location of the bundled HMCL shell artifact inside [#targetDirectory()].
    String targetPath() {
        return targetDirectory() + "/" + appFileName;
    }

    /// Returns the `.hmcl` metadata directory inside [#targetDirectory()].
    String hmclDirectory() {
        return targetDirectory() + "/.hmcl";
    }

    /// Returns the `.hmcl/config` directory containing `package-info.json`.
    String packageInfoDirectory() {
        return hmclDirectory() + "/config";
    }

    /// Returns the installed path of the `package-info.json` file for this package channel.
    String packageInfoTargetPath() {
        return packageInfoDirectory() + "/package-info.json";
    }

    /// Returns the installed desktop entry path for this channel.
    String desktopFilePath() {
        return "/usr/share/applications/hmcl-%s.desktop".formatted(releaseType.getName());
    }

    /// Returns the installed hicolor icon path for this channel.
    String iconTargetPath() {
        return "/usr/share/icons/hicolor/256x256/apps/hmcl-%s.png".formatted(releaseType.getName());
    }

    /// Creates a wrapper that launches the bundled shell artifact from the user's home directory.
    String launcherScript() {
        return """
                #!/usr/bin/env bash
                cd "$HOME"
                if [ -z "${HMCL_USER_HOME:-}" ]; then
                    if [ -z "${XDG_DATA_HOME:-}" ]; then
                        export HMCL_USER_HOME="$HOME/.local/share/hmcl"
                    else
                        export HMCL_USER_HOME="$XDG_DATA_HOME/hmcl"
                    fi
                fi
                if [ -z "${HMCL_LOCAL_HOME:-}" ]; then
                    export HMCL_LOCAL_HOME="$HMCL_USER_HOME/local-%s"
                fi
                if [ -z "${HMCL_DEPENDENCIES_DIR:-}" ]; then
                    export HMCL_DEPENDENCIES_DIR="$HMCL_USER_HOME/dependencies"
                fi
                exec %s "$@"
                """.formatted(releaseType.getName(), targetPath());
    }

    /// Generates the `package-info.json` payload identifying this Linux package and its manual update policy.
    String packageInfoJson(String format, String packageVersion) {
        JsonObject root = new JsonObject();
        root.addProperty("$schema", PACKAGE_INFO_SCHEMA);
        root.addProperty("format", format);
        root.addProperty("packageName", releaseType.getPackageName());
        root.addProperty("packageVersion", packageVersion);
        root.addProperty("distributor", "HMCL");

        JsonObject update = new JsonObject();
        update.addProperty("mode", "manual");
        update.addProperty("channelLocked", true);
        update.addProperty("downloadUrl", DOWNLOAD_URL);
        root.add("update", update);

        return GSON.toJson(root) + "\n";
    }

    /// Creates the desktop entry that points to the channel-specific command.
    String desktopInfo() {
        return """
                [Desktop Entry]
                Type=Application
                Name=%s
                Comment=Hello Minecraft! Launcher
                Exec=%s
                Icon=%s
                Terminal=false
                StartupNotify=false
                Categories=Game;
                Keywords=mc;minecraft;
                StartupWMClass=%s
                """.formatted(releaseType.getDisplayName(), launcherPath(), iconTargetPath(), launcherClassName);
    }
}
