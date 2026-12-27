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

import java.io.IOException;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.Consumer;

import static org.jackhuang.hmcl.ui.FXUtils.onEscPressed;
import static org.jackhuang.hmcl.util.i18n.I18n.i18n;

public final class ModInstallDialog extends JFXDialogLayout {
    private Optional<Task<?>> background = Optional.empty();

    static void open(DownloadProvider provider, HMCLGameRepository repository, GameInstanceID instanceId,
                     RemoteAddon addon, RemoteAddon.Version version) {
        open(provider, repository, instanceId, addon, version, List.of(), List.of(), Optional.empty());
    }

    public static void open(DownloadProvider provider, HMCLGameRepository repository, GameInstanceID instanceId,
                            RemoteAddon addon, RemoteAddon.Version version, List<RemoteAddon.Version> knownVersions,
                            List<Node> details, Optional<Runnable> saveAs) {
        Optional<HMCLGameInstance> instance = Optional.ofNullable(instanceId)
                .map(repository::findInstance);
        if (instance.isEmpty()) {
            Controllers.dialog(i18n("mods.install.select_instance"));
            return;
        }
        Controllers.dialog(new ModInstallDialog(provider, instance.orElseThrow(), addon, version, knownVersions, details, saveAs));
    }

    private ModInstallDialog(DownloadProvider provider, HMCLGameInstance instance,
                             RemoteAddon addon, RemoteAddon.Version version, List<RemoteAddon.Version> knownVersions,
                             List<Node> details, Optional<Runnable> saveAs) {
        Label heading = new Label(i18n("mods.install.title", addon.title()));
        heading.setWrapText(true);
        setHeading(heading);
        prefWidthProperty().bind(Controllers.getDecorator().contentWidthProperty().multiply(0.68));

        Label target = new Label(instance.getId().id() + " · Minecraft " + instance.getVersion());
        target.setWrapText(true);
        Label status = new Label();
        status.setWrapText(true);
        ComponentList entries = new ComponentList();
        entries.getStyleClass().add("mod-install-list");
        ScrollPane scroll = new ScrollPane(entries);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        FXUtils.setOverflowHidden(scroll, 8);
        scroll.prefViewportHeightProperty().bind(Bindings.min(entries.heightProperty(),
                Controllers.getDecorator().contentHeightProperty().multiply(0.46)));
        ScrollUtils.installSmoothScrolling(scroll);

        SpinnerPane spinner = new SpinnerPane();
        spinner.setContent(scroll);
        VBox.setVgrow(spinner, Priority.ALWAYS);
        JFXButton install = new JFXButton(i18n("button.install"));
        install.getStyleClass().add("dialog-accept");
        install.setDisable(true);
        JFXButton installAll = new JFXButton(i18n("mods.install.all"));
        installAll.getStyleClass().add("dialog-accept");
        installAll.setVisible(false);
        installAll.managedProperty().bind(installAll.visibleProperty());
        JFXButton cancel = new JFXButton(i18n("button.cancel"));
        cancel.getStyleClass().add("dialog-cancel");
        cancel.setOnAction(event -> close());
        setActions(install, installAll, cancel);
        onEscPressed(this, cancel::fire);

        FlowPane links = new FlowPane();
        links.setAlignment(Pos.CENTER_LEFT);
        links.getChildren().addAll(details);
        saveAs.ifPresent(action -> {
            Hyperlink save = new Hyperlink(i18n("button.save_as"));
            save.setGraphic(SVG.DOWNLOAD.createIcon(16));
            save.setOnAction(event -> {
                close();
                action.run();
            });
            links.getChildren().add(save);
        });

        VBox body = new VBox(6, target);
        if (!links.getChildren().isEmpty())
            body.getChildren().add(links);
        body.getChildren().addAll(status, spinner);
        body.setPadding(new Insets(4, 0, 4, 0));
        setBody(body);

        Runnable load = () -> {
            status.setText(i18n("mods.install.resolving"));
            spinner.setLoading(true);
            var planning = RemoteModInstall.plan(provider, instance, addon, version, knownVersions)
                    .whenCompleteAsync(Schedulers.javafx(), (result, failure) -> {
                        spinner.setLoading(false);
                        if (isCancelled(failure))
                            return;
                        if (failure != null) {
                            status.setText(message(failure));
                            spinner.setFailedReason(i18n("download.failed.refresh"));
                            return;
                        }
                        var plan = Objects.requireNonNull(result);
                        spinner.setFailedReason(null);
                        List<Task<Void>> metadata = new ArrayList<>();
                        for (var entry : plan.entries()) {
                            ImageContainer icon = new ImageContainer(36);
                            TwoLineListItem row = createRow(entry.title(), icon);
                            row.setSubtitle(entry.version().file().filename());
                            if (entry.installedFile().isPresent())
                                row.addTag(i18n("mods.install.installed"));
                            entries.getContent().add(row);
                            if (entry.version() == version) {
                                showMetadata(row, icon, addon);
                            } else {
                                var dependency = RemoteAddon.Dependency.ofGeneral(RemoteAddon.DependencyType.REQUIRED,
                                        entry.version().source(), entry.version().projectId());
                                metadata.add(loadMetadata(provider, dependency, info -> showMetadata(row, icon, info)));
                            }
                        }
                        var choices = new LinkedHashMap<RemoteAddon.Dependency, JFXCheckBox>();
                        if (!plan.optionalDependencies().isEmpty())
                            entries.getContent().add(ComponentList.createComponentListTitle(i18n("mods.install.optional")));
                        for (var dependency : plan.optionalDependencies()) {
                            String title = Optional.ofNullable(dependency.getId()).or(dependency::getVersionId).orElseThrow();
                            ImageContainer icon = new ImageContainer(36);
                            TwoLineListItem row = createRow(title, icon);
                            JFXCheckBox checkbox = new JFXCheckBox();
                            checkbox.setAccessibleText(title);
                            HBox item = new HBox(10, checkbox, row);
                            item.setAlignment(Pos.CENTER_LEFT);
                            HBox.setHgrow(row, Priority.ALWAYS);
                            choices.put(dependency, checkbox);
                            entries.getContent().add(item);
                            metadata.add(loadMetadata(provider, dependency, info -> {
                                showMetadata(row, icon, info);
                                row.setSubtitle(info.description());
                                checkbox.setAccessibleText(info.title());
                            }));
                        }
                        long count = plan.entries().stream().filter(entry -> entry.installedFile().isEmpty()).count();
                        Runnable updateSelection = () -> {
                            long selected = choices.values().stream().filter(JFXCheckBox::isSelected).count();
                            status.setText(selected == 0
                                    ? i18n(count == 0 ? "mods.install.installed" : "mods.install.summary", count)
                                    : i18n("mods.install.summary_optional", count, selected));
                            install.setDisable(count == 0 && selected == 0);
                        };
                        updateSelection.run();
                        installAll.setVisible(!choices.isEmpty());
                        choices.values().forEach(checkbox -> checkbox.selectedProperty().addListener(ignored -> updateSelection.run()));
                        startBackground(Task.allOf(metadata, 6));
                        Consumer<List<RemoteAddon.Dependency>> submit = optional -> {
                            close();
                            install(provider, instance, plan, addon.title(), optional);
                        };
                        install.setOnAction(event -> submit.accept(choices.entrySet().stream()
                                .filter(choice -> choice.getValue().isSelected()).map(Map.Entry::getKey).toList()));
                        installAll.setOnAction(event -> submit.accept(plan.optionalDependencies()));
                    });
            startBackground(planning);
        };
        spinner.setOnFailedAction(event -> load.run());
        load.run();
    }

    private void startBackground(Task<?> task) {
        background = Optional.of(task);
        task.start();
    }

    private void close() {
        background.ifPresent(Task::cancel);
        fireEvent(new DialogCloseEvent());
    }

    private static Task<Void> loadMetadata(DownloadProvider provider, RemoteAddon.Dependency dependency,
                                           Consumer<RemoteAddon> onLoaded) {
        return Task.<Optional<RemoteAddon>>supplyAsync(Schedulers.io(), () -> {
            try {
                return Optional.of(dependency.load(provider)).filter(addon -> addon != RemoteAddon.BROKEN);
            } catch (IOException ignored) {
                return Optional.empty();
            }
        }).thenAcceptAsync(Schedulers.javafx(), project -> project.ifPresent(onLoaded));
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

    private static void install(DownloadProvider provider, HMCLGameInstance instance, RemoteModInstall.Plan plan,
                                String title, List<RemoteAddon.Dependency> optional) {
        Controllers.taskDialog(RemoteModInstall.install(provider, instance, plan, optional)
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
