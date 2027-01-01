// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.i18n;

import org.jackhuang.hmcl.addon.AddonLoader;
import org.jackhuang.hmcl.addon.AddonLoaderType;
import org.jackhuang.hmcl.addon.mod.ModLoaderType;
import org.jackhuang.hmcl.addon.shader.ShaderLoaderType;
import org.jackhuang.hmcl.download.ArtifactMalformedException;
import org.jackhuang.hmcl.download.ComponentRemoteVersion;
import org.jackhuang.hmcl.download.InstallStage;
import org.jackhuang.hmcl.download.cleanroom.CleanroomInstallTask;
import org.jackhuang.hmcl.download.fabric.FabricInstallTask;
import org.jackhuang.hmcl.download.fabriclike.FabricAPILikeInstallTask;
import org.jackhuang.hmcl.download.forge.ForgeNewInstallTask;
import org.jackhuang.hmcl.download.forge.ForgeOldInstallTask;
import org.jackhuang.hmcl.download.game.GameAssetDownloadTask;
import org.jackhuang.hmcl.download.game.GameInstallTask;
import org.jackhuang.hmcl.download.game.GameRemoteVersion;
import org.jackhuang.hmcl.download.java.mojang.MojangJavaDownloadTask;
import org.jackhuang.hmcl.download.legacyfabric.LegacyFabricInstallTask;
import org.jackhuang.hmcl.download.liteloader.LiteLoaderInstallTask;
import org.jackhuang.hmcl.download.neoforge.NeoForgeInstallTask;
import org.jackhuang.hmcl.download.neoforge.NeoForgeOldInstallTask;
import org.jackhuang.hmcl.download.optifine.OptiFineInstallTask;
import org.jackhuang.hmcl.download.quilt.QuiltInstallTask;
import org.jackhuang.hmcl.game.GameComponentType;
import org.jackhuang.hmcl.game.HMCLModpackInstallTask;
import org.jackhuang.hmcl.game.LaunchStage;
import org.jackhuang.hmcl.java.JavaInstallTask;
import org.jackhuang.hmcl.modpack.MinecraftInstanceTask;
import org.jackhuang.hmcl.modpack.ModpackInstallTask;
import org.jackhuang.hmcl.modpack.ModpackUpdateTask;
import org.jackhuang.hmcl.modpack.curse.CurseCompletionTask;
import org.jackhuang.hmcl.modpack.curse.CurseInstallTask;
import org.jackhuang.hmcl.modpack.mcbbs.McbbsModpackCompletionTask;
import org.jackhuang.hmcl.modpack.mcbbs.McbbsModpackExportTask;
import org.jackhuang.hmcl.modpack.modrinth.ModrinthCompletionTask;
import org.jackhuang.hmcl.modpack.modrinth.ModrinthInstallTask;
import org.jackhuang.hmcl.modpack.modrinth.ModrinthModpackExportTask;
import org.jackhuang.hmcl.modpack.multimc.MultiMCModpackInstallTask;
import org.jackhuang.hmcl.modpack.server.ServerModpackCompletionTask;
import org.jackhuang.hmcl.modpack.server.ServerModpackExportTask;
import org.jackhuang.hmcl.modpack.server.ServerModpackLocalInstallTask;
import org.jackhuang.hmcl.task.DownloadException;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskName;
import org.jackhuang.hmcl.task.TaskStage;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.i18n.translator.Translator;
import org.jackhuang.hmcl.util.io.ResponseCodeException;
import org.jackhuang.hmcl.util.versioning.GameVersionNumber;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.PropertyKey;

import javax.net.ssl.SSLHandshakeException;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.file.AccessDeniedException;
import java.time.temporal.TemporalAccessor;
import java.util.Locale;
import java.util.ResourceBundle;
import java.util.concurrent.CancellationException;

public final class I18n {

    private I18n() {
    }

    private static volatile SupportedLocale locale = SupportedLocale.DEFAULT;

    public static void setLocale(SupportedLocale locale) {
        I18n.locale = locale;
    }

    public static SupportedLocale getLocale() {
        return locale;
    }

    public static boolean isUpsideDown() {
        return LocaleUtils.getScript(locale.getDisplayLocale()).equals("Qabs");
    }

    public static boolean isUseChinese() {
        return LocaleUtils.isChinese(locale.getDisplayLocale());
    }

    public static ResourceBundle getResourceBundle() {
        return locale.getResourceBundle();
    }

    public static Translator getTranslator() {
        return locale.getTranslator();
    }

    public static String i18n(@PropertyKey(resourceBundle = "assets.lang.I18N") String key, Object... formatArgs) {
        return locale.i18n(key, formatArgs);
    }

    public static String i18n(@PropertyKey(resourceBundle = "assets.lang.I18N") String key) {
        return locale.i18n(key);
    }

    public static String formatDateTime(TemporalAccessor time) {
        return getTranslator().formatDateTime(time);
    }

    public static String formatSpeed(long bytes) {
        return getTranslator().formatSpeed(bytes);
    }

    public static String getDisplayVersion(ComponentRemoteVersion version) {
        return getTranslator().getDisplayVersion(version);
    }

    public static String getDisplayVersion(GameVersionNumber version) {
        return getTranslator().getDisplayVersion(version);
    }

    /// Find the builtin localized resource with given name and suffix.
    ///
    /// For example, if the current locale is `zh-CN`, when calling `getBuiltinResource("assets.lang.foo", "json")`,
    /// this method will look for the following built-in resources in order:
    ///
    ///  - `assets/lang/foo_zh_Hans_CN.json`
    ///  - `assets/lang/foo_zh_Hans.json`
    ///  - `assets/lang/foo_zh_CN.json`
    ///  - `assets/lang/foo_zh.json`
    ///  - `assets/lang/foo.json`
    ///
    /// This method will return the first found resource;
    /// if none of the above resources exist, it returns `null`.
    public static @Nullable URL getBuiltinResource(String name, String suffix) {
        var control = DefaultResourceBundleControl.INSTANCE;
        var classLoader = I18n.class.getClassLoader();
        for (Locale locale : locale.getCandidateLocales()) {
            String resourceName = control.toResourceName(control.toBundleName(name, locale), suffix);
            URL input = classLoader.getResource(resourceName);
            if (input != null)
                return input;
        }
        return null;
    }

    /// @see [#getBuiltinResource(String, String) ]
    public static @Nullable InputStream getBuiltinResourceAsStream(String name, String suffix) {
        URL resource = getBuiltinResource(name, suffix);
        try {
            return resource != null ? resource.openStream() : null;
        } catch (IOException e) {
            return null;
        }
    }

    public static String getWikiLink(GameRemoteVersion remoteVersion) {
        return MinecraftWiki.getWikiLink(locale, remoteVersion);
    }

    /// Returns the localized label for a loader type, falling back to its default display name.
    public static String translateLoaderType(AddonLoaderType loaderType) {
        if (loaderType instanceof ModLoaderType modLoaderType) {
            return switch (modLoaderType) {
                case FORGE -> i18n("install.installer.forge");
                case CLEANROOM -> i18n("install.installer.cleanroom");
                case NEO_FORGE -> i18n("install.installer.neoforge");
                case FABRIC -> i18n("install.installer.fabric");
                case LITE_LOADER -> i18n("install.installer.liteloader");
                case QUILT -> i18n("install.installer.quilt");
                case LEGACY_FABRIC -> i18n("install.installer.legacyfabric");
                default -> modLoaderType.displayName();
            };
        } else if (loaderType instanceof ShaderLoaderType shaderLoaderType) {
            return switch (shaderLoaderType) {
                case OPTIFINE -> i18n("modrinth.category.optifine");
                case IRIS -> i18n("modrinth.category.iris");
                case APERTURE -> i18n("shaderpack.loader.aperture");
            };
        }
        return loaderType.displayName();
    }

    /// Returns the localized loader name or formats the original tag if its type is unknown.
    public static String translateLoaderName(AddonLoader loader) {
        if (loader.type() != null)
            return translateLoaderType(loader.type());
        else return "bungeecord".equalsIgnoreCase(loader.name())
                ? "BungeeCord"
                : StringUtils.capitalizeWords(loader.name());
    }

    /// Returns the task name if present, otherwise a localized title for known task types
    /// or the task's string representation.
    public static String translateTaskName(Task<?> task) {
        @Nullable TaskName name = task.getName();
        if (name != null)
            return name.text();
        if (task instanceof GameAssetDownloadTask) {
            return i18n("assets.download_all");
        } else if (task instanceof GameInstallTask) {
            return i18n("install.installer.install", i18n("install.installer.game"));
        } else if (task instanceof CleanroomInstallTask) {
            return i18n("install.installer.install", i18n("install.installer.cleanroom"));
        } else if (task instanceof LegacyFabricInstallTask) {
            return i18n("install.installer.install", i18n("install.installer.legacyfabric"));
        } else if (task instanceof ForgeNewInstallTask || task instanceof ForgeOldInstallTask) {
            return i18n("install.installer.install", i18n("install.installer.forge"));
        } else if (task instanceof NeoForgeInstallTask || task instanceof NeoForgeOldInstallTask) {
            return i18n("install.installer.install", i18n("install.installer.neoforge"));
        } else if (task instanceof LiteLoaderInstallTask) {
            return i18n("install.installer.install", i18n("install.installer.liteloader"));
        } else if (task instanceof OptiFineInstallTask) {
            return i18n("install.installer.install", i18n("install.installer.optifine"));
        } else if (task instanceof FabricInstallTask) {
            return i18n("install.installer.install", i18n("install.installer.fabric"));
        } else if (task instanceof QuiltInstallTask) {
            return i18n("install.installer.install", i18n("install.installer.quilt"));
        } else if (task instanceof FabricAPILikeInstallTask fabricAPILikeInstallTask) {
            return switch (fabricAPILikeInstallTask.getRemoteVersion().getComponentType()) {
                case FABRIC_API -> i18n("install.installer.install", i18n("install.installer.fabric-api"));
                case LEGACY_FABRIC_API -> i18n("install.installer.install", i18n("install.installer.legacyfabric-api"));
                case QUILT_API -> i18n("install.installer.install", i18n("install.installer.quilt-api"));
                default -> task.toString();
            };
        } else if (task instanceof CurseCompletionTask || task instanceof ModrinthCompletionTask || task instanceof ServerModpackCompletionTask || task instanceof McbbsModpackCompletionTask) {
            return i18n("modpack.completion");
        } else if (task instanceof ModpackInstallTask) {
            return i18n("modpack.installing");
        } else if (task instanceof ModpackUpdateTask) {
            return i18n("modpack.update");
        } else if (task instanceof CurseInstallTask) {
            return i18n("modpack.installing.given", i18n("modpack.type.curse"));
        } else if (task instanceof MultiMCModpackInstallTask) {
            return i18n("modpack.installing.given", i18n("modpack.type.multimc"));
        } else if (task instanceof ModrinthInstallTask) {
            return i18n("modpack.installing.given", i18n("modpack.type.modrinth"));
        } else if (task instanceof ServerModpackLocalInstallTask) {
            return i18n("install.installing") + ": " + i18n("modpack.type.server");
        } else if (task instanceof HMCLModpackInstallTask) {
            return i18n("modpack.installing.given", "HMCL");
        } else if (task instanceof McbbsModpackExportTask || task instanceof ServerModpackExportTask || task instanceof ModrinthModpackExportTask) {
            return i18n("modpack.export");
        } else if (task instanceof MinecraftInstanceTask) {
            return i18n("modpack.scan");
        } else if (task instanceof MojangJavaDownloadTask) {
            return i18n("download.java");
        } else if (task instanceof JavaInstallTask) {
            return i18n("java.installing");
        }

        return task.toString();
    }

    /// Returns the localized progress row title, falling back to the stage's string representation.
    public static String translateTaskStage(TaskStage stage) {
        if (stage instanceof TaskStage.Simple simple) {
            return i18n(simple.key());
        } else if (stage instanceof InstallStage.Component component) {
            String name = i18n("install.installer." + component.type().getPatchId());
            return i18n("install.installer.install", name + " " + component.version());
        } else if (stage instanceof InstallStage install) {
            return switch (install) {
                case ASSETS -> i18n("assets.download");
                case LIBRARIES -> i18n("libraries.download");
                case MODPACK -> i18n("install.modpack");
                case MODPACK_DOWNLOAD -> i18n("launch.state.modpack");
            };
        } else if (stage instanceof LaunchStage launch) {
            return switch (launch) {
                case JAVA -> i18n("launch.state.java");
                case DEPENDENCIES -> i18n("launch.state.dependencies");
                case LOGIN -> i18n("launch.state.logging_in");
                case LAUNCH -> i18n("launch.state.waiting_launching");
            };
        }
        return stage.toString();
    }

    public static String localizeErrorMessage(Throwable exception) {
        if (exception instanceof DownloadException de) {
            String url = de.getUrl();
            if (exception.getCause() instanceof SocketTimeoutException) {
                return i18n("install.failed.downloading.timeout", url);
            } else if (exception.getCause() instanceof ResponseCodeException responseCodeException) {
                if (hasKey("download.code." + responseCodeException.getResponseCode())) {
                    return i18n("download.code." + responseCodeException.getResponseCode(), url);
                } else {
                    return i18n("install.failed.downloading.detail", url) + "\n" + StringUtils.getStackTrace(exception.getCause());
                }
            } else if (exception.getCause() instanceof FileNotFoundException) {
                return i18n("download.code.404", url);
            } else if (exception.getCause() instanceof AccessDeniedException) {
                return i18n("install.failed.downloading.detail", url) + "\n" + i18n("exception.access_denied", ((AccessDeniedException) exception.getCause()).getFile());
            } else if (exception.getCause() instanceof ArtifactMalformedException) {
                return i18n("install.failed.downloading.detail", url) + "\n" + i18n("exception.artifact_malformed");
            } else if (exception.getCause() instanceof SSLHandshakeException && !(exception.getCause().getMessage() != null && exception.getCause().getMessage().contains("Remote host terminated"))) {
                if (exception.getCause().getMessage() != null && (exception.getCause().getMessage().contains("No name matching") || exception.getCause().getMessage().contains("No subject alternative DNS name matching"))) {
                    return i18n("install.failed.downloading.detail", url) + "\n" + i18n("exception.dns.pollution");
                }
                return i18n("install.failed.downloading.detail", url) + "\n" + i18n("exception.ssl_handshake");
            } else {
                return i18n("install.failed.downloading.detail", url) + "\n" + StringUtils.getStackTrace(exception.getCause());
            }
        } else if (exception instanceof ArtifactMalformedException) {
            return i18n("exception.artifact_malformed");
        } else if (exception instanceof CancellationException) {
            return i18n("message.cancelled");
        }
        return StringUtils.getStackTrace(exception);
    }

    public static boolean hasKey(String key) {
        return getResourceBundle().containsKey(key);
    }
}
