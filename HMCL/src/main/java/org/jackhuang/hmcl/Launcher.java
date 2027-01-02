// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl;

import com.sun.jna.Pointer;
import com.sun.jna.WString;
import javafx.animation.KeyFrame;
import javafx.animation.KeyValue;
import javafx.animation.Timeline;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.beans.InvalidationListener;
import javafx.beans.value.ObservableBooleanValue;
import javafx.geometry.Rectangle2D;
import javafx.scene.control.Alert;
import javafx.scene.control.Alert.AlertType;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.stage.Screen;
import javafx.stage.Stage;
import javafx.util.Duration;
import org.jackhuang.hmcl.download.CacheRepository;
import org.jackhuang.hmcl.setting.*;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.ui.Controllers;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.MacOSNativeUtils;
import org.jackhuang.hmcl.ui.animation.AnimationUtils;
import org.jackhuang.hmcl.upgrade.UpdateChecker;
import org.jackhuang.hmcl.upgrade.UpdateHandler;
import org.jackhuang.hmcl.util.*;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.JarUtils;
import org.jackhuang.hmcl.util.platform.*;
import org.jackhuang.hmcl.util.platform.hardware.CentralProcessor;
import org.jackhuang.hmcl.util.platform.hardware.DeviceInfo;
import org.jackhuang.hmcl.util.platform.hardware.GraphicsCard;
import org.jackhuang.hmcl.util.platform.hardware.PageFileConfiguration;
import org.jackhuang.hmcl.util.platform.macos.LibSystem;
import org.jackhuang.hmcl.util.platform.macos.MacDeviceInfo;
import org.jackhuang.hmcl.util.platform.windows.BasicWinReg;
import org.jackhuang.hmcl.util.platform.windows.Gdi32;
import org.jackhuang.hmcl.util.platform.windows.Shell32;
import org.jackhuang.hmcl.util.platform.windows.User32;
import org.jackhuang.hmcl.util.platform.windows.WinRegRoot;
import org.jackhuang.hmcl.util.platform.windows.WindowsShellLink;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import javax.swing.*;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.net.CookieHandler;
import java.net.CookieManager;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.text.DecimalFormat;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.StringJoiner;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.jackhuang.hmcl.setting.SettingsManager.settings;
import static org.jackhuang.hmcl.ui.FXUtils.runInFX;
import static org.jackhuang.hmcl.util.DataSizeUnit.MEGABYTES;
import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// The main JavaFX application entry point.
public final class Launcher extends Application {
    public static final CookieManager COOKIE_MANAGER = new CookieManager();

    @Override
    public void start(Stage primaryStage) {
        Thread.currentThread().setUncaughtExceptionHandler(CRASH_REPORTER);

        // Rename the application menu before any startup alert is shown; the main stage applies it again when shown.
        MacOSNativeUtils.setApplicationName(Metadata.NAME);

        CookieHandler.setDefault(COOKIE_MANAGER);

        LOG.info("JavaFX Version: " + System.getProperty("javafx.runtime.version"));
        LOG.info("Prism Pipeline: " + FXUtils.GRAPHICS_PIPELINE);
        LOG.info("Dark Mode: " + Optional.ofNullable(FXUtils.DARK_MODE).map(ObservableBooleanValue::get).orElse(false));
        LOG.info("Reduced Motion: " + Objects.requireNonNullElse(FXUtils.REDUCED_MOTION, false));

        if (Screen.getScreens().isEmpty()) {
            LOG.info("No screen");
        } else {
            StringBuilder builder = new StringBuilder("Screens:");
            int count = 0;
            for (Screen screen : Screen.getScreens()) {
                builder.append("\n - Screen ").append(++count).append(": ");
                appendScreen(builder, screen);
            }
            LOG.info(builder.toString());
        }

        try {
            initializeSettingsRuntime();

            // https://lapcatsoftware.com/articles/app-translocation.html
            if (SystemInfo.CURRENT_OS == OperatingSystem.MACOS
                    && SettingsManager.isNewlyCreated()
                    && System.getProperty("user.dir").startsWith("/private/var/folders/")) {
                if (!confirmWithCountdown(AlertType.WARNING, i18n("fatal.mac_app_translocation"), 5))
                    return;
            } else {
                checkConfigInTempDir();
            }

            if (SettingsManager.isOwnerChanged()) {
                if (showAlert(AlertType.WARNING, i18n("fatal.config_change_owner_root"), ButtonType.YES, ButtonType.NO) == ButtonType.NO)
                    return;
            }

            if (SettingsManager.hasReadOnlyCoreSettings()) {
                showAlert(AlertType.WARNING, i18n("fatal.config_unsupported_version"));
            }

            if (Metadata.HMCL_LOCAL_HOME.toString().indexOf('=') >= 0) {
                showAlert(AlertType.WARNING, i18n("fatal.illegal_char"));
            }

            // runLater to ensure SettingsManager.init() finished initialization
            Platform.runLater(() -> {
                // When launcher visibility is set to "hide and reopen" without Platform.implicitExit = false,
                // Stage.show() cannot work again because JavaFX Toolkit have already shut down.
                Platform.setImplicitExit(false);
                Controllers.initialize(primaryStage);

                UpdateChecker.init();

                primaryStage.show();
            });
        } catch (Throwable e) {
            CRASH_REPORTER.uncaughtException(Thread.currentThread(), e);
        }
    }

    /// Initializes modules and runtime services that depend on loaded settings.
    private static void initializeSettingsRuntime() {
        DownloadProviders.init();
        ProxyManager.init();
        Accounts.init();
        GameDirectoryManager.init();
        AuthlibInjectorServers.init();
        AnimationUtils.init();

        initializeCacheRepository(settings(), CacheRepository.getInstance());
    }

    /// Applies the common directory settings at startup and whenever either setting changes.
    static void initializeCacheRepository(LauncherSettings settings, CacheRepository repository) {
        Runnable update = () -> {
            @Nullable String directory = settings.getResolvedCommonDirectory();
            if (directory == null || !FileUtils.canCreateDirectory(directory))
                directory = LauncherSettings.getDefaultCommonDirectory();

            Path path = Path.of(directory);
            if (!path.equals(repository.getCommonDirectory()))
                repository.changeDirectory(path);
        };

        InvalidationListener listener = observable -> update.run();
        settings.commonDirectoryProperty().addListener(listener);
        settings.commonDirectoryTypeProperty().addListener(listener);
        update.run();
    }

    private static void appendScreen(StringBuilder builder, Screen screen) {
        Rectangle2D bounds = screen.getBounds();
        double scale = screen.getOutputScaleX();

        builder.append(Math.round(bounds.getWidth() * scale));
        builder.append('x');
        builder.append(Math.round(bounds.getHeight() * scale));

        DecimalFormat decimalFormat = new DecimalFormat("#.##");

        if (scale != 1.0) {
            builder.append(" @ ");
            builder.append(decimalFormat.format(scale));
            builder.append('x');
        }

        double dpi = screen.getDpi();
        builder.append(' ');
        builder.append(decimalFormat.format(dpi));
        builder.append("dpi");

        builder.append(" in ")
                .append(Math.round(Math.sqrt(bounds.getWidth() * bounds.getWidth() + bounds.getHeight() * bounds.getHeight()) / dpi))
                .append('"');

        builder.append(" (").append(decimalFormat.format(bounds.getMinX()))
                .append(", ").append(decimalFormat.format(bounds.getMinY()))
                .append(", ").append(decimalFormat.format(bounds.getMaxX()))
                .append(", ").append(decimalFormat.format(bounds.getMaxY()))
                .append(")");
    }

    private static ButtonType showAlert(AlertType alertType, String contentText, ButtonType... buttons) {
        return new Alert(alertType, contentText, buttons).showAndWait().orElse(null);
    }

    private static boolean confirmWithCountdown(Alert.AlertType alertType, String contentText, int seconds) {
        Alert alert = new Alert(alertType, contentText, ButtonType.YES, ButtonType.NO);
        Button okButton = (Button) alert.getDialogPane().lookupButton(ButtonType.YES);

        okButton.setDisable(true);

        KeyFrame[] keyFrames = new KeyFrame[seconds + 1];
        for (int i = 0; i < seconds; i++) {
            keyFrames[i] = new KeyFrame(Duration.seconds(i),
                    new KeyValue(okButton.textProperty(), i18n("button.ok.countdown", seconds - i)));
        }
        keyFrames[seconds] = new KeyFrame(Duration.seconds(seconds),
                new KeyValue(okButton.textProperty(), i18n("button.ok")),
                new KeyValue(okButton.disableProperty(), false));

        Timeline timeline = new Timeline(keyFrames);
        alert.setOnShown(e -> timeline.play());
        alert.setOnCloseRequest(e -> timeline.stop());
        return alert.showAndWait().orElse(null) == ButtonType.YES;
    }

    private static boolean isConfigInTempDir() {
        String configPath = SettingsManager.localConfigDirectory().toString();

        String tmpdir = System.getProperty("java.io.tmpdir");
        if (StringUtils.isNotBlank(tmpdir) && configPath.startsWith(tmpdir))
            return true;

        String[] tempFolderNames = {"Temp", "Cache", "Caches"};
        for (String name : tempFolderNames) {
            if (configPath.contains(File.separator + name + File.separator))
                return true;
        }

        if (SystemInfo.CURRENT_OS == OperatingSystem.WINDOWS) {
            return configPath.contains("\\Temporary Internet Files\\")
                    || configPath.contains("\\INetCache\\")
                    || configPath.contains("\\$Recycle.Bin\\")
                    || configPath.contains("\\recycler\\");
        } else if (SystemInfo.CURRENT_OS == OperatingSystem.MACOS) {
            return configPath.startsWith("/var/folders/")
                    || configPath.startsWith("/private/var/folders/")
                    || configPath.startsWith("/tmp/")
                    || configPath.startsWith("/private/tmp/")
                    || configPath.startsWith("/var/tmp/")
                    || configPath.startsWith("/private/var/tmp/")
                    || configPath.contains("/.Trash/");
        } else if (SystemInfo.CURRENT_OS.isUnixLike()) {
            return configPath.startsWith("/tmp/")
                    || configPath.startsWith("/var/tmp/")
                    || configPath.startsWith("/var/cache/")
                    || configPath.startsWith("/dev/shm/")
                    || configPath.contains("/Trash/");
        } else {
            return false;
        }
    }

    private static void checkConfigInTempDir() {
        if (SettingsManager.isNewlyCreated() && isConfigInTempDir()
                && !confirmWithCountdown(AlertType.WARNING, i18n("fatal.config_in_temp_dir"), 5)) {
            EntryPoint.exit(0);
        }
    }

    @Override
    public void stop() throws Exception {
        Controllers.onApplicationStop();
        SettingsManager.shutdown();
        LOG.shutdown();
    }

    /// Processes update arguments or initializes and starts the JavaFX application.
    ///
    /// @param args the launcher command-line arguments
    public static void main(String[] args) {
        if (UpdateHandler.processArguments(args)) {
            LOG.shutdown();
            return;
        }

        Thread.setDefaultUncaughtExceptionHandler(CRASH_REPORTER);
        Task.setUncaughtExceptionHandler(new CrashReporter(false));

        try {
            LOG.info("*** " + Metadata.TITLE + " ***");
            LOG.info("Operating System: " + SystemInfo.CURRENT_OS);
            if (SystemInfo.CURRENT_OS == OperatingSystem.WINDOWS) {
                LOG.info("Processor Identifier: " + System.getenv("PROCESSOR_IDENTIFIER"));
            }
            LOG.info("System Architecture: " + SystemInfo.SYSTEM_ARCH.getDisplayName());
            try {
                LOG.info("Process PID: " + ProcessHandle.current().pid());
            } catch (UnsupportedOperationException ignored) {
            }
            LOG.info("Native Encoding: " + SystemInfo.NATIVE_CHARSET);
            LOG.info("JNU Encoding: " + System.getProperty("sun.jnu.encoding"));
            if (SystemInfo.CODE_PAGE >= 0) {
                LOG.info("Code Page: " + SystemInfo.CODE_PAGE);
            }
            LOG.info("Time Zone: " + ZoneId.systemDefault());
            LOG.info("Java Architecture: " + SystemInfo.CURRENT_ARCH.getDisplayName());
            LOG.info("Java Version: " + System.getProperty("java.version") + ", " + System.getProperty("java.vendor"));
            LOG.info("Java VM Version: " + System.getProperty("java.vm.name") + " (" + System.getProperty("java.vm.info") + "), " + System.getProperty("java.vm.vendor"));
            LOG.info("Java Home: " + System.getProperty("java.home"));
            LOG.info("Current Directory: " + Metadata.CURRENT_DIRECTORY);
            LOG.info("HMCL User Home: " + Metadata.HMCL_USER_HOME);
            LOG.info("HMCL Local Home: " + Metadata.HMCL_LOCAL_HOME);
            LOG.info("HMCL Jar Path: " + Objects.requireNonNullElse(JarUtils.thisJarPath(), "Not Found"));
            LOG.info("HMCL Log File: " + Objects.requireNonNullElse(LOG.getLogFile(), "In Memory"));
            LOG.info("JVM Max Memory: " + MEGABYTES.formatBytes(Runtime.getRuntime().maxMemory()));
            try {
                StringJoiner collectors = new StringJoiner(", ").setEmptyValue("Unknown");
                for (GarbageCollectorMXBean collector : ManagementFactory.getGarbageCollectorMXBeans()) {
                    collectors.add(collector.getName());
                }
                LOG.info("JVM Garbage Collectors: " + collectors);

                for (MemoryPoolMXBean bean : ManagementFactory.getMemoryPoolMXBeans()) {
                    if ("Metaspace".equals(bean.getName())) {
                        long bytes = bean.getUsage().getUsed();
                        LOG.info("Metaspace: " + MEGABYTES.formatBytes(bytes));
                        break;
                    }
                }
            } catch (NoClassDefFoundError ignored) {
            }
            LOG.info("Native Backend: " + (NativeUtils.USE_JNA ? "JNA" : "None"));
            if (SystemInfo.isXdgPreferred()) {
                LOG.info("XDG Session Type: " + System.getenv("XDG_SESSION_TYPE"));
                LOG.info("XDG Current Desktop: " + System.getenv("XDG_CURRENT_DESKTOP"));
            }

            @Nullable Boolean isRoot = isRootUser();
            LOG.info("Administrator User: " + (isRoot == null ? "Unknown" : isRoot.toString()));

            LOG.info("Zlib Compatible: " + ZlibUtils.IS_ZLIB_COMPATIBLE);

            Lang.thread(() -> {
                StringBuilder builder = new StringBuilder("System Info:");
                builder.append("\n - Operating System: ").append(SystemInfo.getOperatingSystemDescription());

                @Nullable DeviceInfo deviceInfo = SystemInfo.getDeviceInfo();
                if (deviceInfo != null) {
                    builder.append("\n - Device: ").append(deviceInfo.name());
                    if (deviceInfo instanceof MacDeviceInfo macDeviceInfo) {
                        @Nullable String modelIdentifier = macDeviceInfo.modelIdentifier();
                        if (modelIdentifier != null && !modelIdentifier.isBlank() && !modelIdentifier.equals(deviceInfo.name()))
                            builder.append(" (").append(modelIdentifier).append(')');
                    }
                }

                // CPU
                @Unmodifiable List<CentralProcessor> processors = SystemInfo.getCentralProcessors();
                for (int i = 0; i < processors.size(); i++) {
                    builder.append("\n - CPU");
                    if (processors.size() > 1)
                        builder.append(' ').append(i + 1);
                    builder.append(": ").append(processors.get(i));
                }

                // Graphics Card
                @Unmodifiable List<GraphicsCard> graphicsCards = SystemInfo.getGraphicsCards();
                if (graphicsCards.isEmpty())
                    builder.append("\n - GPU: Not Found");
                else if (graphicsCards.size() == 1)
                    builder.append("\n - GPU: ").append(graphicsCards.get(0));
                else {
                    int index = 1;
                    for (GraphicsCard graphicsCard : graphicsCards) {
                        builder.append("\n - GPU ").append(index++).append(": ").append(graphicsCard);
                    }
                }

                // Memory
                long totalMemorySize = SystemInfo.getTotalMemorySize();
                long usedMemorySize = SystemInfo.getUsedMemorySize();

                builder.append("\n - Memory: ")
                        .append(DataSizeUnit.format(usedMemorySize))
                        .append(" / ")
                        .append(DataSizeUnit.format(totalMemorySize));

                if (totalMemorySize > 0 && usedMemorySize > 0)
                    builder.append(" (").append((int) (((double) usedMemorySize / totalMemorySize) * 100)).append("%)");

                if (SystemInfo.CURRENT_OS == OperatingSystem.WINDOWS) {
                    long pageFileSize = SystemInfo.getTotalPageFileSize();
                    builder.append("\n - Page Files (Current Capacity): ")
                            .append(pageFileSize >= 0 ? DataSizeUnit.format(pageFileSize) : "Unknown");
                    PageFileConfiguration configuration = SystemInfo.getPageFileConfiguration();
                    builder.append(", Configuration: ").append(configuration.mode());
                    if (configuration.mode() == PageFileConfiguration.Mode.MANUAL)
                        builder.append(", Configured Limit: ").append(DataSizeUnit.format(configuration.maximumSize()));
                }

                LOG.info(builder.toString());
            }, "Detection System Information", true);

            try {
                SettingsManager.init();
            } catch (SambaException e) {
                EntryPoint.showWarning(i18n("fatal.samba"));
            } catch (IOException e) {
                LOG.error("Failed to load config", e);
                checkConfigOwner();
                SwingUtils.showErrorDialog(i18n("fatal.config_loading_failure", SettingsManager.localConfigDirectory()));
                EntryPoint.exit(1);
            }

            setupJavaFXVMOptions();
            setupWindowsTaskbar();

            launch(Launcher.class, args);
        } catch (Throwable e) { // Fucking JavaFX will suppress the exception and will break our crash reporter.
            CRASH_REPORTER.uncaughtException(Thread.currentThread(), e);
        }
    }

    public static void stopApplication() {
        LOG.info("Stopping application.\n" + StringUtils.getStackTrace(Thread.currentThread().getStackTrace()));

        runInFX(() -> {
            if (Controllers.getStage() == null)
                return;
            Controllers.getStage().close();
            Schedulers.shutdown();
            Controllers.shutdown();
            Platform.exit();
        });
    }

    public static void stopWithoutPlatform() {
        LOG.info("Stopping application without JavaFX Toolkit.\n" + StringUtils.getStackTrace(Thread.currentThread().getStackTrace()));

        runInFX(() -> {
            if (Controllers.getStage() == null)
                return;
            Controllers.getStage().close();
            Schedulers.shutdown();
            Controllers.shutdown();
            Lang.executeDelayed(System::gc, TimeUnit.SECONDS, 5, true);
        });
    }

    /// Sets the Windows EXE's taskbar identity and checks its implicit shortcut before showing any windows.
    private static void setupWindowsTaskbar() {
        if (SystemInfo.CURRENT_OS != OperatingSystem.WINDOWS)
            return;
        @Nullable Path thisJar = JarUtils.thisJarPath();
        if (thisJar == null || !Files.isRegularFile(thisJar) || !"exe".equalsIgnoreCase(FileUtils.getExtension(thisJar)))
            return;

        try {
            @Nullable Shell32 shell = Shell32.INSTANCE;
            if (shell != null) {
                int hr = shell.SetCurrentProcessExplicitAppUserModelID(new WString(Metadata.WINDOWS_APP_USER_MODEL_ID));
                if (hr < 0) {
                    LOG.warning("Failed to set AppUserModelID, HRESULT=0x" + Integer.toHexString(hr));
                } else {
                    LOG.info("Set AppUserModelID: " + Metadata.WINDOWS_APP_USER_MODEL_ID);
                }
            }
        } catch (Throwable e) {
            LOG.warning("Failed to set AppUserModelID", e);
        }

        try {
            @Nullable Path appData = FileUtils.tryGetPath(System.getenv("APPDATA")).orElse(null);
            if (appData != null) {
                // Explorer uses the Jump List hash of org.jackhuang.hmcl for this subdirectory.
                Path shortcut = appData.resolve("Microsoft/Internet Explorer/Quick Launch/User Pinned/ImplicitAppShortcuts")
                        .resolve("bfabbc38ba9609f7").resolve(Metadata.FULL_NAME + ".lnk");
                removeStaleWindowsShortcut(shortcut);
            }
        } catch (Exception e) {
            LOG.warning("Failed to check the implicit taskbar shortcut", e);
        }
    }

    /// Removes the specified Windows shortcut if its recorded local target or icon file is missing on an accessible volume.
    ///
    /// @param shortcut the path to the Shell link file to check
    /// @throws IOException if an I/O error prevents reading or deleting the shortcut
    static void removeStaleWindowsShortcut(Path shortcut) throws IOException {
        if (!Files.isRegularFile(shortcut))
            return;

        try {
            @Nullable WindowsShellLink link = WindowsShellLink.read(shortcut);
            if (link == null)
                return;

            @Nullable Path missing = findMissingLocalFile(link.localTarget());
            if (missing == null) {
                missing = findMissingLocalFile(link.localIconLocation());
            }
            if (missing != null && Files.deleteIfExists(shortcut)) {
                LOG.info("Removed stale implicit taskbar shortcut referencing missing file " + missing);
            }
        } catch (NoSuchFileException ignored) {
            // The shell creates the shortcut on demand.
        }
    }

    private static @Nullable Path findMissingLocalFile(@Nullable String storedPath) {
        if (storedPath == null)
            return null;
        @Nullable Path path = FileUtils.tryGetPath(storedPath).filter(Path::isAbsolute).orElse(null);
        if (path == null || !Files.notExists(path) || !Files.isDirectory(path.getRoot()))
            return null;
        return path;
    }

    /// Sets JavaFX VM options before the toolkit starts.
    /// On Wayland, the UI scale is auto-detected when the user did not configure one explicitly.
    private static void setupJavaFXVMOptions() {
        if ("true".equalsIgnoreCase(System.getenv("HMCL_FORCE_GPU"))) {
            LOG.info("HMCL_FORCE_GPU: true");
            System.getProperties().putIfAbsent("prism.forceGPU", "true");
        }

        setUpAnimationFrameRate:
        {
            if (System.getProperty("javafx.animation.pulse") != null) {
                break setUpAnimationFrameRate;
            }

            String animationFrameRate = System.getenv("HMCL_ANIMATION_FRAME_RATE");
            if (animationFrameRate != null) {
                LOG.info("HMCL_ANIMATION_FRAME_RATE: " + animationFrameRate);

                try {
                    int value = Integer.parseInt(animationFrameRate);
                    if (value <= 0)
                        throw new NumberFormatException(animationFrameRate);

                    if (value != 60)
                        System.setProperty("javafx.animation.pulse", animationFrameRate);
                } catch (NumberFormatException e) {
                    LOG.warning("Invalid animation frame rate: " + animationFrameRate);
                }
                break setUpAnimationFrameRate;
            }

            // To avoid prematurely loading FXUtils, we only check if animationDisabled has been explicitly set to true
            if (Boolean.TRUE.equals(settings().animationDisabledProperty().get()))
                break setUpAnimationFrameRate;

            if (SystemInfo.CURRENT_OS == OperatingSystem.WINDOWS) {
                if (NativeUtils.USE_JNA && Gdi32.INSTANCE != null && User32.INSTANCE != null) {
                    @Nullable Pointer pointer = User32.INSTANCE.GetDC(Pointer.NULL);
                    if (pointer != null) {
                        try {
                            int refreshRate = Gdi32.INSTANCE.GetDeviceCaps(pointer, Gdi32.VREFRESH);

                            if (refreshRate > 0) {
                                LOG.info("Detected refresh rate: " + refreshRate + "Hz");

                                if (refreshRate >= 90) {
                                    System.getProperties().putIfAbsent("javafx.animation.pulse", String.valueOf(refreshRate));
                                }
                            }
                        } finally {
                            User32.INSTANCE.ReleaseDC(Pointer.NULL, pointer);
                        }
                    }
                }
            }
        }

        float uiScaleLowerBound;
        float uiScaleUpperBound;

        if (SystemInfo.CURRENT_OS == OperatingSystem.WINDOWS) {
            // JavaFX behavior may be abnormal when the DPI scaling factor is too high
            uiScaleLowerBound = 0.25f;
            uiScaleUpperBound = 4f;
        } else {
            uiScaleLowerBound = 0.01f;
            uiScaleUpperBound = 10f;
        }

        String uiScale = System.getProperty("hmcl.uiScale", System.getenv("HMCL_UI_SCALE"));

        float scaleValue = Float.NaN;
        if (uiScale != null && !(uiScale = uiScale.trim()).isEmpty()) {
            LOG.info("HMCL_UI_SCALE: " + uiScale);

            try {
                if (uiScale.endsWith("%")) {
                    scaleValue = Integer.parseInt(uiScale.substring(0, uiScale.length() - 1)) / 100.0f;
                } else if (uiScale.endsWith("dpi") || uiScale.endsWith("DPI")) {
                    scaleValue = Integer.parseInt(uiScale.substring(0, uiScale.length() - 3)) / 96.0f;
                } else {
                    scaleValue = Float.parseFloat(uiScale);
                }
            } catch (Throwable e) {
                LOG.warning("Invalid UI scale: " + uiScale);
            }
        } else if (SystemInfo.isXdgPreferred()) {
            String xdgSessionType = Objects.requireNonNullElse(System.getenv("XDG_SESSION_TYPE"), "");
            String xdgCurrentDesktop = Objects.requireNonNullElse(System.getenv("XDG_CURRENT_DESKTOP"), "");

            if ("wayland".equals(xdgSessionType)
                    && StringUtils.startsWithIgnoreCase(xdgCurrentDesktop, "KDE")) {
                try {
                    @Nullable Path xrdb = SystemUtils.which("xrdb");
                    @Nullable String xftDpi = xrdb != null ? SystemUtils.run(List.of(FileUtils.getAbsolutePath(xrdb), "-query"), inputStream -> {
                        @Nullable String dpiLine;

                        try (var reader = new InputStreamReader(inputStream, SystemInfo.NATIVE_CHARSET);
                             BufferedReader bufferedReader = new BufferedReader(reader);
                             Stream<String> lines = bufferedReader.lines()) {
                            dpiLine = lines.filter(line -> line.trim().startsWith("Xft.dpi:"))
                                    .findFirst().orElse(null);
                        }

                        return dpiLine != null
                                ? dpiLine.substring("Xft.dpi:".length()).trim()
                                : null;
                    }, java.time.Duration.ofSeconds(1)) : null;

                    if (xftDpi != null) {
                        float dpiValue = Float.parseFloat(xftDpi);
                        float scale = dpiValue / 96f;

                        if (scale > 1 && scale <= 10) {
                            LOG.info("Detected Xft.dpi: %s (%.1fx)".formatted(dpiValue, scale));
                            scaleValue = scale;
                            uiScale = Float.toString(scale);
                        }
                    }
                } catch (Exception e) {
                    LOG.warning("Failed to read Xft.dpi from xrdb", e);
                }
            }
        }

        if (Float.isFinite(scaleValue)) {
            if (scaleValue >= uiScaleLowerBound && scaleValue <= uiScaleUpperBound) {
                if (SystemInfo.CURRENT_OS == OperatingSystem.WINDOWS) {
                    System.getProperties().putIfAbsent("glass.win.uiScale", uiScale);
                } else if (SystemInfo.CURRENT_OS == OperatingSystem.MACOS) {
                    LOG.warning("macOS does not support setting UI scale, so it will be ignored");
                } else {
                    System.getProperties().putIfAbsent("glass.gtk.uiScale", uiScale);
                }
            } else {
                LOG.warning("UI scale out of range: " + uiScale);
            }
        }
    }

    private static void checkConfigOwner() {
        if (SystemInfo.CURRENT_OS == OperatingSystem.WINDOWS)
            return;

        String userName = System.getProperty("user.name");
        Path configDirectory = SettingsManager.localConfigDirectory();
        if (!Files.exists(configDirectory)) {
            return;
        }

        String owner;
        try {
            owner = Files.getOwner(configDirectory).getName();
        } catch (IOException ioe) {
            LOG.warning("Failed to get file owner", ioe);
            return;
        }

        if (Files.isWritable(configDirectory) || userName.equals("root") || userName.equals(owner))
            return;

        ArrayList<String> files = new ArrayList<>();
        files.add(configDirectory.toString());
        if (Files.exists(Metadata.HMCL_USER_HOME))
            files.add(Metadata.HMCL_USER_HOME.toString());

        Path mcDir = Paths.get(".minecraft").toAbsolutePath().normalize();
        if (Files.exists(mcDir))
            files.add(mcDir.toString());

        String command = new CommandBuilder().addAll("sudo", "chown", "-R", userName).addAll(files).toString();
        SwingUtils.initLookAndFeel();

        Object[] options = {i18n("button.copy_and_exit"), i18n("button.cancel")};
        int result = JOptionPane.showOptionDialog(null,
                i18n("fatal.config_loading_failure.unix", owner, command),
                i18n("message.error"),
                JOptionPane.DEFAULT_OPTION,
                JOptionPane.ERROR_MESSAGE,
                null,
                options,
                options[0]);

        if (result == 0) {
            try {
                Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(command), null);
            } catch (Throwable e) {
                LOG.warning("Failed to copy command to clipboard", e);
            }
        }
        EntryPoint.exit(1);
    }

    private static @Nullable Boolean isRootUser() {
        switch (SystemInfo.CURRENT_OS) {
            case WINDOWS -> {
                @Nullable BasicWinReg reg = BasicWinReg.getInstance();

                if (reg == null)
                    return null;
                try {
                    return reg.exists(WinRegRoot.HKEY_USERS, "S-1-5-19");
                } catch (Exception e) {
                    LOG.warning("Failed to check Windows administrator privileges", e);
                    return null;
                }
            }
            case LINUX -> {
                Path selfStatus = Paths.get("/proc/self/status");
                if (Files.exists(selfStatus)) {
                    try (var reader = Files.newBufferedReader(selfStatus)) {
                        @Nullable String line;
                        while ((line = reader.readLine()) != null) {
                            if (line.startsWith("Uid:")) {
                                String[] parts = line.split("\t");
                                if (parts.length >= 3) {
                                    String uid = parts[2].trim();
                                    return "0".equals(uid);
                                }
                            }
                        }
                    } catch (Exception e) {
                        LOG.warning("Failed to read " + selfStatus, e);
                    }
                }
            }
            case MACOS -> {
                if (NativeUtils.USE_JNA) {
                    LibSystem libSystem = LibSystem.INSTANCE;
                    if (libSystem != null) {
                        try {
                            return libSystem.geteuid() == 0;
                        } catch (Throwable e) {
                            LOG.warning("Failed to check macOS root privileges", e);
                            return null;
                        }
                    }
                }
            }
        }

        if (SystemInfo.CURRENT_OS.isUnixLike()) {
            @Nullable Path id = SystemUtils.which("id");
            if (id != null) {
                try {
                    return "0".equals(SystemUtils.run(id.toString(), "-u").trim());
                } catch (Exception e) {
                    LOG.warning("Failed to run id -u", e);
                    return null;
                }
            }
        }

        return null;
    }

    public static final CrashReporter CRASH_REPORTER = new CrashReporter(true);
}
