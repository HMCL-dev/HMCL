// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.instances;

import com.jfoenix.controls.JFXPopup;
import javafx.beans.binding.Bindings;
import javafx.beans.property.ReadOnlyObjectProperty;
import javafx.beans.property.ReadOnlyObjectWrapper;
import javafx.collections.ObservableList;
import javafx.scene.control.ListView;
import javafx.scene.control.SelectionMode;
import javafx.scene.layout.VBox;
import org.jackhuang.hmcl.game.HMCLGameRepository;
import org.jackhuang.hmcl.game.ModpackHelper;
import org.jackhuang.hmcl.setting.GameDirectory;
import org.jackhuang.hmcl.setting.GameDirectoryManager;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.ui.*;
import org.jackhuang.hmcl.ui.construct.*;
import org.jackhuang.hmcl.ui.decorator.DecoratorAnimatedPage;
import org.jackhuang.hmcl.ui.decorator.DecoratorPage;
import org.jackhuang.hmcl.ui.directory.GameDirectoryListItem;
import org.jackhuang.hmcl.ui.directory.GameDirectoryPage;
import org.jackhuang.hmcl.ui.download.ModpackInstallWizardProvider;
import org.jackhuang.hmcl.util.FXThread;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.javafx.MappedObservableList;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import static org.jackhuang.hmcl.util.i18n.I18n.i18n;

/// Displays configured game directories and the instances in the selected directory.
public class GameListPage extends DecoratorAnimatedPage implements DecoratorPage {
    private final ReadOnlyObjectWrapper<State> state = new ReadOnlyObjectWrapper<>(State.fromTitle(i18n("instance.manage")));
    /// Navigation drawer items for configured game directories.
    @SuppressWarnings("FieldCanBeLocal")
    private final ObservableList<GameDirectoryListItem> gameDirectoryListItems;

    /// Creates game-directory navigation, its bottom action, and the instance list.
    public GameListPage() {
        gameDirectoryListItems = MappedObservableList.create(GameDirectoryManager.getGameDirectories(), gameDirectory -> {
            GameDirectoryListItem item = new GameDirectoryListItem(gameDirectory);
            FXUtils.onSecondaryButtonClicked(item, () -> {
                PopupMenu menu = new PopupMenu();
                JFXPopup popup = new JFXPopup(menu);
                menu.getContent().addAll(
                        new IconedMenuItem(
                                SVG.EDIT,
                                i18n("button.edit"),
                                () -> Controllers.navigate(new GameDirectoryPage(gameDirectory)),
                                popup),
                        new IconedMenuItem(
                                SVG.FOLDER_OPEN,
                                i18n("button.reveal_dir"),
                                () -> FXUtils.openFolder(gameDirectory.getPath().toPath()),
                                popup),
                        new MenuSeparator(),
                        new IconedMenuItem(null, i18n("game_directory.remove_assets"), () -> this.removeAssets(gameDirectory), popup),
                        new IconedMenuItem(null, i18n("game_directory.remove_libraries"), () -> this.removeLibraries(gameDirectory), popup));
                popup.show(item, JFXPopup.PopupVPosition.TOP, JFXPopup.PopupHPosition.LEFT, item.getWidth(), 0);
            });
            return item;
        });

        AdvancedListItem addGameDirectoryItem = new AdvancedListItem();
        addGameDirectoryItem.getStyleClass().add("navigation-drawer-item");
        addGameDirectoryItem.setTitle(i18n("game_directory.new"));
        addGameDirectoryItem.setLeftIcon(SVG.ADD_CIRCLE);
        addGameDirectoryItem.setOnAction(e -> Controllers.navigate(new GameDirectoryPage(null)));

        VBox directories = new VBox();
        Bindings.bindContent(directories.getChildren(), gameDirectoryListItems);
        getSidebar().add(directories).add(addGameDirectoryItem);
        setSidebarBottom(new AdvancedListBox()
                .addNavigationDrawerItem(i18n("settings.type.global.manage"), SVG.SETTINGS, this::modifyGlobalGameSettings));

        GameList gameList = new GameList();
        setContent(gameList);

        addEventHandler(Navigator.NavigationEvent.NAVIGATED, e -> gameList.scrollToSelected());

        SearchableListPane.installShortcuts(this, this::getContent);

        FXUtils.applyDragListener(this, file -> ModpackHelper.isFileModpackByExtension(file) || "json".equalsIgnoreCase(FileUtils.getNameWithoutExtension(file)), files -> {
            Path file = files.get(0);

            if (ModpackHelper.isFileModpackByExtension(file)) {
                Controllers.getDecorator().startWizard(new ModpackInstallWizardProvider(GameDirectoryManager.getSelectedRepository(), file), i18n("install.modpack"));
            } else if ("json".equalsIgnoreCase(FileUtils.getExtension(file))) {
                Instances.installFromJson(GameDirectoryManager.getSelectedRepository(), file);
            }
        });
    }

    public void modifyGlobalGameSettings() {
        Instances.modifyGlobalSettings(GameDirectoryManager.getSelectedRepository());
    }

    private void removeLibraries(GameDirectory directory) {
        Controllers.confirm(i18n("game_directory.remove_libraries.confirm"), i18n("message.confirm"), () -> {
            var libraries = directory.getPath().toPath().resolve("libraries");
            Task.runAsync(Schedulers.io(), () -> FileUtils.deleteDirectoryQuietly(libraries)).whenCompleteAsync(Schedulers.javafx(), (ignored, exception) -> {
                if (exception != null) {
                    Controllers.dialog(i18n("game_directory.remove_libraries.failed") + "\n" + StringUtils.getStackTrace(exception), i18n("message.error"), MessageDialogPane.MessageType.ERROR);
                }
            }).start();
        }, null);
    }

    private void removeAssets(GameDirectory directory) {
        Controllers.confirm(i18n("game_directory.remove_assets.confirm"), i18n("message.confirm"), () -> {
            Path assetsDir = directory.getPath().toPath().resolve("assets");

            Task.runAsync(Schedulers.io(), () -> FileUtils.deleteDirectoryQuietly(assetsDir)).whenCompleteAsync(Schedulers.javafx(), (ignored, exception) -> {
                if (exception != null) {
                    Controllers.dialog(i18n("game_directory.remove_assets.failed") + "\n" + StringUtils.getStackTrace(exception), i18n("message.error"), MessageDialogPane.MessageType.ERROR);
                }
            }).start();
        }, null);
    }

    @Override
    public ReadOnlyObjectProperty<State> stateProperty() {
        return state.getReadOnlyProperty();
    }

    /// Lists instances in the selected game directory.
    private static final class GameList extends SearchableListPane<GameListItem> {
        /// Creates the instance actions and observes changes to the available versions.
        GameList() {
            super(SelectionMode.SINGLE, "");
            GameDirectoryManager.registerVersionsListener(this::loadVersions);
            setOnFailedAction(e -> Instances.addNewGame());
            toolbarNormal.getChildren().setAll(
                    createToolbarButton(i18n("button.refresh"), SVG.REFRESH, this::refreshList),
                    createToolbarButton(i18n("install.new_game"), SVG.DOWNLOAD, Instances::addNewGame),
                    createToolbarButton(i18n("install.modpack"), SVG.PACKAGE2, Instances::importModpack),
                    createToolbarButton(i18n("search"), SVG.SEARCH, this::openSearch)
            );
        }

        @Override
        protected ItemCell<GameListItem> createItemCell(ListView<GameListItem> listView) {
            return new GameListCell(listView);
        }

        /// Reloads the displayed instances and scrolls to the active one.
        @FXThread
        private void loadVersions(HMCLGameRepository repository) {
            setLoading(true);
            setFailedReason(null);

            List<GameListItem> instanceItems = repository.getDisplayInstances()
                    .map(GameListItem::new)
                    .toList();

            sourceItems.setAll(instanceItems);

            if (instanceItems.isEmpty()) {
                setFailedReason(i18n("instance.empty.hint"));
            }

            setLoading(false);
            scrollToSelected();
        }

        /// Scrolls the list view to the currently selected instance.
        public void scrollToSelected() {
            for (int i = 0; i < getItems().size(); i++) {
                if (getItems().get(i).selectedProperty().get()) {
                    getListView().scrollTo(i);
                    break;
                }
            }
        }

        /// Treats spaces as literal characters in instance IDs.
        @Override
        protected boolean isEmptyQuery(String query) {
            return query.isEmpty();
        }

        /// Matches instance IDs case-insensitively, including regular expressions.
        @Override
        protected Predicate<GameListItem> createPredicate(String query) {
            if (query.startsWith("regex:")) {
                Pattern pattern = Pattern.compile(query.substring("regex:".length()), Pattern.CASE_INSENSITIVE);
                return item -> pattern.matcher(item.getId()).find();
            }
            String text = query.toLowerCase(Locale.ROOT);
            return item -> item.getId().toLowerCase(Locale.ROOT).contains(text);
        }

        /// Requests a refresh of the selected directory.
        public void refreshList() {
            GameDirectoryManager.getSelectedRepository().refreshAsync().start();
        }
    }
}
