// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.main;

import com.jfoenix.controls.JFXButton;
import javafx.beans.InvalidationListener;
import javafx.beans.WeakInvalidationListener;
import javafx.beans.property.ObjectProperty;
import javafx.beans.property.StringProperty;
import javafx.css.PseudoClass;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import org.jackhuang.hmcl.Metadata;
import org.jackhuang.hmcl.PackageInfo;
import org.jackhuang.hmcl.setting.LauncherSettings;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.ui.Controllers;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.SVG;
import org.jackhuang.hmcl.ui.ScrollUtils;
import org.jackhuang.hmcl.ui.construct.*;
import org.jackhuang.hmcl.ui.construct.MessageDialogPane.MessageType;
import org.jackhuang.hmcl.upgrade.*;
import org.jackhuang.hmcl.util.Lang;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.i18n.I18n;
import org.jackhuang.hmcl.util.i18n.SupportedLocale;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.IOUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.tukaani.xz.XZInputStream;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.jackhuang.hmcl.setting.SettingsManager.settings;
import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Displays launcher update, language, and miscellaneous debugging settings.
public final class SettingsPage extends ScrollPane {
    /// Strong reference keeping the weak `UpdateChecker` listener alive while this page exists.
    @SuppressWarnings("FieldCanBeLocal")
    private final @Nullable InvalidationListener updateListener;

    /// Builds the launcher settings page according to the active packaging update policy.
    public SettingsPage() {
        this(settings(), PackageInfo.getCurrent());
    }

    /// Binds the page to the given settings, using standalone update controls when `packageInfo` is `null`.
    SettingsPage(LauncherSettings settings, @Nullable PackageInfo packageInfo) {
        this.setFitToWidth(true);

        VBox rootPane = new VBox(10);
        rootPane.setPadding(new Insets(10));
        this.setContent(rootPane);
        ScrollUtils.installSmoothScrolling(this);

        {
            ComponentList updatePaneList = new ComponentList();
            {
                boolean checkEnabled = packageInfo == null || packageInfo.update().check();
                boolean channelLocked = packageInfo != null && packageInfo.update().channelLocked();
                @Nullable ObjectProperty<UpdateChannel> updateChannel;
                if (packageInfo != null && packageInfo.update().mode() == PackageInfo.UpdateMode.DISABLED) {
                    updateListener = null;
                    updateChannel = null;
                    LinePane disabledPane = new LinePane();
                    disabledPane.setTitle(i18n("update"));
                    disabledPane.setSubtitle(i18n("update.disabled"));
                    updatePaneList.getContent().add(disabledPane);
                } else if (packageInfo != null && packageInfo.update().mode() == PackageInfo.UpdateMode.MANAGED) {
                    updateChannel = null;
                    String baseSubtitle = buildManagedUpdateSubtitle(packageInfo);
                    @Nullable String command = packageInfo.update().command();
                    @Nullable String downloadUrl = packageInfo.update().downloadUrl();

                    LineComponent managedPane;
                    if (command != null) {
                        LinePane pane = new LinePane();
                        JFXButton copyButton = FXUtils.newBorderButton(i18n("button.copy"));
                        copyButton.setOnAction(e -> FXUtils.copyText(command));
                        pane.setRight(copyButton);
                        managedPane = pane;
                    } else if (downloadUrl != null) {
                        managedPane = LineButton.createExternalLinkButton(downloadUrl);
                    } else {
                        managedPane = new LinePane();
                    }
                    managedPane.setTitle(i18n("update"));

                    if (checkEnabled) {
                        StringProperty subtitleProperty = managedPane.subtitleProperty();
                        updateListener = any -> {
                            @Nullable RemoteVersion latest = UpdateChecker.getLatestVersion();
                            if (UpdateChecker.isOutdated() && latest != null) {
                                subtitleProperty.set(baseSubtitle + "\n" + i18n("update.newest_version", latest.version()));
                            } else {
                                subtitleProperty.set(baseSubtitle);
                            }
                        };
                        UpdateChecker.latestVersionProperty().addListener(new WeakInvalidationListener(updateListener));
                        UpdateChecker.outdatedProperty().addListener(new WeakInvalidationListener(updateListener));
                        updateListener.invalidated(null);
                    } else {
                        updateListener = null;
                        managedPane.setSubtitle(baseSubtitle);
                    }

                    updatePaneList.getContent().add(managedPane);
                } else if (packageInfo != null && !checkEnabled) {
                    updateListener = null;
                    updateChannel = null;
                    LineButton downloadPane = LineButton.createExternalLinkButton(packageInfo.update().resolveDownloadUrl());
                    downloadPane.setTitle(i18n("update"));
                    downloadPane.setSubtitle(i18n("update.manual_download"));
                    updatePaneList.getContent().add(downloadPane);
                } else {
                    JFXButton updateButton = FXUtils.newToggleButton4(SVG.UPDATE, 20);
                    updateButton.setOnAction(e -> onUpdate());
                    updateButton.setPadding(Insets.EMPTY);
                    FXUtils.installFastTooltip(updateButton, i18n("update.tooltip"));

                    LineComponent updatePane;
                    if (channelLocked) {
                        LinePane lockedPane = new LinePane();
                        lockedPane.getStyleClass().add("update-pane");
                        lockedPane.setTitle(i18n("update"));

                        Label channelLabel = new Label(i18n("update.channel." + UpdateChannel.getChannel().channelName));
                        channelLabel.getStyleClass().add("trailing-label");
                        HBox trailing = new HBox(LineComponent.SPACING, updateButton, channelLabel);
                        trailing.setAlignment(Pos.CENTER_LEFT);
                        trailing.setPickOnBounds(false);
                        lockedPane.setRight(trailing);

                        updatePane = lockedPane;
                        updateChannel = null;
                    } else {
                        var selectablePane = new UpdateChannelButton(updateButton);
                        updateChannel = selectablePane.valueProperty();
                        selectablePane.setTitle(i18n("update"));
                        selectablePane.setValue(UpdateChannel.getChannel());

                        selectablePane.setNullSafeConverter(channel -> i18n("update.channel." + channel.channelName));
                        selectablePane.setItems(List.of(UpdateChannel.STABLE, UpdateChannel.DEVELOPMENT));
                        selectablePane.setDescriptionConverter(channel -> i18n("update.note." + channel.channelName));
                        updatePane = selectablePane;
                    }

                    final StringProperty lblUpdateSubProperty = updatePane.subtitleProperty();
                    updateListener = any -> {
                        @Nullable RemoteVersion latest = UpdateChecker.getLatestVersion();
                        boolean outdated = UpdateChecker.isOutdated() && latest != null;

                        updateButton.setVisible(outdated);
                        updateButton.setManaged(outdated);
                        updatePane.pseudoClassStateChanged(PseudoClass.getPseudoClass("active"), outdated);

                        if (UpdateChecker.isCheckingUpdate()) {
                            lblUpdateSubProperty.set(i18n("update.checking"));
                        } else if (outdated) {
                            lblUpdateSubProperty.set(i18n("update.newest_version", latest.version()));
                        } else if (UpdateChecker.errorProperty().get() != null) {
                            @Nullable Throwable t = UpdateChecker.errorProperty().get();
                            if (t instanceof SelfVerificationException) {
                                lblUpdateSubProperty.set(i18n("update.unverified"));
                            } else if (t != null) {
                                String msg = t.getClass().getSimpleName() + ": " + t.getLocalizedMessage();
                                lblUpdateSubProperty.set(i18n("update.check_failed", msg));
                            }
                        } else {
                            lblUpdateSubProperty.set(i18n("update.latest"));
                        }
                    };
                    UpdateChecker.latestVersionProperty().addListener(new WeakInvalidationListener(updateListener));
                    UpdateChecker.outdatedProperty().addListener(new WeakInvalidationListener(updateListener));
                    UpdateChecker.checkingUpdateProperty().addListener(new WeakInvalidationListener(updateListener));
                    UpdateChecker.errorProperty().addListener(new WeakInvalidationListener(updateListener));
                    updateListener.invalidated(null);

                    updatePaneList.getContent().add(updatePane);
                }

                if (checkEnabled && !channelLocked) {
                    LineSwitch previewPane = new LineSwitch();
                    previewPane.setTitle(i18n("update.preview"));
                    previewPane.setSubtitle(i18n("update.preview.subtitle"));
                    previewPane.selectedProperty().bindBidirectional(settings.acceptPreviewUpdateProperty());

                    InvalidationListener checkUpdateListener = e -> {
                        UpdateChannel channel = updateChannel != null ? updateChannel.get() : UpdateChannel.getChannel();
                        UpdateChecker.requestCheckUpdate(channel, previewPane.isSelected());
                    };
                    if (updateChannel != null) {
                        updateChannel.addListener(checkUpdateListener);
                    }
                    previewPane.selectedProperty().addListener(checkUpdateListener);
                    updatePaneList.getContent().add(previewPane);
                }

                if (packageInfo == null || packageInfo.update().autoPrompt()) {
                    LineSwitch disableAutoShowUpdateDialogPane = new LineSwitch();
                    disableAutoShowUpdateDialogPane.setTitle(i18n("update.disable_auto_show_update_dialog"));
                    disableAutoShowUpdateDialogPane.setSubtitle(i18n("update.disable_auto_show_update_dialog.subtitle"));
                    disableAutoShowUpdateDialogPane.selectedProperty().bindBidirectional(settings.disableAutoShowUpdateDialogProperty());
                    updatePaneList.getContent().add(disableAutoShowUpdateDialogPane);
                }

                rootPane.getChildren().addAll(ComponentList.createComponentListTitle(i18n("update")), updatePaneList);
            }

            {
                ComponentList languagePaneList = new ComponentList();

                {
                    var chooseLanguagePane = new LineSelectButton<SupportedLocale>();
                    chooseLanguagePane.setTitle(i18n("settings.launcher.language"));
                    chooseLanguagePane.setSubtitle(i18n("settings.take_effect_after_restart"));

                    SupportedLocale currentLocale = I18n.getLocale();
                    chooseLanguagePane.setNullSafeConverter(locale -> {
                        if (locale.isDefault())
                            return locale.getDisplayName(currentLocale);
                        else if (locale.isSameLanguage(currentLocale))
                            return locale.getDisplayName(locale);
                        else
                            return locale.getDisplayName(currentLocale) + " - " + locale.getDisplayName(locale);
                    });
                    chooseLanguagePane.setItems(SupportedLocale.getSupportedLocales());
                    chooseLanguagePane.valueProperty().bindBidirectional(settings.languageProperty());

                    languagePaneList.getContent().add(chooseLanguagePane);

                }

                rootPane.getChildren().addAll(ComponentList.createComponentListTitle(i18n("settings.launcher.language")), languagePaneList);
            }

            {
                ComponentList miscPaneList = new ComponentList();

                {
                    LineSwitch disableAprilFools = new LineSwitch();
                    disableAprilFools.setTitle(i18n("settings.launcher.disable_april_fools"));
                    disableAprilFools.setSubtitle(i18n("settings.take_effect_after_restart"));
                    disableAprilFools.selectedProperty().bindBidirectional(settings.disableAprilFoolsProperty());
                    miscPaneList.getContent().add(disableAprilFools);
                }

                {
                    BorderPane debugPane = new BorderPane();

                    Label left = new Label(i18n("settings.launcher.debug"));
                    BorderPane.setAlignment(left, Pos.CENTER_LEFT);
                    debugPane.setLeft(left);

                    JFXButton openLogFolderButton = new JFXButton(i18n("settings.launcher.launcher_log.reveal"));
                    openLogFolderButton.setOnAction(e -> openLogFolder());
                    openLogFolderButton.getStyleClass().add("jfx-button-border");
                    if (LOG.getLogFile() == null)
                        openLogFolderButton.setDisable(true);

                    SpinnerPane exportLogPane = new SpinnerPane();

                    JFXButton logButton = FXUtils.newBorderButton(i18n("settings.launcher.launcher_log.export"));
                    exportLogPane.setContent(logButton);
                    logButton.setOnAction(e -> {
                        exportLogPane.showSpinner();
                        onExportLogs().whenCompleteAsync((result, exception) -> {
                            exportLogPane.hideSpinner();
                            if (exception == null) {
                                Controllers.dialog(i18n("settings.launcher.launcher_log.export.success", result));
                                FXUtils.showFileInExplorer(result);
                            } else {
                                LOG.warning("Failed to export logs", exception);
                                Controllers.dialog(
                                        i18n("settings.launcher.launcher_log.export.failed") + "\n" + StringUtils.getStackTrace(exception),
                                        null,
                                        MessageType.ERROR
                                );
                            }
                        }, Schedulers.javafx());
                    });

                    HBox buttonBox = new HBox();
                    buttonBox.setSpacing(10);
                    buttonBox.getChildren().addAll(openLogFolderButton, exportLogPane);
                    BorderPane.setAlignment(buttonBox, Pos.CENTER_RIGHT);
                    debugPane.setRight(buttonBox);

                    miscPaneList.getContent().add(debugPane);
                }

                rootPane.getChildren().addAll(ComponentList.createComponentListTitle(i18n("settings.launcher.misc")), miscPaneList);
            }
        }
    }

    private void openLogFolder() {
        FXUtils.openFolder(LOG.getLogFile().getParent());
    }

    /// Builds the subtitle describing an externally managed package and any configured upgrade command.
    private static String buildManagedUpdateSubtitle(PackageInfo packageInfo) {
        String base = packageInfo.distributor() != null && !packageInfo.isFallback()
                ? i18n("update.managed.distributor", packageInfo.distributor())
                : i18n("update.managed");
        @Nullable String command = packageInfo.update().command();
        return command != null
                ? base + "\n" + i18n("update.managed.command", command)
                : base;
    }

    /// Initiates the update flow for the currently discovered latest remote version, if any.
    private void onUpdate() {
        @Nullable RemoteVersion target = UpdateChecker.getLatestVersion();
        if (target == null) {
            return;
        }
        UpdateHandler.updateFrom(target);
    }

    private static String getEntryName(Set<String> entryNames, String name) {
        if (entryNames.add(name)) {
            return name;
        }

        for (long i = 1; ; i++) {
            String newName = name + "." + i;
            if (entryNames.add(newName)) {
                return newName;
            }
        }
    }

    /// This method guarantees to close both `input` and the current zip entry.
    ///
    /// If no exception occurs, this method returns `true`;
    /// If an exception occurs while reading from `input`, this method returns `false`;
    /// If an exception occurs while writing to `output`, this method will throw it as is.
    private static boolean exportLogFile(ZipOutputStream output,
                                         Path file, // For logging
                                         String entryName,
                                         InputStream input,
                                         byte[] buffer) throws IOException {
        //noinspection TryFinallyCanBeTryWithResources
        try {
            output.putNextEntry(new ZipEntry(entryName));
            int read;
            while (true) {
                try {
                    read = input.read(buffer);
                    if (read <= 0)
                        return true;
                } catch (Throwable ex) {
                    LOG.warning("Failed to decompress log file " + file, ex);
                    return false;
                }

                output.write(buffer, 0, read);
            }
        } finally {
            try {
                input.close();
            } catch (Throwable ex) {
                LOG.warning("Failed to close log file " + file, ex);
            }
            output.closeEntry();
        }
    }

    private CompletableFuture<Path> onExportLogs() {
        return CompletableFuture.supplyAsync(Lang.wrap(() -> {
            String nameBase = "hmcl-exported-logs-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH-mm-ss"));
            List<Path> recentLogFiles = LOG.findRecentLogFiles(5);

            Path outputFile;
            if (recentLogFiles.isEmpty()) {
                outputFile = Metadata.CURRENT_DIRECTORY.resolve(nameBase + ".log");

                LOG.info("Exporting latest logs to " + outputFile);
                try (OutputStream output = Files.newOutputStream(outputFile)) {
                    LOG.exportLogs(output);
                }
            } else {
                outputFile = Metadata.CURRENT_DIRECTORY.resolve(nameBase + ".zip");

                LOG.info("Exporting latest logs to " + outputFile);

                byte[] buffer = new byte[IOUtils.DEFAULT_BUFFER_SIZE];
                try (var os = Files.newOutputStream(outputFile);
                     var zos = new ZipOutputStream(os)) {

                    Set<String> entryNames = new HashSet<>();

                    for (Path path : recentLogFiles) {
                        String fileName = FileUtils.getName(path);
                        String extension = StringUtils.substringAfterLast(fileName, '.');

                        if ("gz".equals(extension) || "xz".equals(extension)) {
                            // If an exception occurs while decompressing the input file, we should
                            // ensure the input file and the current zip entry are closed,
                            // then copy the compressed file content as-is into a new entry in the zip file.

                            InputStream input = null;
                            try {
                                input = Files.newInputStream(path);
                                input = "gz".equals(extension)
                                        ? new GZIPInputStream(input)
                                        : new XZInputStream(input);
                            } catch (Throwable ex) {
                                LOG.warning("Failed to open log file " + path, ex);
                                IOUtils.closeQuietly(input, ex);
                                input = null;
                            }

                            String entryName = getEntryName(entryNames, StringUtils.substringBeforeLast(fileName, "."));
                            if (input != null && exportLogFile(zos, path, entryName, input, buffer))
                                continue;
                        }

                        // Copy the log file content as-is into a new entry in the zip file.
                        // If an exception occurs while decompressing the input file, we should
                        // ensure the input file and the current zip entry are closed.

                        InputStream input;
                        try {
                            input = Files.newInputStream(path);
                        } catch (Throwable ex) {
                            LOG.warning("Failed to open log file " + path, ex);
                            continue;
                        }

                        exportLogFile(zos, path, getEntryName(entryNames, fileName), input, buffer);
                    }

                    zos.putNextEntry(new ZipEntry(getEntryName(entryNames, "hmcl-latest.log")));
                    LOG.exportLogs(zos);
                    zos.closeEntry();
                }
            }

            return outputFile;
        }), Schedulers.io());
    }

    /// Combines an independent update action with the channel selector's existing trailing content.
    @NotNullByDefault
    private static final class UpdateChannelButton extends LineSelectButton<UpdateChannel> {
        /// Creates a channel selector with the supplied action before its value and dropdown icon.
        private UpdateChannelButton(Node updateButton) {
            getStyleClass().add("update-pane");
            Node selection = Objects.requireNonNull(container.getTrailing());
            setTrailing(null);
            setMargin(selection, null);
            HBox trailing = new HBox(SPACING, updateButton, selection);
            trailing.setAlignment(Pos.CENTER_LEFT);
            trailing.setPickOnBounds(false);
            setTrailing(trailing);
        }
    }
}
