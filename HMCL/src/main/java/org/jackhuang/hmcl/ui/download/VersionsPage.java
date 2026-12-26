// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.download;

import com.jfoenix.controls.*;
import javafx.beans.InvalidationListener;
import javafx.beans.binding.Bindings;
import javafx.beans.property.BooleanProperty;
import javafx.beans.property.ObjectProperty;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.beans.property.SimpleObjectProperty;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.image.ImageView;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.*;
import org.jackhuang.hmcl.download.ComponentRemoteVersion;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.download.cleanroom.CleanroomRemoteVersion;
import org.jackhuang.hmcl.download.fabric.FabricRemoteVersion;
import org.jackhuang.hmcl.download.fabriclike.FabricAPILikeRemoteVersion;
import org.jackhuang.hmcl.download.forge.ForgeRemoteVersion;
import org.jackhuang.hmcl.download.game.GameRemoteVersion;
import org.jackhuang.hmcl.download.legacyfabric.LegacyFabricRemoteVersion;
import org.jackhuang.hmcl.download.liteloader.LiteLoaderRemoteVersion;
import org.jackhuang.hmcl.download.neoforge.NeoForgeRemoteVersion;
import org.jackhuang.hmcl.download.optifine.OptiFineRemoteVersion;
import org.jackhuang.hmcl.download.quilt.QuiltRemoteVersion;
import org.jackhuang.hmcl.game.GameComponentType;
import org.jackhuang.hmcl.setting.GameInstanceIconType;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.SVG;
import org.jackhuang.hmcl.ui.animation.ContainerAnimations;
import org.jackhuang.hmcl.ui.animation.TransitionPane;
import org.jackhuang.hmcl.ui.construct.*;
import org.jackhuang.hmcl.ui.wizard.Navigation;
import org.jackhuang.hmcl.ui.wizard.Refreshable;
import org.jackhuang.hmcl.ui.wizard.WizardPage;
import org.jackhuang.hmcl.util.NativePatcher;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.i18n.I18n;
import org.jackhuang.hmcl.util.platform.SystemInfo;
import org.jackhuang.hmcl.util.versioning.GameVersionNumber;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.jackhuang.hmcl.setting.SettingsManager.state;
import static org.jackhuang.hmcl.ui.FXUtils.*;
import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

public final class VersionsPage extends Control implements WizardPage, Refreshable {
    private final @Nullable GameVersionNumber gameVersion;
    private final GameComponentType componentType;
    private final String title;
    private final Navigation navigation;
    private final DownloadProvider downloadProvider;
    private final Runnable callback;

    private final ObservableList<ComponentRemoteVersion> versions = FXCollections.observableArrayList();
    private final ObjectProperty<Status> status = new SimpleObjectProperty<>(Status.LOADING);

    public VersionsPage(Navigation navigation,
                        String title, GameVersionNumber gameVersion,
                        DownloadProvider downloadProvider,
                        GameComponentType componentType,
                        Runnable callback) {
        this.title = title;
        this.gameVersion = componentType == GameComponentType.GAME ? null : gameVersion;
        this.componentType = componentType;
        this.navigation = navigation;
        this.downloadProvider = downloadProvider;
        this.callback = callback;

        load(false);
    }

    @Override
    protected Skin<?> createDefaultSkin() {
        return new VersionsPageSkin(this);
    }

    @Override
    public void refresh() {
        load(true);
    }

    private void load(boolean refresh) {
        status.set(Status.LOADING);
        Task<?> task = downloadProvider.getVersionsAsync(componentType, gameVersion, refresh)
                .whenCompleteAsync(Schedulers.javafx(), (items, exception) -> {
                    if (exception == null) {
                        versions.setAll(items);
                        status.set(Status.SUCCESS);
                    } else {
                        LOG.warning("Failed to fetch versions list", exception);
                        status.set(Status.FAILED);
                    }
                });
        task.start();
    }

    @Override
    public String getTitle() {
        return title;
    }

    private void onRefresh() {
        refresh();
    }

    private void onBack() {
        navigation.onPrev(true);
    }

    private enum Status {
        LOADING,
        FAILED,
        SUCCESS,
    }

    private enum VersionTypeFilter {
        ALL,
        RELEASE,
        SNAPSHOTS,
        APRIL_FOOLS,
        OLD
    }

    private static class RemoteVersionListCell extends ListCell<ComponentRemoteVersion> {
        private final VersionsPage control;

        private final TwoLineListItem twoLineListItem = new TwoLineListItem();
        private final ImageView imageView = new ImageView();
        private final RipplerContainer ripplerContainer;

        /// Creates a version row constrained to its list viewport; null creates a sizing-only row.
        RemoteVersionListCell(VersionsPage control, @Nullable ListView<ComponentRemoteVersion> listView) {
            this.control = control;

            if (listView != null)
                FXUtils.limitCellWidth(listView, this);

            imageView.setMouseTransparent(true);

            TwoLineListItem.setMargin(imageView, new Insets(0, 16, 0, 0));
            twoLineListItem.setLeading(imageView);

            HBox actions = new HBox(8);
            actions.setAlignment(Pos.CENTER);
            actions.setPickOnBounds(false);
            {
                if (control.componentType == GameComponentType.GAME) {
                    JFXButton wikiButton = newToggleButton4(SVG.GLOBE_BOOK);
                    wikiButton.setOnAction(event -> onOpenWiki());
                    FXUtils.installFastTooltip(wikiButton, i18n("wiki.tooltip"));
                    actions.getChildren().add(wikiButton);
                }

                JFXButton actionButton = newToggleButton4(SVG.ARROW_FORWARD);
                actionButton.setOnAction(e -> onAction());
                actions.getChildren().add(actionButton);
            }

            TwoLineListItem.setMargin(actions, new Insets(0, 0, 0, 16));
            twoLineListItem.setTrailing(actions);
            twoLineListItem.getStyleClass().add("md-list-cell");
            twoLineListItem.setPadding(new Insets(10, 16, 10, 16));
            ripplerContainer = new RipplerContainer(twoLineListItem);

            ripplerContainer.setOnAction(event -> this.onAction());
        }

        private void onAction() {
            ComponentRemoteVersion item = getItem();
            if (item == null)
                return;

            control.navigation.getSettings().put(control.componentType.getPatchId(), item);
            control.callback.run();
        }

        private void onOpenWiki() {
            ComponentRemoteVersion item = getItem();
            if (!(item instanceof GameRemoteVersion))
                return;

            FXUtils.openLink(I18n.getWikiLink((GameRemoteVersion) item));
        }

        /// Updates the shared row for a remote version or clears the graphic for an empty cell.
        @Override
        public void updateItem(@Nullable ComponentRemoteVersion remoteVersion, boolean empty) {
            @Nullable ComponentRemoteVersion oldRemoteVersion = getItem();
            boolean oldEmpty = isEmpty();

            super.updateItem(remoteVersion, empty);

            if (oldRemoteVersion == remoteVersion && oldEmpty == empty) return;

            ripplerContainer.resetFeedback();

            if (empty || remoteVersion == null) {
                setGraphic(null);
                return;
            }
            setGraphic(ripplerContainer);

            twoLineListItem.setTitle(I18n.getDisplayVersion(remoteVersion));
            if (remoteVersion.getReleaseDate() != null) {
                twoLineListItem.setSubtitle(I18n.formatDateTime(remoteVersion.getReleaseDate()));
            } else {
                twoLineListItem.setSubtitle(null);
            }

            var tags = new ArrayList<Tag>(2);

            if (remoteVersion instanceof GameRemoteVersion) {
                ComponentRemoteVersion.Type versionType = remoteVersion.getVersionType();
                GameVersionNumber gameVersion = remoteVersion.getGameVersion();

                switch (versionType) {
                    case RELEASE -> {
                        tags.add(new Tag(i18n("instance.game.release")));
                        imageView.setImage(GameInstanceIconType.GRASS.getIcon());
                    }
                    case SNAPSHOT, PENDING, UNOBFUSCATED -> {
                        if (versionType == ComponentRemoteVersion.Type.SNAPSHOT && gameVersion.isAprilFools()) {
                            tags.add(new Tag(i18n("instance.game.april_fools")));
                            imageView.setImage(GameInstanceIconType.APRIL_FOOLS.getIcon());
                        } else {
                            tags.add(new Tag(i18n("instance.game.snapshot")));
                            imageView.setImage(GameInstanceIconType.COMMAND.getIcon());
                        }
                    }
                    default -> {
                        tags.add(new Tag(i18n("instance.game.old")));
                        imageView.setImage(GameInstanceIconType.CRAFT_TABLE.getIcon());
                    }
                }

                switch (NativePatcher.checkSupportedStatus(gameVersion, SystemInfo.SYSTEM_PLATFORM, SystemInfo.SYSTEM_VERSION)) {
                    case UNTESTED -> tags.add(Tag.warning(i18n("instance.game.support_status.untested")));
                    case UNSUPPORTED -> tags.add(Tag.warning(i18n("instance.game.support_status.unsupported")));
                }
            } else {
                GameInstanceIconType iconType;
                if (remoteVersion instanceof LiteLoaderRemoteVersion)
                    iconType = GameInstanceIconType.CHICKEN;
                else if (remoteVersion instanceof OptiFineRemoteVersion)
                    iconType = GameInstanceIconType.OPTIFINE;
                else if (remoteVersion instanceof ForgeRemoteVersion)
                    iconType = GameInstanceIconType.FORGE;
                else if (remoteVersion instanceof CleanroomRemoteVersion)
                    iconType = GameInstanceIconType.CLEANROOM;
                else if (remoteVersion instanceof NeoForgeRemoteVersion)
                    iconType = GameInstanceIconType.NEO_FORGE;
                else if (remoteVersion instanceof LegacyFabricRemoteVersion || remoteVersion instanceof FabricAPILikeRemoteVersion remote && remote.getComponentType() == GameComponentType.LEGACY_FABRIC_API)
                    iconType = GameInstanceIconType.LEGACY_FABRIC;
                else if (remoteVersion instanceof FabricRemoteVersion || remoteVersion instanceof FabricAPILikeRemoteVersion remote && remote.getComponentType() == GameComponentType.FABRIC_API)
                    iconType = GameInstanceIconType.FABRIC;
                else if (remoteVersion instanceof QuiltRemoteVersion || remoteVersion instanceof FabricAPILikeRemoteVersion remote && remote.getComponentType() == GameComponentType.QUILT_API)
                    iconType = GameInstanceIconType.QUILT;
                else
                    iconType = GameInstanceIconType.COMMAND;

                imageView.setImage(iconType.getIcon());
                String displayGameVersion = I18n.getDisplayVersion(remoteVersion.getGameVersion());

                if (twoLineListItem.getSubtitle() == null)
                    twoLineListItem.setSubtitle(displayGameVersion);
                else
                    tags.add(new Tag(displayGameVersion));
            }
            twoLineListItem.getTags().setAll(tags);
        }
    }

    private static final class VersionsPageSkin extends SkinBase<VersionsPage> {
        private final JFXListView<ComponentRemoteVersion> list;

        private final TransitionPane transitionPane;
        private final JFXSpinner spinner;

        private final JFXTextField searchField;
        private final JFXComboBox<VersionTypeFilter> categoryField = new JFXComboBox<>();

        private final BooleanProperty isSearching = new SimpleBooleanProperty(false);

        /// Creates the searchable version list with viewport-constrained cells and loading states.
        VersionsPageSkin(VersionsPage control) {
            super(control);

            BorderPane root = new BorderPane();

            GridPane searchPane = new GridPane();
            root.setTop(searchPane);
            searchPane.getStyleClass().addAll("card");
            BorderPane.setMargin(searchPane, new Insets(10, 10, 0, 10));

            ColumnConstraints nameColumn = new ColumnConstraints();
            nameColumn.setMinWidth(USE_PREF_SIZE);
            ColumnConstraints column1 = new ColumnConstraints();
            column1.setHgrow(Priority.ALWAYS);
            ColumnConstraints column2 = new ColumnConstraints();
            column2.setMaxWidth(150);
            ColumnConstraints column3 = new ColumnConstraints();

            if (control.downloadProvider.hasType(control.componentType))
                searchPane.getColumnConstraints().setAll(nameColumn, column1, nameColumn, column2, column3);
            else
                searchPane.getColumnConstraints().setAll(nameColumn, column1, column3);

            searchPane.setHgap(16);
            searchPane.setVgap(10);

            {
                int rowIndex = 0;

                {
                    searchField = new JFXTextField();
                    searchField.setPromptText(i18n("instance.search.prompt"));
                    searchField.textProperty().addListener(o -> updateList());

                    if (control.componentType == GameComponentType.GAME) {
                        categoryField.getItems().setAll(
                                VersionTypeFilter.ALL,
                                VersionTypeFilter.RELEASE,
                                VersionTypeFilter.SNAPSHOTS,
                                VersionTypeFilter.APRIL_FOOLS,
                                VersionTypeFilter.OLD
                        );
                        String savedFilter = state().getGameDownloadVersionTypeFilter();
                        VersionTypeFilter filter = categoryField.getItems().stream()
                                .filter(type -> type.name().equals(savedFilter))
                                .findFirst()
                                .orElse(VersionTypeFilter.RELEASE);
                        categoryField.getSelectionModel().select(filter);
                    } else {
                        categoryField.getItems().setAll(
                                VersionTypeFilter.ALL,
                                VersionTypeFilter.RELEASE,
                                VersionTypeFilter.SNAPSHOTS
                        );
                        categoryField.getSelectionModel().select(VersionTypeFilter.ALL);
                    }
                    categoryField.setConverter(stringConverter(type -> i18n("instance.game." + type.name().toLowerCase(Locale.ROOT))));
                    categoryField.getSelectionModel().selectedItemProperty().addListener(o -> {
                        VersionTypeFilter filter = categoryField.getSelectionModel().getSelectedItem();
                        if (control.componentType == GameComponentType.GAME && filter != null) {
                            state().setGameDownloadVersionTypeFilter(filter.name());
                        }
                        updateList();
                    });

                    JFXButton refreshButton = FXUtils.newRaisedButton(i18n("button.refresh"));
                    refreshButton.setOnAction(event -> control.onRefresh());

                    if (control.downloadProvider.hasType(control.componentType)) {
                        searchPane.addRow(rowIndex++,
                                new Label(i18n("instance.search")), searchField,
                                new Label(i18n("instance.game.type")), categoryField,
                                refreshButton
                        );
                    } else {
                        searchPane.addRow(rowIndex++,
                                new Label(i18n("instance.search")), searchField,
                                refreshButton
                        );
                    }
                }
            }

            {
                SpinnerPane spinnerPane = new SpinnerPane();
                root.setCenter(spinnerPane);

                transitionPane = new TransitionPane();
                spinner = new JFXSpinner();
                TransitionPane.setCacheAllowed(spinner, false);

                StackPane centerWrapper = new StackPane();
                centerWrapper.setStyle("-fx-padding: 10;");
                {
                    ComponentList centrePane = new ComponentList();
                    centrePane.getStyleClass().add("no-padding");
                    {
                        list = new JFXListView<>();
                        list.getStyleClass().add("jfx-list-view-float");
                        list.getStyleClass().add("no-horizontal-scrollbar");

                        RemoteVersionListCell dummyCell = new RemoteVersionListCell(control, null);
                        dummyCell.twoLineListItem.setTitle("Dummy");
                        dummyCell.twoLineListItem.setSubtitle("Dummy");
                        dummyCell.imageView.setImage(GameInstanceIconType.GRASS.getIcon());
                        // Prepare the unattached row root; its content already belongs to the rippler.
                        prepareNode(dummyCell.ripplerContainer);
                        list.setFixedCellSize(dummyCell.ripplerContainer.prefHeight(-1));

                        VBox.setVgrow(list, Priority.ALWAYS);

                        control.versions.addListener((InvalidationListener) o -> updateList());
                        if (!control.versions.isEmpty())
                            updateList();

                        list.setCellFactory(listView -> new RemoteVersionListCell(control, listView));

                        ComponentList.setVgrow(list, Priority.ALWAYS);

                        // ListViewBehavior would consume ESC pressed event, preventing us from handling it, so we ignore it here
                        ignoreEvent(list, KeyEvent.KEY_PRESSED, e -> e.getCode() == KeyCode.ESCAPE);

                        centrePane.getContent().setAll(list);
                    }

                    centerWrapper.getChildren().setAll(centrePane);
                }

                StackPane failedPane = new StackPane();
                failedPane.getStyleClass().add("notice-pane");
                {
                    Label label = new Label(i18n("download.failed.refresh"));
                    FXUtils.onClicked(label, control::onRefresh);

                    failedPane.getChildren().setAll(label);
                }

                StackPane emptyPane = new StackPane();
                emptyPane.getStyleClass().add("notice-pane");
                {
                    Label label = new Label(i18n("download.failed.empty"));
                    FXUtils.onClicked(label, control::onBack);

                    emptyPane.getChildren().setAll(label);
                }

                StackPane placeholderContainer = new StackPane();
                placeholderContainer.getStyleClass().add("notice-pane");
                Label placeholderLabel = new Label();
                placeholderLabel.textProperty().bind(
                    Bindings.when(isSearching).then(i18n("search.no_results_found")).otherwise("")
                );
                placeholderContainer.getChildren().add(placeholderLabel);
                list.setPlaceholder(placeholderContainer);

                FXUtils.onChangeAndOperate(control.status, status -> {
                    TransitionPane.setCacheAllowed(control, status != Status.LOADING);
                    if (status == Status.LOADING) {
                        transitionPane.setContent(spinner, ContainerAnimations.FADE);
                    } else if (status == Status.SUCCESS)
                        if (control.versions.isEmpty()) {
                            transitionPane.setContent(emptyPane, ContainerAnimations.FADE);
                        } else {
                            transitionPane.setContent(centerWrapper, ContainerAnimations.FADE);
                        }
                    else // if (status == Status.FAILED)
                        transitionPane.setContent(failedPane, ContainerAnimations.FADE);
                });

                root.setCenter(transitionPane);
            }

            this.getChildren().setAll(root);
        }

        private void updateList() {
            Stream<ComponentRemoteVersion> versions = getSkinnable().versions.stream();

            VersionTypeFilter filter = categoryField.getSelectionModel().getSelectedItem();
            if (filter != null)
                versions = versions.filter(it -> {
                    ComponentRemoteVersion.Type versionType = it.getVersionType();
                    return switch (filter) {
                        case RELEASE -> versionType == ComponentRemoteVersion.Type.RELEASE;
                        case SNAPSHOTS -> versionType == ComponentRemoteVersion.Type.SNAPSHOT
                                || versionType == ComponentRemoteVersion.Type.PENDING
                                || versionType == ComponentRemoteVersion.Type.UNOBFUSCATED;
                        case APRIL_FOOLS -> versionType == ComponentRemoteVersion.Type.SNAPSHOT
                                && it.getGameVersion().isAprilFools();
                        case OLD -> versionType == ComponentRemoteVersion.Type.OLD;
                        // case ALL,
                        default -> true;
                    };
                });

            String searchQuery = searchField.getText();
            boolean hasSearchQuery = !StringUtils.isBlank(searchQuery);
            if (hasSearchQuery) {
                if (searchQuery.startsWith("regex:")) {
                    try {
                        Pattern pattern = Pattern.compile(searchQuery.substring("regex:".length()));
                        versions = versions.filter(it -> pattern.matcher(it.getSelfVersion()).find());
                    } catch (Throwable e) {
                        LOG.warning("Illegal regular expression: " + searchQuery, e);
                    }
                } else {
                    String lowerQueryString = searchQuery.toLowerCase(Locale.ROOT);
                    versions = versions.filter(it -> it.getSelfVersion().toLowerCase(Locale.ROOT).contains(lowerQueryString));
                }
            }

            isSearching.set(hasSearchQuery);

            //noinspection DataFlowIssue
            list.getItems().setAll(versions.toList());
            list.scrollTo(0);
        }
    }
}
