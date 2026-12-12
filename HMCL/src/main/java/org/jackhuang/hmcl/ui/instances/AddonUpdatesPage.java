// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.instances;

import com.jfoenix.controls.*;

import javafx.beans.property.*;
import javafx.beans.value.ChangeListener;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.image.Image;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import org.jackhuang.hmcl.addon.update.AddonUpdate;
import org.jackhuang.hmcl.addon.LocalAddonFile;
import org.jackhuang.hmcl.addon.RemoteAddon;
import org.jackhuang.hmcl.addon.RemoteAddonRepository;
import org.jackhuang.hmcl.addon.mod.LocalModFile;
import org.jackhuang.hmcl.addon.resourcepack.ResourcePackFile;
import org.jackhuang.hmcl.image.ImageLoaders;
import org.jackhuang.hmcl.setting.DownloadProviders;
import org.jackhuang.hmcl.setting.GameInstanceIconType;
import org.jackhuang.hmcl.addon.update.AddonUpdateTask;
import org.jackhuang.hmcl.addon.update.AddonUpdates;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.ui.Controllers;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.SVG;
import org.jackhuang.hmcl.ui.ScrollUtils;
import org.jackhuang.hmcl.ui.construct.*;
import org.jackhuang.hmcl.ui.decorator.DecoratorPage;
import org.jackhuang.hmcl.util.FXThread;
import org.jackhuang.hmcl.util.Lazy;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.TaskCancellationAction;
import org.jackhuang.hmcl.util.io.CSVTable;
import org.jackhuang.hmcl.util.javafx.ItemPropertyAsyncCache;
import org.jetbrains.annotations.Nullable;

import java.lang.ref.WeakReference;
import org.jackhuang.hmcl.util.javafx.Subscription;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.jackhuang.hmcl.ui.FXUtils.onEscPressed;
import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

public class AddonUpdatesPage extends BorderPane implements DecoratorPage {
    private final ReadOnlyObjectWrapper<State> state = new ReadOnlyObjectWrapper<>(DecoratorPage.State.fromTitle(i18n("addon.check_update")));

    private final DownloadProvider downloadProvider;
    private final Path localAddonDirectory;
    private final ObservableList<AddonUpdateObject> objects;

    private final JFXListView<AddonUpdateObject> listView;

    public AddonUpdatesPage(DownloadProvider downloadProvider, Path localAddonDirectory, AddonUpdates updates) {
        this.downloadProvider = downloadProvider;
        this.localAddonDirectory = localAddonDirectory;

        getStyleClass().add("gray-background");

        var common = new Lazy<>(() -> updates.commonUpdates().stream().map(AddonUpdateObject::new).toList());
        var release = new Lazy<>(() -> updates.releaseUpdates().stream().map(AddonUpdateObject::new).toList());

        objects = FXCollections.observableArrayList();

        {
            StackPane centerWrapper = new StackPane();
            centerWrapper.setStyle("-fx-padding: 10;");

            ComponentList centrePane = new ComponentList();
            centrePane.getStyleClass().add("no-padding");

            StackPane placeholderContainer = new StackPane();
            placeholderContainer.getStyleClass().add("notice-pane");
            Label placeholderLabel = new Label(i18n("addon.check_update.only_preview"));
            placeholderContainer.getChildren().add(placeholderLabel);

            listView = new JFXListView<>();
            listView.setItems(objects);
            listView.getStyleClass().add("jfx-list-view-float");
            listView.getStyleClass().add("no-horizontal-scrollbar");
            listView.setPlaceholder(placeholderContainer);

            setMargin(listView, new Insets(0, 10, 0, 10));
            VBox.setVgrow(listView, Priority.ALWAYS);

            listView.setCellFactory(AddonUpdateListCell::new);

            ComponentList.setVgrow(listView, Priority.ALWAYS);

            centrePane.getContent().setAll(listView);

            centerWrapper.getChildren().setAll(centrePane);

            setCenter(centerWrapper);
        }

        {
            HBox actions = new HBox(8);
            actions.setPadding(new Insets(8));
            actions.setAlignment(Pos.CENTER_RIGHT);

            JFXCheckBox allEnabledBox = new JFXCheckBox();
            allEnabledBox.setText(i18n("button.select_all"));
            FXUtils.bindAllEnabled(allEnabledBox.selectedProperty(), objects.stream().map(o -> o.enabled).toArray(BooleanProperty[]::new));

            JFXCheckBox showPreviewCheck = new JFXCheckBox(i18n("addon.check_update.preview"));
            {
                List<Subscription> subscriptions = new ArrayList<>();
                FXUtils.onChangeAndOperate(showPreviewCheck.selectedProperty(), preview -> {
                    if (preview) objects.setAll(common.get());
                    else objects.setAll(release.get());
                    subscriptions.forEach(Subscription::unsubscribe);
                    subscriptions.clear();
                    subscriptions.addAll(FXUtils.bindAllEnabled(allEnabledBox.selectedProperty(), objects.stream().map(AddonUpdateObject::enabledProperty).toArray(BooleanProperty[]::new)));
                });
            }

            Region spacer = new Region();
            HBox.setHgrow(spacer, Priority.ALWAYS);

            JFXButton exportListButton = FXUtils.newRaisedButton(i18n("button.export"));
            exportListButton.setOnAction(e -> exportList());

            JFXButton nextButton = FXUtils.newRaisedButton(i18n("addon.check_update.confirm"));
            nextButton.setOnAction(e -> updateFiles());

            JFXButton cancelButton = FXUtils.newRaisedButton(i18n("button.cancel"));
            cancelButton.setOnAction(e -> fireEvent(new PageCloseEvent()));
            onEscPressed(this, cancelButton::fire);
            onEscPressed(listView, cancelButton::fire);

            actions.getChildren().setAll(allEnabledBox, showPreviewCheck, spacer, exportListButton, nextButton, cancelButton);

            setBottom(actions);
        }
    }

    private void updateFiles() {
        AddonUpdateTask task = new AddonUpdateTask(
                downloadProvider,
                localAddonDirectory,
                objects.stream()
                        .filter(AddonUpdateObject::isEnabled)
                        .map(AddonUpdateObject::getData)
                        .toList()
        );
        Controllers.taskDialog(
                task.whenComplete(Schedulers.javafx(), exception -> {
                    fireEvent(new PageCloseEvent());
                    if (!task.getFailedAddons().isEmpty()) {
                        Controllers.dialog(i18n("addon.check_update.failed_download") + "\n" +
                                        task.getFailedAddons().stream().map(LocalAddonFile::getFileName).collect(Collectors.joining("\n")),
                                i18n("install.failed"),
                                MessageDialogPane.MessageType.ERROR);
                    }

                    if (exception == null) {
                        Controllers.dialog(i18n("install.success"));
                    }
                }),
                i18n("addon.check_update"),
                TaskCancellationAction.NORMAL);
    }

    private void exportList() {
        Path path = Paths.get("hmcl-mod-update-list-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH-mm-ss")) + ".csv").toAbsolutePath();

        Controllers.taskDialog(Task.runAsync(() -> {
            CSVTable csvTable = new CSVTable();

            csvTable.set(0, 0, "Source File Name");
            csvTable.set(1, 0, "Current Version");
            csvTable.set(2, 0, "Target Version");
            csvTable.set(3, 0, "Update Source");

            for (int i = 0; i < objects.size(); i++) {
                csvTable.set(0, i + 1, objects.get(i).getFileName());
                csvTable.set(1, i + 1, objects.get(i).getCurrentVersion());
                csvTable.set(2, i + 1, objects.get(i).getTargetVersion());
                csvTable.set(3, i + 1, objects.get(i).getSource());
            }

            csvTable.write(path);

            FXUtils.showFileInExplorer(path);
        }).whenComplete(Schedulers.javafx(), exception -> {
            if (exception == null) {
                Controllers.dialog(path.toString(), i18n("message.success"));
            } else {
                Controllers.dialog("", i18n("message.error"), MessageDialogPane.MessageType.ERROR);
            }
        }), i18n("button.export"), TaskCancellationAction.NORMAL);
    }

    @Override
    public ReadOnlyObjectWrapper<State> stateProperty() {
        return state;
    }

    private static String formatAddonSource(RemoteAddon.Source source) {
        return switch (source) {
            case CURSEFORGE -> i18n("addon.curseforge");
            case MODRINTH -> i18n("addon.modrinth");
        };
    }

    private static String formatAddonType(RemoteAddon.VersionType type) {
        return switch (type) {
            case Release -> i18n("addon.channel.release");
            case Beta -> i18n("addon.channel.beta");
            case Alpha -> i18n("addon.channel.alpha");
        };
    }

    private static final class AddonUpdateObject {
        final AddonUpdate data;

        /// The remote version selected by the user as the update target, always one of [AddonUpdate#availableVersions()].
        final ObjectProperty<RemoteAddon.Version> selectedVersion = new SimpleObjectProperty<>();
        final String source;

        final BooleanProperty enabled = new SimpleBooleanProperty();

        final ItemPropertyAsyncCache<Image, AddonUpdateObject> iconCache;

        public AddonUpdateObject(AddonUpdate data) {
            this.data = data;

            this.source = formatAddonSource(data.currentVersion().source());
            this.enabled.set(!data.localAddonFile().isDisabled());
            this.selectedVersion.set(data.targetVersion());

            this.iconCache = new ItemPropertyAsyncCache.Soft<>(this, this::loadIcon, this::getDefaultIcon);
        }

        public AddonUpdate getData() {
            return data.withTargetVersion(selectedVersion.get());
        }

        public boolean isEnabled() {
            return enabled.get();
        }

        public BooleanProperty enabledProperty() {
            return enabled;
        }

        public LocalAddonFile<?> getLocalAddonFile() {
            return data.localAddonFile();
        }

        public String getFileName() {
            return data.localAddonFile().getFileName();
        }

        /// @return Display name of the addon file if there is one (e.g. [LocalModFile#getName()]),
        /// or [LocalAddonFile#getFileName()] as a fallback
        public String getAddonName() {
            LocalAddonFile<?> addon = getLocalAddonFile();
            if (addon instanceof LocalModFile mod) {
                return mod.getName();
            }
            return addon.getFileName();
        }

        public String getCurrentVersion() {
            return data.currentVersion().version();
        }

        public String getTargetVersion() {
            return selectedVersion.get().version();
        }

        public String getTargetVersionType() {
            return formatAddonType(selectedVersion.get().versionType());
        }

        public String getSource() {
            return source;
        }

        private @Nullable Image getDefaultIcon() {
            if (data.localAddonFile() instanceof LocalModFile localModFile) {
                return GameInstanceIconType
                    .getIconType(localModFile.getModLoaderType())
                    .getIcon();
            }

            return null;
        }

        /// Loads the addon icon, falling back to the mod loader icon or null for other addons.
        private @Nullable Image loadIcon() {
            @Nullable Image image;
            if (data.localAddonFile() instanceof LocalModFile localModFile) {
                image = localModFile.loadIcon(ImageLoaders.DEFAULT);
            } else if (data.localAddonFile() instanceof ResourcePackFile resourcePackFile) {
                image = resourcePackFile.loadIcon(ImageLoaders.DEFAULT);
            } else {
                return getDefaultIcon();
            }

            return FXUtils.isValidIcon(image) ? image : this.getDefaultIcon();
        }
    }

    private static class AddonUpdateListCell extends ListCell<AddonUpdateObject> {
        private final StackPane pane = new StackPane();
        private final RipplerContainer ripplerContainer;

        private final JFXCheckBox enabledBox = new JFXCheckBox();
        private final ImageContainer imageContainer = new ImageContainer(40);
        private final TwoLineListItem content = new TwoLineListItem();
        /// Opens the changelog dialog, where the user can also choose the target update version.
        private final JFXButton openButton = FXUtils.newToggleButton4(SVG.ARROW_FORWARD);

        /// Keeps the version type tag in sync when the user selects another target version in the dialog.
        private final ChangeListener<RemoteAddon.Version> selectedVersionListener =
                (observable, oldVersion, newVersion) -> {
                    AddonUpdateObject item = getItem();
                    if (item != null) {
                        updateTagsAndSubtitle(item);
                    }
                };

        AddonUpdateListCell(ListView<AddonUpdatesPage.AddonUpdateObject> listView) {
            HBox hbox = new HBox(16);
            HBox.setHgrow(content, Priority.ALWAYS);
            hbox.setAlignment(Pos.CENTER);

            hbox.getChildren().setAll(enabledBox, imageContainer, content, openButton);

            pane.getStyleClass().add("md-list-cell");
            StackPane.setMargin(hbox, new Insets(10, 16, 10, 16));

            ripplerContainer = new RipplerContainer(hbox);
            pane.getChildren().setAll(ripplerContainer);

            enabledBox.setMouseTransparent(false);
            imageContainer.setMouseTransparent(true);

            FXUtils.installFastTooltip(openButton, i18n("button.view"));
            openButton.setOnAction(event -> {
                AddonUpdateObject item = getItem();
                if (item != null) {
                    Controllers.dialog(new AddonChangelog(item));
                }
            });

            ripplerContainer.setOnAction(event -> {
                AddonUpdateObject item = getItem();
                if (item != null) {
                    item.enabled.set(!item.isEnabled());
                }
            });

            FXUtils.limitCellWidth(listView, this);
        }

        private void updateTagsAndSubtitle(AddonUpdateObject item) {
            LocalAddonFile<?> addonFile = item.getLocalAddonFile();

            var tags = new ArrayList<Tag>(3);
            if (addonFile instanceof LocalModFile modFile)
                tags.add(new Tag(modFile.getId()));
            tags.add(new Tag(item.getSource()));
            tags.add(new Tag(item.getTargetVersionType()));
            content.getTags().setAll(tags);

            content.setSubtitle(item.getCurrentVersion() + " → " + item.getTargetVersion());
        }

        /// Updates addon version information and replaces tags together, reusing their labels.
        @Override
        public void updateItem(@Nullable AddonUpdateObject item, boolean empty) {
            @Nullable AddonUpdateObject oldItem = getItem();
            boolean oldEmpty = isEmpty();

            super.updateItem(item, empty);

            if (oldItem == item && oldEmpty == empty) {
                return;
            }

            ripplerContainer.resetFeedback();

            if (oldItem != null) {
                enabledBox.selectedProperty().unbindBidirectional(oldItem.enabledProperty());
                oldItem.selectedVersion.removeListener(selectedVersionListener);
            }

            if (empty || item == null) {
                setGraphic(null);
                return;
            }

            enabledBox.selectedProperty().bindBidirectional(item.enabledProperty());

            item.iconCache.attachValue(imageContainer.imageProperty(), new WeakReference<>(this.itemProperty()));

            updateTagsAndSubtitle(item);

            content.setTitle(item.getAddonName());

            item.selectedVersion.addListener(selectedVersionListener);

            setGraphic(pane);
        }
    }

    /// Displays the target add-on version's changelog in a scrollable dialog.
    private static final class AddonChangelog extends JFXDialogLayout {
        /// Maintained in this page instead of [AddonUpdateObject] to allow freeing cached changelogs after closing
        /// this page.
        private final Map<String, String> changelogCache = new ConcurrentHashMap<>();
        /// ID of the most recent request. Only the result of that request may update the UI.
        ///
        /// Requests are compared by id instead of version because: switching A -> B -> A starts two requests for A,
        /// and the older one may finish last.
        @FXThread
        private int latestRequestId = 0;

        /// Creates a changelog dialog with a preferred size that follows the window size.
        public AddonChangelog(AddonUpdateObject object) {
            prefHeightProperty().bind(Controllers.getDecorator().contentHeightProperty().multiply(0.7));
            prefWidthProperty().bind(Controllers.getDecorator().contentWidthProperty().multiply(0.7));

            this.setHeading(new Label(object.getAddonName()));

            VBox box = new VBox(8);
            box.setPadding(new Insets(8));

            JFXComboBox<RemoteAddon.Version> versionComboBox = new JFXComboBox<>();
            versionComboBox.getItems().setAll(object.data.availableVersions());
            versionComboBox.setCellFactory(AddonVersionCell::new);
            versionComboBox.setConverter(FXUtils.stringConverter(RemoteAddon.Version::version));
            versionComboBox.getSelectionModel().select(object.selectedVersion.get());
            versionComboBox.setMaxWidth(Double.MAX_VALUE);
            HBox.setHgrow(versionComboBox, Priority.ALWAYS);

            Label targetVersionLabel = new Label(i18n("addon.check_update.target_version"));
            targetVersionLabel.setMinWidth(Region.USE_PREF_SIZE);

            HBox versionSelector = new HBox(8, targetVersionLabel, versionComboBox);
            versionSelector.setAlignment(Pos.CENTER_LEFT);
            versionSelector.setPadding(new Insets(0, 0, 4, 0));

            SpinnerPane spinnerPane = new SpinnerPane();
            ScrollPane scrollPane = new ScrollPane();
            scrollPane.setFitToWidth(true);
            scrollPane.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
            FXUtils.setOverflowHidden(scrollPane, 8);

            spinnerPane.setContent(scrollPane);
            box.getChildren().addAll(versionSelector, spinnerPane);
            VBox.setVgrow(spinnerPane, Priority.SOMETIMES);

            this.setBody(box);

            JFXHyperlink versionPageBtn = new JFXHyperlink(i18n("mods.url"));
            versionPageBtn.setDisable(true);

            Consumer<RemoteAddon.Version> onSelectedVersionChange = (version) -> {
                int requestId = ++latestRequestId;
                loadChangelog(version, requestId, spinnerPane, scrollPane);
                loadVersionPageUrl(version, requestId, versionPageBtn);
            };

            spinnerPane.setOnFailedAction(e -> onSelectedVersionChange.accept(versionComboBox.getSelectionModel().getSelectedItem()));

            FXUtils.onChangeAndOperate(versionComboBox.getSelectionModel().selectedItemProperty(), onSelectedVersionChange);

            JFXButton okButton = new JFXButton(i18n("button.ok"));
            okButton.getStyleClass().add("dialog-accept");
            okButton.setOnAction(e -> {
                @Nullable RemoteAddon.Version selectedVersion = versionComboBox.getSelectionModel().getSelectedItem();
                if (selectedVersion != null) {
                    object.selectedVersion.set(selectedVersion);
                }
                fireEvent(new DialogCloseEvent());
            });

            JFXButton cancelButton = new JFXButton(i18n("button.cancel"));
            cancelButton.getStyleClass().add("dialog-cancel");
            cancelButton.setOnAction(e -> fireEvent(new DialogCloseEvent()));

            setActions(versionPageBtn, okButton, cancelButton);

            onEscPressed(this, cancelButton::fire);
        }

        /// Loads and renders the changelog of `version` in `scrollPane`.
        ///
        /// Results of requests superseded by a newer selection are discarded, so that a slow request
        /// cannot overwrite the changelog of the version the user selected last.
        private void loadChangelog(RemoteAddon.Version version, int requestId, SpinnerPane spinnerPane, ScrollPane scrollPane) {
            RemoteAddonRepository repo = version.source().getRepository();

            spinnerPane.setLoading(true);
            Task.supplyAsync(() -> {
                String cached = changelogCache.get(version.versionId());
                if (cached != null) return cached;

                String raw = repo.getAddonChangelog(DownloadProviders.getDownloadProvider(), version.projectId(), version.versionId());
                String text = "238222".equals(version.projectId()) ? raw : StringUtils.convertToHtml(raw);
                if (text == null) text = "";
                changelogCache.put(version.versionId(), text);
                return text;
            }).whenComplete(Schedulers.javafx(), (result, exception) -> {
                if (requestId != latestRequestId) {
                    return;
                }

                if (exception == null) {
                    String html = StringUtils.isNotBlank(result) ? result : i18n("addon.changelog.empty");
                    scrollPane.setContent(FXUtils.renderAddonChangelog(html, repo.getBaseUrl()));
                    scrollPane.setVvalue(0);
                    ScrollUtils.installSmoothScrolling(scrollPane);
                    spinnerPane.setFailedReason(null);
                } else {
                    spinnerPane.setFailedReason(i18n("download.failed.refresh"));
                }
                spinnerPane.setLoading(false);
            }).start();
        }

        /// Loads the page URL of `version` into `button`, keeping the button disabled until the URL is available.
        ///
        /// Results of requests superseded by a newer selection are discarded.
        private void loadVersionPageUrl(RemoteAddon.Version version, int requestId, JFXHyperlink button) {
            button.setDisable(true);

            Task.supplyAsync(() ->
                    version.source().getRepository().getVersionPageUrl(version)
            ).whenComplete(Schedulers.javafx(), (result, exception) -> {
                if (requestId != latestRequestId) {
                    return;
                }

                if (exception == null && StringUtils.isNotBlank(result)) {
                    button.setExternalLink(result);
                    button.setDisable(false);
                } else {
                    // Keep the button disabled so that a stale link can never be opened.
                    button.setDisable(true);
                    LOG.warning("Failed to load addon version page url", exception);
                }
            }).start();
        }
    }

    private static class AddonVersionCell extends JFXListCell<RemoteAddon.Version> {
        private final TwoLineListItem line = new TwoLineListItem();

        public AddonVersionCell(ListView<RemoteAddon.Version> list) {
            line.getTitleLabel().getStyleClass().remove("title");
        }

        @Override
        protected void updateItem(@Nullable RemoteAddon.Version item, boolean empty) {
            super.updateItem(item, empty);
            if (item != null) {
                line.setTitle(item.version());
                line.setTags(List.of(formatAddonSource(item.source()), formatAddonType(item.versionType())));
                setText(null);
                setGraphic(line);
            }
        }
    }
}
