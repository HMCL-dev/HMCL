// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.instances;

import com.jfoenix.controls.JFXPopup;
import javafx.beans.binding.Bindings;
import javafx.beans.property.ReadOnlyObjectProperty;
import javafx.beans.property.ReadOnlyObjectWrapper;
import javafx.collections.ObservableList;
import javafx.scene.control.ListView;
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
import org.jetbrains.annotations.NotNull;

import java.nio.file.Path;
import java.util.List;

import static org.jackhuang.hmcl.util.i18n.I18n.i18n;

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

    private static class GameList extends ListPaneBase<GameListItem> {
        private final WeakListenerHolder listenerHolder = new WeakListenerHolder();

        public GameList() {
            GameDirectoryManager.registerVersionsListener(this::loadVersions);
            setOnFailedAction(e -> Instances.addNewGame());
            initializeView();
        }

        @Override
        protected ItemCell<GameListItem> createItemCell(@NotNull ListView<GameListItem> listView) {
            return new GameListCell(listView);
        }

        /// Configures the list and its page actions.
        private void initializeView() {
            getStyleClass().add("notice-pane");

            setToolbarButtons(List.of(
                    createRefreshButton(this::refreshList),
                    createToolbarButton(i18n("install.new_game"), SVG.DOWNLOAD, Instances::addNewGame),
                    createToolbarButton(i18n("install.modpack"), SVG.PACKAGE2, Instances::importModpack)
            ));
            enableSearch((item, predicate) -> predicate.test(item.getId()));
            setEmptyPlaceholder("");
        }

        @FXThread
        private void loadVersions(HMCLGameRepository repository) {
            listenerHolder.clear();
            setLoading(true);
            setFailedReason(null);

            List<GameListItem> instanceItems = repository.getDisplayInstances()
                    .map(GameListItem::new)
                    .toList();

            getSourceItems().setAll(instanceItems);

            if (instanceItems.isEmpty()) {
                setFailedReason(i18n("instance.empty.hint"));
            }

            setLoading(false);
            scrollToSelected();
        }

        /// Scrolls the list view to the currently selected instance.
        public void scrollToSelected() {
            ObservableList<GameListItem> items = getItems();
            for (int i = 0; i < items.size(); i++) {
                if (items.get(i).selectedProperty().get()) {
                    getListView().scrollTo(i);
                    break;
                }
            }
        }

        public void refreshList() {
            setLoading(true);
            GameDirectoryManager.getSelectedRepository().refreshAsync()
                    .whenCompleteAsync(Schedulers.javafx(), (ignored, exception) -> setLoading(false))
                    .start();
        }

    }
}
