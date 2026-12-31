// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.download;

import com.jfoenix.controls.JFXButton;
import com.jfoenix.controls.JFXCheckBox;
import com.jfoenix.controls.JFXDialogLayout;
import javafx.beans.binding.Bindings;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Hyperlink;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.*;
import org.jackhuang.hmcl.addon.RemoteAddon;
import org.jackhuang.hmcl.addon.mod.RemoteModInstall;
import org.jackhuang.hmcl.addon.mod.RemoteModPreview;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.game.GameInstanceID;
import org.jackhuang.hmcl.game.HMCLGameInstance;
import org.jackhuang.hmcl.game.HMCLGameRepository;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.ui.Controllers;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.SVG;
import org.jackhuang.hmcl.ui.ScrollUtils;
import org.jackhuang.hmcl.ui.construct.*;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.TaskCancellationAction;
import org.jackhuang.hmcl.util.i18n.I18n;
import org.jetbrains.annotations.Unmodifiable;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.Consumer;

import static org.jackhuang.hmcl.ui.FXUtils.onEscPressed;
import static org.jackhuang.hmcl.ui.instances.AddonDownloadPage.saveAs;
import static org.jackhuang.hmcl.util.i18n.I18n.i18n;

public final class ModInstallDialog extends JFXDialogLayout {
    private final DownloadProvider provider;
    private final HMCLGameInstance instance;
    private final RemoteAddon addon;
    private final RemoteAddon.Version version;
    private final Optional<String> gameVersion;
    private final Label status = new Label();
    private final Label compatibilityWarning = new Label();
    private final SpinnerPane spinner = new SpinnerPane();
    private final ComponentList entries = new ComponentList();
    private final ComponentList options = new ComponentList();
    private final JFXButton install = new JFXButton(i18n("button.install"));
    private final JFXButton selectAll = new JFXButton(i18n("button.select_all"));
    private final Map<RemoteAddon.Dependency, JFXCheckBox> choices = new LinkedHashMap<>();
    private Task<?> planning;
    private Task<?> previewMetadata;
    private Task<?> optionMetadata;
    private long planningRevision;
    private boolean selectingAll;

    static void open(DownloadProvider provider, HMCLGameRepository repository, GameInstanceID instanceId,
                     RemoteAddon addon, RemoteAddon.Version version) {
        open(provider, HMCLGameInstance.Optional.of(repository, instanceId), addon, version, Optional.empty(), List.of());
    }

    public static void open(DownloadProvider provider, HMCLGameInstance.Optional instanceReference,
                            RemoteAddon addon, RemoteAddon.Version version, Optional<String> gameVersion, List<Node> details) {
        var instance = instanceReference.instance();
        if (instance == null) {
            Controllers.dialog(i18n("mods.install.select_instance"));
            return;
        }
        Controllers.dialog(new ModInstallDialog(provider, instance, addon, version, gameVersion, details));
    }

    private ModInstallDialog(DownloadProvider provider, HMCLGameInstance instance,
                             RemoteAddon addon, RemoteAddon.Version version, Optional<String> gameVersion, List<Node> details) {
        this.provider = provider;
        this.instance = instance;
        this.addon = addon;
        this.version = version;
        this.gameVersion = RemoteModInstall.targetGameVersion(version, gameVersion);

        Label heading = new Label(i18n("mods.install.title", addon.title()));
        heading.setWrapText(true);
        setHeading(heading);
        prefWidthProperty().bind(Controllers.getDecorator().contentWidthProperty().multiply(0.68));

        Label target = new Label(instance.getId().id() + " · Minecraft " + instance.getVersion());
        target.setWrapText(true);
        status.setWrapText(true);
        compatibilityWarning.setText(i18n("mods.install.incompatible", addon.title()));
        compatibilityWarning.setWrapText(true);
        compatibilityWarning.setVisible(!version.gameVersions().isEmpty()
                && !version.gameVersions().contains(instance.getVersion().toString()));
        compatibilityWarning.managedProperty().bind(compatibilityWarning.visibleProperty());
        entries.getStyleClass().add("mod-install-list");
        options.getStyleClass().add("mod-install-list");
        VBox lists = new VBox(entries, options);
        ScrollPane scroll = new ScrollPane(lists);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        FXUtils.setOverflowHidden(scroll, 8);
        scroll.prefViewportHeightProperty().bind(Bindings.min(lists.heightProperty(),
                Controllers.getDecorator().contentHeightProperty().multiply(0.46)));
        ScrollUtils.installSmoothScrolling(scroll);

        spinner.setContent(scroll);
        VBox.setVgrow(spinner, Priority.ALWAYS);
        install.getStyleClass().add("dialog-accept");
        install.setDisable(true);
        selectAll.setVisible(false);
        selectAll.managedProperty().bind(selectAll.visibleProperty());
        JFXButton cancel = new JFXButton(i18n("button.cancel"));
        cancel.getStyleClass().add("dialog-cancel");
        cancel.setOnAction(event -> close());
        setActions(install, selectAll, cancel);
        onEscPressed(this, cancel::fire);

        FlowPane links = new FlowPane();
        links.setAlignment(Pos.CENTER_LEFT);
        links.getChildren().addAll(details);
        Hyperlink save = new Hyperlink(i18n("button.save_as"));
        save.setGraphic(SVG.DOWNLOAD.createIcon(16));
        save.setOnAction(event -> {
            close();
            saveAs(version);
        });
        links.getChildren().add(save);

        VBox body = new VBox(6, target, links, compatibilityWarning, status, spinner);
        body.setPadding(new Insets(4, 0, 4, 0));
        setBody(body);

        spinner.setOnFailedAction(event -> loadInitialPlan());
        loadInitialPlan();
    }

    private void loadInitialPlan() {
        spinner.setLoading(true);
        resolve(RemoteModPreview.plan(provider, instance, addon, version, gameVersion, List.of()), plan -> {
            populateOptions(plan.optionalDependencies());
            showPreview(plan);
        }, failure -> spinner.setFailedReason(i18n("download.failed.refresh")));
    }

    private void populateOptions(List<RemoteAddon.Dependency> dependencies) {
        if (dependencies.isEmpty())
            return;

        options.getContent().add(ComponentList.createComponentListTitle(i18n("mods.install.optional")));
        List<Task<Void>> metadata = new ArrayList<>();
        for (var dependency : dependencies) {
            String title = Optional.ofNullable(dependency.getId()).or(dependency::getVersionId).orElseThrow();
            ImageContainer icon = new ImageContainer(36);
            TwoLineListItem row = createRow(title, icon);
            JFXCheckBox checkbox = new JFXCheckBox();
            checkbox.setAccessibleText(title);
            HBox item = new HBox(10, checkbox, row);
            item.setAlignment(Pos.CENTER_LEFT);
            HBox.setHgrow(row, Priority.ALWAYS);
            choices.put(dependency, checkbox);
            options.getContent().add(item);
            metadata.add(loadMetadata(provider, dependency, info -> {
                showMetadata(row, icon, info);
                row.setSubtitle(info.description());
                checkbox.setAccessibleText(info.title());
            }));
            checkbox.selectedProperty().addListener(ignored -> {
                if (!selectingAll)
                    updateSelection();
            });
        }
        selectAll.setVisible(true);
        selectAll.setOnAction(event -> {
            selectingAll = true;
            choices.values().forEach(checkbox -> checkbox.setSelected(true));
            selectingAll = false;
            updateSelection();
        });
        optionMetadata = Task.allOf(metadata, 6);
        optionMetadata.start();
    }

    private void updateSelection() {
        @Unmodifiable List<RemoteAddon.Dependency> optional = choices.entrySet().stream()
                .filter(choice -> choice.getValue().isSelected()).map(Map.Entry::getKey).toList();
        selectAll.setDisable(optional.size() == choices.size());
        resolve(RemoteModPreview.plan(provider, instance, addon, version, gameVersion, optional), this::showPreview,
                failure -> entries.getContent().clear());
    }

    private void resolve(Task<RemoteModInstall.Plan> task, Consumer<RemoteModInstall.Plan> onResolved,
                         Consumer<Throwable> onFailure) {
        long revision = ++planningRevision;
        if (planning != null)
            planning.cancel();
        if (previewMetadata != null)
            previewMetadata.cancel();
        install.setDisable(true);
        install.setOnAction(null);
        status.setText(i18n("mods.install.resolving"));
        planning = task.whenCompleteAsync(Schedulers.javafx(), (result, failure) -> {
            if (revision != planningRevision)
                return;
            planning = null;
            if (isCancelled(failure))
                return;
            if (failure != null) {
                status.setText(message(failure));
                onFailure.accept(failure);
            } else {
                spinner.setFailedReason(null);
                onResolved.accept(Objects.requireNonNull(result));
            }
            spinner.setLoading(false);
        });
        planning.start();
    }

    private void showPreview(RemoteModInstall.Plan plan) {
        compatibilityWarning.setVisible(!plan.instanceCompatible());
        List<Node> rows = new ArrayList<>();
        List<Task<Void>> metadata = new ArrayList<>();
        var root = plan.entries().get(0);
        for (var entry : plan.entries()) {
            ImageContainer icon = new ImageContainer(36);
            TwoLineListItem row = createRow(entry.title(), icon);
            String filename = entry.installedFile().map(path -> path.getFileName().toString())
                    .orElse(entry.version().file().filename());
            String versionNumber = entry.version().version();
            row.setSubtitle(StringUtils.isNotBlank(versionNumber) && !versionNumber.equals(filename)
                    ? versionNumber + " · " + filename : filename);
            if (entry.installedFile().isPresent())
                row.addTag(i18n("mods.install.installed"));
            rows.add(row);
            if (entry == root) {
                showMetadata(row, icon, addon);
            } else {
                metadata.add(loadMetadata(provider, RemoteModPreview.dependencyOf(entry), info -> showMetadata(row, icon, info)));
            }
        }
        entries.getContent().setAll(rows);
        long count = plan.entries().stream().filter(entry -> entry.installedFile().isEmpty()).count();
        status.setText(i18n(count == 0 ? "mods.install.installed" : "mods.install.summary", count));
        install.setDisable(count == 0);
        install.setOnAction(event -> {
            close();
            install(provider, plan, addon.title());
        });
        previewMetadata = Task.allOf(metadata, 6);
        previewMetadata.start();
    }

    private void close() {
        planningRevision++;
        if (planning != null)
            planning.cancel();
        if (previewMetadata != null)
            previewMetadata.cancel();
        if (optionMetadata != null)
            optionMetadata.cancel();
        fireEvent(new DialogCloseEvent());
    }

    private static Task<Void> loadMetadata(DownloadProvider provider, RemoteAddon.Dependency dependency,
                                           Consumer<RemoteAddon> onLoaded) {
        return RemoteModPreview.dependencyMetadata(provider, dependency)
                .thenAcceptAsync(Schedulers.javafx(), project -> project.ifPresent(onLoaded));
    }

    private static TwoLineListItem createRow(String title, ImageContainer icon) {
        TwoLineListItem row = new TwoLineListItem();
        row.setTitle(title);
        var fallback = SVG.EXTENSION.createIcon(20);
        fallback.visibleProperty().bind(icon.imageProperty().isNull());
        StackPane graphic = new StackPane(fallback, icon);
        row.setLeading(graphic);
        TwoLineListItem.setMargin(graphic, new Insets(0, 10, 0, 0));
        return row;
    }

    private static void showMetadata(TwoLineListItem row, ImageContainer icon, RemoteAddon addon) {
        row.setTitle(addon.title());
        if (StringUtils.isNotBlank(addon.iconUrl()))
            icon.imageProperty().bind(FXUtils.newRemoteImage(addon.iconUrl(), 72, 72, true, true));
    }

    private static void install(DownloadProvider provider, RemoteModInstall.Plan plan, String title) {
        Controllers.taskDialog(RemoteModInstall.install(provider, plan)
                .whenCompleteAsync(Schedulers.javafx(), (result, failure) -> {
                    if (failure == null) {
                        Controllers.showToast(i18n("install.success"));
                    } else if (!isCancelled(failure)) {
                        Controllers.dialog(message(failure), i18n("install.failed"), MessageDialogPane.MessageType.ERROR);
                    }
                }), i18n("mods.install.title", title), TaskCancellationAction.NORMAL);
    }

    private static boolean isCancelled(Throwable failure) {
        return failure instanceof CancellationException || failure instanceof InterruptedException;
    }

    private static String message(Throwable failure) {
        if (failure instanceof RemoteModInstall.PlanningException error)
            return i18n(error.key(), error.getMessage());
        return I18n.localizeErrorMessage(failure);
    }
}
