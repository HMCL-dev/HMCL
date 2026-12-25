// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.game;

import org.jackhuang.hmcl.Metadata;
import org.jackhuang.hmcl.auth.AuthInfo;
import org.jackhuang.hmcl.launch.DefaultLauncher;
import org.jackhuang.hmcl.launch.ProcessListener;
import org.jackhuang.hmcl.monitor.MonitorLauncher;
import org.jackhuang.hmcl.util.NativePatcher;
import org.jackhuang.hmcl.util.i18n.LocaleUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.JarUtils;
import org.jackhuang.hmcl.util.platform.CommandBuilder;
import org.jackhuang.hmcl.util.platform.ProcessInfo;
import org.jackhuang.hmcl.util.versioning.GameVersionNumber;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/**
 * @author huangyuhui
 */
public final class HMCLGameLauncher extends DefaultLauncher {

    /// Creates a launcher with daemon process monitors.
    ///
    /// @param instance the instance being launched
    /// @param manifest the effective launch-time manifest
    /// @param authInfo authentication information for the game process
    /// @param options  launch options
    /// @param listener process listener, or `null` to inherit IO
    public HMCLGameLauncher(GameInstance instance, GameInstanceManifest manifest, AuthInfo authInfo, LaunchOptions options, ProcessListener listener) {
        this(instance, manifest, authInfo, options, listener, true);
    }

    /// Creates a launcher for the given instance and launch plan.
    ///
    /// @param instance the instance being launched
    /// @param manifest the effective launch-time manifest
    /// @param authInfo authentication information for the game process
    /// @param options  launch options
    /// @param listener process listener, or `null` to inherit IO
    /// @param daemon   whether monitors should be daemon threads
    public HMCLGameLauncher(GameInstance instance, GameInstanceManifest manifest, AuthInfo authInfo, LaunchOptions options, ProcessListener listener, boolean daemon) {
        super(instance, manifest, authInfo, options, listener, daemon);
    }

    @Override
    protected Map<String, String> getConfigurations() {
        Map<String, String> res = super.getConfigurations();
        res.put("${launcher_name}", Metadata.NAME);
        res.put("${launcher_version}", Metadata.VERSION);
        return res;
    }

    private void generateOptionsTxt() {
        if (options.isDisableAutoGameOptions())
            return;

        Path runDir = instance.getRunDirectory();
        Path optionsFile = runDir.resolve("options.txt");
        Path configFolder = runDir.resolve("config");

        if (Files.exists(optionsFile))
            return;

        if (Files.isDirectory(configFolder)) {
            try (Stream<Path> stream = Files.walk(configFolder, 2, FileVisitOption.FOLLOW_LINKS)) {
                if (stream.anyMatch(file -> "options.txt".equals(FileUtils.getName(file))))
                    return;
            } catch (IOException e) {
                LOG.warning("Failed to visit config folder", e);
            }
        }

        Locale locale = Locale.getDefault();

        /*
         *  1.0 ~ 1.4.1  : No language option, do not set for these versions
         *  1.4.2  ~ 1.5 : zh_CN works fine, zh_cn will crash (the last two letters must be uppercase, otherwise it will cause an NPE crash)
         *  1.6  ~ 1.10  : zh_CN works fine, zh_cn will automatically switch to English
         *  1.11 ~ 1.12  : zh_cn works fine, zh_CN will display Chinese but the language setting will incorrectly show English as selected
         *  1.13+        : zh_cn works fine, zh_CN will automatically switch to English
         */
        GameVersionNumber gameVersion = instance.getVersion();
        if (gameVersion == GameVersionNumber.unknown() || gameVersion.compareTo("1.4.2") < 0)
            return;

        // These snapshots lack the external language resources needed for non-English locales.
        // Selecting an unavailable language causes a NullPointerException during startup.
        if (gameVersion instanceof GameVersionNumber.LegacySnapshot
                && gameVersion.compareTo("13w16a") >= 0 && gameVersion.compareTo("13w23b") <= 0)
            return;

        String lang = normalizedLanguageTag(locale, gameVersion);
        if (lang.isEmpty())
            return;

        if (gameVersion.compareTo("1.11") >= 0)
            lang = lang.toLowerCase(Locale.ROOT);

        try {
            Files.createDirectories(optionsFile.getParent());
            Files.writeString(optionsFile, String.format("lang:%s\n", lang));
        } catch (IOException e) {
            LOG.warning("Unable to generate options.txt", e);
        }
    }

    private static String normalizedLanguageTag(Locale locale, GameVersionNumber gameVersion) {
        String region = locale.getCountry();

        return switch (LocaleUtils.getRootLanguage(locale)) {
            case "ar" -> "ar_SA";
            case "de" -> "de_DE";
            case "es" -> "es_ES";
            case "ja" -> "ja_JP";
            case "pt" -> switch (region) {
                    // Portugal and locales that inherit from pt_PT in Unicode CLDR.
                    case "PT", "AO", "CH", "CV", "FR", "GQ", "GW", "LU", "MO", "MZ", "ST", "TL" -> "pt_PT";
                    default -> "pt_BR";
                };
            case "ru" -> "ru_RU";
            case "uk" -> "uk_UA";
            case "zh" -> {
                if ("lzh".equals(locale.getLanguage()) && gameVersion.compareTo("1.16") >= 0)
                    yield "lzh";

                String script = LocaleUtils.getScript(locale);
                if ("Hant".equals(script)) {
                    if ((region.equals("HK") || region.equals("MO") && gameVersion.compareTo("1.16") >= 0))
                        yield "zh_HK";
                    yield "zh_TW";
                }
                yield "zh_CN";
            }
            case "en" -> {
                if ("Qabs".equals(LocaleUtils.getScript(locale)) && gameVersion.compareTo("1.16") >= 0) {
                    yield "en_UD";
                }

                yield "";
            }
            default -> "";
        };
    }

    @Override
    public ProcessInfo launch() throws IOException, InterruptedException {
        generateOptionsTxt();
        return super.launch();
    }

    @Override
    protected ProcessInfo startProcess(List<String> commandLine, Map<String, String> envVars, Charset encoding) throws IOException {
        if (!MonitorLauncher.MONITOR_ENABLED || !(instance instanceof HMCLGameInstance hmclGameInstance))
            return super.startProcess(commandLine, envVars, encoding);

        /// using monitor to launch game if enabled
        return MonitorLauncher.launchNewMonitor(commandLine, envVars, encoding, listener, hmclGameInstance, options);
    }

    @Override
    public void makeLaunchScript(Path scriptFile) throws IOException {
        generateOptionsTxt();
        super.makeLaunchScript(scriptFile);
    }

    @Override
    protected void appendJvmArgs(CommandBuilder result) {
        super.appendJvmArgs(result);

        if (options.isAllowAutoAgent()
                && !options.isNoGeneratedJVMArgs()
                && !options.isNoGeneratedOptimizingJVMArgs()
                && NativePatcher.needPatchMemoryUtil(manifest, options.getJava().getParsedVersion())) {
            LOG.info("Attempting to patch game with lwjgl-unsafe-agent");
            try {
                result.add("-javaagent:" + extractLwjglUnsafeAgent());
            } catch (Exception e) {
                LOG.warning("Failed to extract lwjgl-unsafe-agent", e);
            }
        }
    }

    private Path extractLwjglUnsafeAgent() throws IOException {
        String agentVersion = JarUtils.getAttribute("hmcl.lwjgl-unsafe-agent.version", null);
        if (agentVersion == null) {
            throw new IOException("Missing hmcl.lwjgl-unsafe-agent.version attribute");
        }

        Library library = new Library(new Artifact("org.glavo", "lwjgl-unsafe-agent", agentVersion));
        String fileName = library.artifact().getFileName();

        Path agentPath = instance.getLayout().getLibraryFile(instance.getId(), library).toAbsolutePath().normalize();
        if (agentPath.toString().contains("=")) {
            throw new IOException("Invalid library path: " + agentPath);
        }

        byte[] bytes;
        try (InputStream input = DefaultLauncher.class.getResourceAsStream("/assets/" + fileName)) {
            if (input == null) {
                throw new IOException("/assets/" + fileName + " not found");
            }

            bytes = input.readAllBytes();
        }

        if (Files.isRegularFile(agentPath)) {
            try {
                if (Files.size(agentPath) == bytes.length) {
                    return agentPath;
                }
            } catch (IOException e) {
                LOG.warning("Failed to check size of " + agentPath, e);
            }
        }

        Files.createDirectories(agentPath.getParent());
        FileUtils.saveSafely(agentPath, output -> output.write(bytes));
        return agentPath;
    }

}
