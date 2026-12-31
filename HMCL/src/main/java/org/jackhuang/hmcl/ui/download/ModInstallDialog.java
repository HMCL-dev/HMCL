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
    private final ComponentList options = new ComponentList();
    private final Hyperlink retry = new Hyperlink(i18n("button.refresh"));
    private final JFXButton install = new JFXButton(i18n("button.install"));
    private final JFXButton selectAll = new JFXButton(i18n("button.select_all"));
    private final Map<RemoteAddon.Dependency, JFXCheckBox> choices = new LinkedHashMap<>();
    private final Set<RemoteAddon.Dependency> selectedOptional = new LinkedHashSet<>();
    private final Set<RemoteAddon.Dependency> skippedRequired = new HashSet<>();
    private @Unmodifiable List<RemoteAddon.Dependency> requiredChoices = List.of();
    private final Set<RemoteAddon.Dependency> optionalChoices = new LinkedHashSet<>();
    private Task<?> planning;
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
        status.visibleProperty().bind(status.textProperty().isNotEmpty());
        status.managedProperty().bind(status.visibleProperty());
        compatibilityWarning.setText(i18n("mods.install.incompatible", addon.title()));
        compatibilityWarning.setWrapText(true);
        compatibilityWarning.setVisible(!version.gameVersions().isEmpty()
                && !version.gameVersions().contains(instance.getVersion().toString()));
        compatibilityWarning.managedProperty().bind(compatibilityWarning.visibleProperty());
        options.getStyleClass().add("mod-install-list");
        ScrollPane scroll = new ScrollPane(options);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        scroll.visibleProperty().bind(Bindings.isNotEmpty(options.getContent()));
        scroll.managedProperty().bind(scroll.visibleProperty());
        FXUtils.setOverflowHidden(scroll, 8);
        scroll.prefViewportHeightProperty().bind(Bindings.min(options.heightProperty(),
                Controllers.getDecorator().contentHeightProperty().multiply(0.46)));
        ScrollUtils.installSmoothScrolling(scroll);

        VBox.setVgrow(scroll, Priority.ALWAYS);
        install.getStyleClass().add("dialog-accept");
        install.setDisable(true);
        selectAll.setVisible(false);
        selectAll.managedProperty().bind(selectAll.visibleProperty());
        selectAll.setOnAction(event -> {
            selectingAll = true;
            skippedRequired.clear();
            choices.keySet().stream().filter(dependency -> dependency.getType() == RemoteAddon.DependencyType.OPTIONAL)
                    .forEach(selectedOptional::add);
            choices.values().forEach(checkbox -> checkbox.setSelected(true));
            selectingAll = false;
            updateSelection();
        });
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

        retry.setVisible(false);
        retry.managedProperty().bind(retry.visibleProperty());
        retry.setOnAction(event -> updateSelection());
        VBox body = new VBox(6, target, links, compatibilityWarning, status, scroll, retry);
        body.setPadding(new Insets(4, 0, 4, 0));
        setBody(body);

        showChoices(RemoteModInstall.declaredRequiredDependencies(version), List.of(), List.of());
        updateSelection();
    }

    private void showChoices(@Unmodifiable List<RemoteAddon.Dependency> required,
                             @Unmodifiable List<RemoteAddon.Dependency> optional,
                             @Unmodifiable List<RemoteModInstall.Entry> files) {
        optionalChoices.addAll(optional);
        requiredChoices = required;
        if (optionMetadata != null)
            optionMetadata.cancel();
        choices.clear();
        options.getContent().clear();
        List<Task<Void>> metadata = new ArrayList<>();
        addChoices("addon.dependency.required", requiredChoices, true, files, metadata);
        @Unmodifiable List<RemoteAddon.Dependency> visibleOptional = optionalChoices.stream()
                .filter(dependency -> !requiredChoices.contains(RemoteModInstall.requiredChoice(dependency))).toList();
        addChoices("mods.install.optional", visibleOptional, false, files, metadata);
        updateChoiceStatus();
        optionMetadata = Task.allOf(metadata, 6);
        optionMetadata.start();
    }

    private void addChoices(String titleKey, Collection<RemoteAddon.Dependency> dependencies,
                            boolean required, @Unmodifiable List<RemoteModInstall.Entry> files, List<Task<Void>> metadata) {
        if (dependencies.isEmpty())
            return;

        if (required) {
            Label heading = new Label(i18n(titleKey));
            heading.setWrapText(true);
            heading.setPadding(new Insets(0, 8, 0, 8));
            options.getContent().add(heading);
        } else {
            options.getContent().add(ComponentList.createComponentListTitle(i18n(titleKey)));
        }
        for (var dependency : dependencies) {
            Optional<RemoteModInstall.Entry> file = files.stream().filter(entry -> matches(dependency, entry)).findFirst();
            String title = file.map(RemoteModInstall.Entry::title)
                    .or(() -> Optional.ofNullable(dependency.getId()).or(dependency::getVersionId)).orElse(version.name());
            ImageContainer icon = new ImageContainer(36);
            TwoLineListItem row = createRow(title, icon);
            file.ifPresent(entry -> showFile(row, entry));
            JFXCheckBox checkbox = new JFXCheckBox();
            checkbox.setSelected(required ? !skippedRequired.contains(dependency) : selectedOptional.contains(dependency));
            checkbox.setAccessibleText(title);
            HBox item = new HBox(10, checkbox, row);
            item.setAlignment(Pos.CENTER_LEFT);
            HBox.setHgrow(row, Priority.ALWAYS);
            choices.put(dependency, checkbox);
            options.getContent().add(item);
            metadata.add(loadMetadata(provider, dependency, info -> {
                showMetadata(row, icon, info);
                if (file.isEmpty())
                    row.setSubtitle(info.description());
                checkbox.setAccessibleText(info.title());
            }));
            checkbox.selectedProperty().addListener((ignored, before, selected) -> {
                if (selectingAll)
                    return;
                Set<RemoteAddon.Dependency> selection = required ? skippedRequired : selectedOptional;
                if (selected != required) {
                    selection.add(dependency);
                    if (required)
                        selectedOptional.removeIf(choice -> dependency.equals(RemoteModInstall.requiredChoice(choice)));
                    else
                        skippedRequired.remove(RemoteModInstall.requiredChoice(dependency));
                } else {
                    selection.remove(dependency);
                }
                updateSelection();
            });
        }
    }

    private void updateChoiceStatus() {
        selectAll.setVisible(!choices.isEmpty());
        selectAll.setDisable(choices.values().stream().allMatch(JFXCheckBox::isSelected));
    }

    private void updateSelection() {
        updateChoiceStatus();
        resolve(RemoteModPreview.plan(provider, instance, addon, version, gameVersion,
                List.copyOf(selectedOptional), Set.copyOf(skippedRequired)), this::showPreview, failure -> {
            showChoices(requiredChoices, List.of(), List.of());
            retry.setVisible(true);
        });
    }

    private void resolve(Task<RemoteModInstall.Plan> task, Consumer<RemoteModInstall.Plan> onResolved,
                         Consumer<Throwable> onFailure) {
        long revision = ++planningRevision;
        if (planning != null)
            planning.cancel();
        retry.setVisible(false);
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
                onResolved.accept(Objects.requireNonNull(result));
            }
        });
        planning.start();
    }

    private void showPreview(RemoteModInstall.Plan plan) {
        showChoices(plan.requiredDependencies(), plan.optionalDependencies(),
                plan.entries().subList(1, plan.entries().size()));
        compatibilityWarning.setVisible(!plan.instanceCompatible());
        boolean allInstalled = plan.entries().stream().allMatch(entry -> entry.installedFile().isPresent());
        status.setText(allInstalled ? i18n("mods.install.installed") : "");
        install.setDisable(allInstalled);
        install.setOnAction(event -> {
            close();
            install(provider, plan, addon.title());
        });
    }

    private static boolean matches(RemoteAddon.Dependency dependency, RemoteModInstall.Entry entry) {
        var version = entry.version();
        return dependency.getSource() == version.source()
                && Optional.ofNullable(dependency.getId()).map(version.projectId()::equals)
                .orElseGet(() -> dependency.getVersionId().filter(version.versionId()::equals).isPresent());
    }

    private static void showFile(TwoLineListItem row, RemoteModInstall.Entry entry) {
        row.setSubtitle(entry.installedFile().map(path -> path.getFileName().toString())
                .orElse(entry.version().file().filename()));
        row.getTags().clear();
        if (entry.installedFile().isPresent())
            row.addTag(i18n("mods.install.installed"));
    }

    private void close() {
        planningRevision++;
        if (planning != null)
            planning.cancel();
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
