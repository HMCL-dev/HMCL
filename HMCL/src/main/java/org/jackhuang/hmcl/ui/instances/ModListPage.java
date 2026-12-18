// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.instances;

import com.jfoenix.controls.*;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.beans.InvalidationListener;
import javafx.beans.WeakInvalidationListener;
import javafx.beans.binding.Bindings;
import javafx.beans.property.BooleanProperty;
import javafx.beans.property.ReadOnlyBooleanProperty;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.beans.value.ObservableValue;
import javafx.collections.FXCollections;
import javafx.collections.ListChangeListener;
import javafx.collections.ObservableList;
import javafx.collections.transformation.FilteredList;
import javafx.css.PseudoClass;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.image.Image;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.text.Text;
import javafx.scene.text.TextFlow;
import javafx.stage.FileChooser;
import javafx.util.Duration;
import org.jackhuang.hmcl.addon.AddonLoader;
import org.jackhuang.hmcl.addon.AddonProjectInfoRegistry;
import org.jackhuang.hmcl.addon.RemoteAddon;
import org.jackhuang.hmcl.addon.RemoteAddonRepository;
import org.jackhuang.hmcl.addon.mod.LocalModFile;
import org.jackhuang.hmcl.addon.mod.ModLoaderType;
import org.jackhuang.hmcl.addon.mod.ModManager;
import org.jackhuang.hmcl.addon.mod.ModProjectInfo;
import org.jackhuang.hmcl.addon.repository.CurseForgeRemoteAddonRepository;
import org.jackhuang.hmcl.addon.repository.ModrinthRemoteAddonRepository;
import org.jackhuang.hmcl.addon.update.AddonCheckUpdatesTask;
import org.jackhuang.hmcl.game.GameInstanceID;
import org.jackhuang.hmcl.game.HMCLGameInstance;
import org.jackhuang.hmcl.game.HMCLGameRepository;
import org.jackhuang.hmcl.image.ImageLoaders;
import org.jackhuang.hmcl.setting.DownloadProviders;
import org.jackhuang.hmcl.setting.GameDirectory;
import org.jackhuang.hmcl.setting.GameInstanceIconType;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.ui.*;
import org.jackhuang.hmcl.ui.animation.AnimationUtils;
import org.jackhuang.hmcl.ui.animation.ContainerAnimations;
import org.jackhuang.hmcl.ui.animation.TransitionPane;
import org.jackhuang.hmcl.ui.construct.*;
import org.jackhuang.hmcl.util.Lazy;
import org.jackhuang.hmcl.util.Pair;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.TaskCancellationAction;
import org.jackhuang.hmcl.util.i18n.I18n;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.NetworkUtils;
import org.jackhuang.hmcl.util.javafx.ItemPropertyAsyncCache;
import org.jackhuang.hmcl.util.versioning.GameVersionNumber;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;

import static org.jackhuang.hmcl.ui.FXUtils.onEscPressed;
import static org.jackhuang.hmcl.util.Lang.mapOf;
import static org.jackhuang.hmcl.util.Pair.pair;
import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Displays and manages the local mods of the selected game instance.
public final class ModListPage extends ListPaneBase<ModListPage.ModInfoObject> implements PageAware {
    /// Switches between toolbar modes.
    private final TransitionPane toolbarPane = new TransitionPane();
    /// Actions available while browsing.
    private final HBox toolbarNormal = new HBox();
    /// Actions on the selected items.
    private final HBox toolbarSelecting = new HBox();
    /// Toolbar containing the search input.
    private final HBox searchBar = new HBox();
    /// Text used to filter the list.
    private final JFXTextField searchField = new JFXTextField();
    /// Whether the search mechanism is currently active.
    private final BooleanProperty isSearching = new SimpleBooleanProperty(false);
    /// Timer for debouncing search input to avoid executing search on every keystroke.
    private final PauseTransition searchPause = new PauseTransition(Duration.millis(100));

    /// All loaded items before search filtering.
    private final ObservableList<ModInfoObject> sourceItems = FXCollections.observableArrayList();

    /// Source items matching the current search.
    private final FilteredList<ModInfoObject> filteredItems = new FilteredList<>(sourceItems);

    private final ReentrantLock lock = new ReentrantLock();
    private final WeakListenerHolder listenerHolder = new WeakListenerHolder();

    /// Pauses or resumes update checks for the selected mods.
    private final JFXButton pinSelected = createToolbarButton(i18n("mods.pin"), SVG.PAUSE, () ->
            setPinned(getListView().getSelectionModel().getSelectedItems(), !allSelectedPinned()));

    private ModManager modManager;
    private @Nullable HMCLGameInstance gameInstance;

    final EnumSet<ModLoaderType> supportedLoaders = EnumSet.noneOf(ModLoaderType.class);

    private long modLoadRequestId;

    /// Creates a mod list that reloads when `instanceContext` changes.
    ///
    /// @param instanceContext the parent page's instance property
    public ModListPage(ObservableValue<? extends HMCLGameInstance.Optional> instanceContext) {
        Objects.requireNonNull(instanceContext, "instanceContext");
        FXUtils.applyDragListener(this, it -> ModManager.MOD_EXTENSIONS.contains(FileUtils.getExtension(it).toLowerCase(Locale.ROOT)), mods -> {
            mods.forEach(it -> {
                try {
                    modManager.addMod(it);
                } catch (IOException | IllegalArgumentException e) {
                    LOG.warning("Unable to parse mod file " + it, e);
                }
            });
            loadMods(modManager);
        });

        listenerHolder.add(FXUtils.onWeakChangeAndOperate(instanceContext, current -> {
            if (current != null) {
                loadInstance(current);
            }
        }));

        initializeView();
    }

    @Override
    protected ItemCell<ModInfoObject> createItemCell(ListView<ModInfoObject> listView) {
        return new ModListPage.ModCell(listView, this);
    }

    /// Configures the list and its page actions.
    private void initializeView() {
        getStyleClass().add("notice-pane");
        var listView = getListView();
        listView.setItems(filteredItems);

        {

            // Search Bar
            searchBar.setAlignment(Pos.CENTER);
            searchBar.setPadding(new Insets(0, 5, 0, 5));
            searchField.setPromptText(i18n("search"));
            HBox.setHgrow(searchField, Priority.ALWAYS);
            searchPause.setOnFinished(e -> search());
            searchField.textProperty().addListener((observable, oldValue, newValue) -> {
                if (isSearching.get() || !StringUtils.isBlank(newValue)) {
                    searchPause.setRate(1);
                    searchPause.playFromStart();
                }
            });

            JFXButton closeSearchBar = createToolbarButton(null, SVG.CLOSE,
                    () -> {
                        changeToolbar(toolbarNormal);

                        searchField.clear();
                        searchPause.stop();

                        isSearching.set(false);
                        filteredItems.setPredicate(null);
                    });

            onEscPressed(searchField, closeSearchBar::fire);

            searchBar.getChildren().setAll(searchField, closeSearchBar);

            JFXButton refreshButton = createToolbarButton(i18n("button.refresh"), SVG.REFRESH, this::refresh);
            refreshButton.disableProperty().bind(loadingProperty());

            // Toolbar Normal
            toolbarNormal.getChildren().setAll(
                    refreshButton,
                    createToolbarButton(i18n("mods.add"), SVG.ADD, this::add),
                    createToolbarButton(i18n("button.reveal_dir"), SVG.FOLDER_OPEN, this::openModFolder),
                    createToolbarButton(i18n("addon.check_update.button"), SVG.UPDATE, () ->
                            checkUpdates(
                                    listView.getItems().stream()
                                            .map(ModListPage.ModInfoObject::getModInfo)
                                            .toList()
                            )
                    ),
                    createToolbarButton(i18n("mods.download"), SVG.DOWNLOAD, this::download),
                    createToolbarButton(i18n("search"), SVG.SEARCH, () -> changeToolbar(searchBar))
            );

            // Toolbar Selecting

            // reason for not using selectAll() is that selectAll() first clears all selected then selects all, causing the toolbar to flicker
            var selectAll = createToolbarButton(i18n("button.select_all"), SVG.SELECT_ALL, () -> listView.getSelectionModel().selectRange(0, listView.getItems().size()));

            ListChangeListener<Object> listener = change -> {
                selectAll.setDisable(!listView.getItems().isEmpty()
                        && listView.getSelectionModel().getSelectedItems().size() == listView.getItems().size());
                updatePinSelectedButton();
            };

            listView.getSelectionModel().getSelectedItems().addListener(listener);
            listView.getItems().addListener(listener);

            toolbarSelecting.getChildren().setAll(
                    createToolbarButton(i18n("button.remove"), SVG.DELETE_FOREVER, () -> {
                        List<ModInfoObject> selectedMods = listView.getSelectionModel().getSelectedItems().stream()
                            .filter(Objects::nonNull)
                            .toList();

                        if (selectedMods.isEmpty()) return;

                        List<String> modNames = selectedMods.stream()
                            .map(mod -> {
                                LocalModFile modInfo = mod.getModInfo();
                                String name = modInfo.getName();
                                return StringUtils.normalizeWhitespaces(StringUtils.isBlank(name) ? modInfo.getFileName() : name);
                            })
                            .toList();

                        String message = modNames.size() == 1
                            ? i18n("mods.delete.confirm", modNames.get(0))
                            : i18n("mods.delete.confirm.multiple", modNames.size(), String.join("\n", modNames));

                        Controllers.confirmPlainText(message, i18n("button.remove"), () -> {
                            removeSelected(selectedMods);
                        }, null);
                    }),
                    createToolbarButton(i18n("mods.enable"), SVG.CHECK, () ->
                            setSelectedEnabled(listView.getSelectionModel().getSelectedItems(), true)),
                    createToolbarButton(i18n("mods.disable"), SVG.CLOSE, () ->
                            setSelectedEnabled(listView.getSelectionModel().getSelectedItems(), false)),
                    pinSelected,
                    createToolbarButton(i18n("addon.check_update.button"), SVG.UPDATE, () ->
                            checkUpdates(
                                    listView.getSelectionModel().getSelectedItems().stream()
                                            .map(ModListPage.ModInfoObject::getModInfo)
                                            .toList()
                            )
                    ),
                    selectAll,
                    createToolbarButton(i18n("button.cancel"), SVG.CANCEL, () ->
                            listView.getSelectionModel().clearSelection())
            );

            FXUtils.onChangeAndOperate(listView.getSelectionModel().selectedItemProperty(),
                    selectedItem -> {
                        if (selectedItem == null)
                            changeToolbar(isSearching.get() ? searchBar : toolbarNormal);
                        else
                            changeToolbar(toolbarSelecting);
                    });

            FXUtils.setOverflowHidden(toolbarPane, 8);

            setToolbar(toolbarPane);

            // Clear selection when pressing ESC
            addEventHandler(KeyEvent.KEY_PRESSED, e -> {
                if (e.getCode() == KeyCode.ESCAPE) {
                    if (listView.getSelectionModel().getSelectedItem() != null) {
                        listView.getSelectionModel().clearSelection();
                        e.consume();
                    }
                }
            });
        }

        {
            listView.getSelectionModel().setSelectionMode(SelectionMode.MULTIPLE);

            StackPane placeholderContainer = new StackPane();
            placeholderContainer.getStyleClass().add("notice-pane");
            Label placeholderLabel = new Label(i18n("mods.empty"));
            placeholderLabel.textProperty().bind(
                Bindings.createStringBinding(() -> {
                    if (isSearching.get()) {
                        return i18n("search.no_results_found");
                    } else {
                        return i18n("mods.empty");
                    }
                },
                isSearching)
            );
            placeholderContainer.getChildren().add(placeholderLabel);
            listView.setPlaceholder(placeholderContainer);

            listView.setOnContextMenuRequested(event -> {
                @Nullable ModInfoObject selectedItem = listView.getSelectionModel().getSelectedItem();
                if (selectedItem != null && listView.getSelectionModel().getSelectedItems().size() == 1) {
                    listView.getSelectionModel().clearSelection();
                    showModInfo(selectedItem);
                }
            });
        }
    }

    /// Opens mod details for the current instance, if one is selected.
    private void showModInfo(ModInfoObject item) {
        if (gameInstance != null) {
            Controllers.dialog(new ModInfoDialog(item, gameInstance));
        }
    }

    public void refresh() {
        if (isLoading()) return;

        loadMods(modManager);
    }

    public void loadInstance(HMCLGameInstance.Optional instance) {
        this.gameInstance = instance.instance();
        if (gameInstance == null) {
            return;
        }

        loadMods(gameInstance.getModManager());
    }

    /// Reloads the manager's files and saved pin states for the current request.
    private void loadMods(ModManager modManager) {
        long requestId = ++modLoadRequestId;

        setLoading(true);

        if (this.modManager != modManager) {
            sourceItems.clear();
        }
        this.modManager = modManager;

        CompletableFuture.supplyAsync(() -> {
            lock.lock();
            try {
                modManager.refresh();
                return modManager.getLocalFiles().stream()
                        .map(file -> new ModInfoObject(file, modManager.isPinned(file.getFile())))
                        .toList();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } finally {
                lock.unlock();
            }
        }, Schedulers.io()).whenCompleteAsync((list, exception) -> {
            if (this.modManager != modManager || requestId != modLoadRequestId) {
                return;
            }

            try {
                supportedLoaders.clear();
                supportedLoaders.addAll(modManager.getSupportedLoaders());

                if (exception == null) {
                    sourceItems.setAll(list);
                } else {
                    LOG.warning("Failed to load mods", exception);
                    sourceItems.clear();
                }
            } finally {
                setLoading(false);
            }
        }, Schedulers.javafx());
    }

    public void add() {
        FileChooser chooser = new FileChooser();
        chooser.setTitle(i18n("mods.add.title"));
        chooser.getExtensionFilters().setAll(new FileChooser.ExtensionFilter(i18n("extension.mod"), "*.jar", "*.zip", "*.litemod"));
        List<Path> res = Controllers.showOpenMultipleDialog(chooser);

        if (res == null) return;

        // It's guaranteed that succeeded and failed are thread safe here.
        List<String> succeeded = new ArrayList<>(res.size());
        List<String> failed = new ArrayList<>();

        Task.runAsync(() -> {
            for (Path file : res) {
                try {
                    modManager.addMod(file);
                    succeeded.add(FileUtils.getName(file));
                } catch (Exception e) {
                    LOG.warning("Unable to add mod " + file, e);
                    failed.add(FileUtils.getName(file));

                    // Actually addMod will not throw exceptions because FileChooser has already filtered files.
                }
            }
        }).whenCompleteAsync(Schedulers.javafx(), (ignored, failureCause) -> {
            List<String> prompt = new ArrayList<>(1);
            if (!succeeded.isEmpty())
                prompt.add(i18n("mods.add.success", String.join(", ", succeeded)));
            if (!failed.isEmpty())
                prompt.add(i18n("mods.add.failed", String.join(", ", failed)));
            Controllers.dialog(String.join("\n", prompt), i18n("mods.add"));
            loadMods(modManager);
        }).start();
    }

    void removeSelected(Collection<ModInfoObject> selectedItems) {
        List<String> failed = new ArrayList<>();
        selectedItems.stream()
                .filter(Objects::nonNull)
                .map(ModInfoObject::getModInfo)
                .forEach(info -> {
                    try {
                        info.delete();
                    } catch (IOException e) {
                        failed.add(info.getFile().toString());
                        LOG.warning("Failed to delete mod \"" + info.getId() + "\"", e);
                    }
                });
        loadMods(modManager);
        if (!failed.isEmpty())
            Controllers.dialog(i18n("mods.delete.failed") + "\n" + String.join(",\n", failed),
                    i18n("message.error"), MessageDialogPane.MessageType.ERROR);
    }

    void setSelectedEnabled(ObservableList<ModInfoObject> selectedItems, boolean enabled) {
        List<String> failed = new ArrayList<>();
        selectedItems.stream()
                .filter(Objects::nonNull)
                .map(ModInfoObject::getModInfo)
                .forEach(info -> {
                    try {
                        info.setActive(enabled);
                    } catch (IOException e) {
                        failed.add(info.getFile().toString());
                    }
                });
        if (!failed.isEmpty())
            Controllers.dialog(i18n("mods.toggle.failed") + "\n" + String.join(",\n", failed),
                    i18n("message.error"), MessageDialogPane.MessageType.ERROR);
    }

    public void openModFolder() {
        if (gameInstance != null) {
            FXUtils.openFolder(gameInstance.getModsDirectory());
        }
    }

    /// Persists the pin state of the given mods before updating the list and toolbar.
    private void setPinned(Collection<ModInfoObject> items, boolean pinned) {
        @Nullable ModManager manager = modManager;
        // Rows can outlive their instance while the list reloads.
        if (manager == null || gameInstance == null || isLoading()) {
            return;
        }

        try {
            manager.setPinned(items.stream()
                    .map(item -> item.getModInfo().getFile())
                    .toList(), pinned);
        } catch (IOException e) {
            LOG.warning("Unable to save pinned mods", e);
            Controllers.dialog(i18n("message.failed") + "\n" + e,
                    i18n("message.error"), MessageDialogPane.MessageType.ERROR);
            return;
        }

        for (ModInfoObject item : items) {
            item.setPinned(pinned);
        }
        updatePinSelectedButton();
    }

    /// Returns whether the selection is nonempty and every selected mod is pinned.
    private boolean allSelectedPinned() {
        ObservableList<ModInfoObject> selected = getListView().getSelectionModel().getSelectedItems();
        return !selected.isEmpty() && selected.stream().allMatch(ModInfoObject::isPinned);
    }

    /// Updates the batch action to reflect the selected mods' pin states.
    private void updatePinSelectedButton() {
        boolean allPinned = allSelectedPinned();
        pinSelected.setText(i18n(allPinned ? "mods.unpin" : "mods.pin"));
        pinSelected.setGraphic((allPinned ? SVG.PAUSE_FILL : SVG.PAUSE).createIcon(20));
    }

    /// Checks the supplied mods for updates and opens the results for the current instance.
    /// The target directory is retained even if this page switches instances during the check.
    /// Does nothing while the list is loading or no instance is selected.
    /// Pinned mods are skipped.
    ///
    /// @param mods the mods to check
    public void checkUpdates(Collection<LocalModFile> mods) {
        Objects.requireNonNull(mods);
        @Nullable HMCLGameInstance gameInstance = this.gameInstance;
        if (isLoading() || gameInstance == null) {
            return;
        }

        ModManager manager = gameInstance.getModManager();
        @Unmodifiable List<LocalModFile> targets = mods.stream()
                .filter(mod -> !manager.isPinned(mod.getFile()))
                .toList();
        if (targets.isEmpty()) {
            Controllers.dialog(i18n("mods.pin.nothing"));
            return;
        }

        Path modDirectory = manager.getDirectory();
        Runnable action = () -> Controllers.taskDialog(Task
                        .composeOptionalAsync(() -> {
                            GameVersionNumber version = gameInstance.getVersion();
                            if (version != GameVersionNumber.unknown()) {
                                return new AddonCheckUpdatesTask(DownloadProviders.getDownloadProvider(), version.toString(), targets);
                            } else {
                                LOG.warning("Failed to check for updates, due to unable to get instance game version");
                                return null;
                            }
                        })
                        .whenCompleteAsync(Schedulers.javafx(), (result, exception) -> {
                            if (exception instanceof CancellationException) return;
                            if (exception != null || result == null) {
                                Controllers.dialog(i18n("addon.check_update.failed_check"), i18n("message.failed"), MessageDialogPane.MessageType.ERROR);
                                if (exception != null) LOG.warning("Failed to check for updates", exception);
                            } else if (result.commonUpdates().isEmpty()) {
                                Controllers.dialog(i18n("addon.check_update.empty"));
                            } else {
                                Controllers.navigateForward(new AddonUpdatesPage(DownloadProviders.getDownloadProvider(), modDirectory, result));
                            }
                        })
                        .withStageHints(AddonCheckUpdatesTask.STAGE),
                i18n("addon.check_update"), TaskCancellationAction.NORMAL);

        if (gameInstance.isModpack()) {
            Controllers.confirm(
                    i18n("mods.update_modpack_mod.warning"), null,
                    MessageDialogPane.MessageType.WARNING,
                    action, null);
        } else {
            action.run();
        }
    }

    public void download() {
        if (gameInstance == null) {
            return;
        }
        Controllers.getDownloadPage().showModDownloads().selectInstance(gameInstance.getId());
        Controllers.navigate(Controllers.getDownloadPage());
    }

    public void rollback(LocalModFile from, LocalModFile to) {
        try {
            modManager.rollback(from, to);
            refresh();
        } catch (IOException ex) {
            Controllers.showToast(i18n("message.failed"));
        }
    }

    public GameDirectory getGameDirectory() {
        return gameInstance != null ? gameInstance.getRepository().getGameDirectory() : null;
    }

    public HMCLGameRepository getRepository() {
        return gameInstance != null ? gameInstance.getRepository() : null;
    }

    public GameInstanceID getInstanceId() {
        return gameInstance != null ? gameInstance.getId() : null;
    }

    /// Shows the requested toolbar and focuses the search input when appropriate.
    private void changeToolbar(HBox newToolbar) {
        Node oldToolbar = toolbarPane.getCurrentNode();
        if (newToolbar != oldToolbar) {
            toolbarPane.setContent(newToolbar, ContainerAnimations.FADE);
            if (newToolbar == searchBar) {
                Platform.runLater(searchField::requestFocus);
            }
        }
    }

    /// Applies the search text to the displayed items.
    private void search() {
        isSearching.set(true);

        String queryString = searchField.getText();
        if (StringUtils.isBlank(queryString)) {
            filteredItems.setPredicate(null);
        } else {
            Predicate<@Nullable String> predicate;
            try {
                predicate = StringUtils.compileQuery(queryString);
            } catch (Throwable e) {
                LOG.warning("Illegal regular expression", e);
                filteredItems.setPredicate(item -> false);
                return;
            }

            filteredItems.setPredicate(item -> {
                LocalModFile modInfo = item.getModInfo();
                return predicate.test(modInfo.getFileName())
                        || predicate.test(modInfo.getName())
                        || predicate.test(modInfo.getVersion())
                        || predicate.test(modInfo.getGameVersion())
                        || predicate.test(modInfo.getId())
                        || predicate.test(Objects.toString(modInfo.getModLoaderType()))
                        || predicate.test((item.getProjectInfo() != null ? item.getProjectInfo().displayName() : null));
            });
        }
    }

    /// Holds a local mod and its observable state for the list.
    public static final class ModInfoObject {
        private final LocalModFile localModFile;
        /// Matching project metadata, or null if the local mod cannot be identified.
        private final @Nullable ModProjectInfo projectInfo;

        /// Whether this mod is pinned to its current version.
        private final SimpleBooleanProperty pinned;

        private final ItemPropertyAsyncCache<Image, ModInfoObject> iconCache;

        /// Creates a list item with the mod's saved pin state.
        ModInfoObject(LocalModFile localModFile, boolean pinned) {
            this.localModFile = localModFile;
            this.projectInfo = AddonProjectInfoRegistry.MOD.getInfo(localModFile.getId(), localModFile.getName());
            this.pinned = new SimpleBooleanProperty(this, "pinned", pinned);

            this.iconCache = new ItemPropertyAsyncCache.Soft<>(this, this::loadIcon, this::getDefaultIcon);
        }

        public LocalModFile getModInfo() {
            return localModFile;
        }

        /// Whether the update check skips this mod.
        public boolean isPinned() {
            return pinned.get();
        }

        /// The pin state, which the list cells observe.
        public ReadOnlyBooleanProperty pinnedProperty() {
            return pinned;
        }

        /// Records the pin state once it was written to disk.
        private void setPinned(boolean pinned) {
            this.pinned.set(pinned);
        }

        /// Returns matching project metadata, or null if no project was found.
        public @Nullable ModProjectInfo getProjectInfo() {
            return projectInfo;
        }

        private Image getDefaultIcon() {
            return GameInstanceIconType.getIconType(this.localModFile.getModLoaderType()).getIcon();
        }

        /// Loads the icon, using the default icon if it is absent or invalid.
        private Image loadIcon() {
            Image icon = localModFile.loadIcon(ImageLoaders.DEFAULT);
            return FXUtils.isValidIcon(icon) ? icon : getDefaultIcon();
        }
    }

    /// Displays mod metadata with a scrollable description.
    private static final class ModInfoDialog extends JFXDialogLayout {

        /// Creates a dialog whose description viewport follows its content and the window height.
        ///
        /// @param modInfo the installed mod to display
        /// @param gameInstance the instance to use for downloads opened from this dialog
        ModInfoDialog(ModInfoObject modInfo, HMCLGameInstance gameInstance) {
            HBox titleContainer = new HBox();
            titleContainer.setSpacing(8);
            titleContainer.setPadding(new Insets(0, 0, 12, 0));

            var imageContainer = new ImageContainer(40);
            titleContainer.setAlignment(Pos.CENTER_LEFT);
            modInfo.iconCache.attachValue(imageContainer.imageProperty(), null);

            String displayName = modInfo.getModInfo().getName();
            if (modInfo.getProjectInfo() != null && I18n.isUseChinese()) {
                String chineseName = modInfo.getProjectInfo().mainName();
                if (StringUtils.containsChinese(chineseName)) {
                    if (StringUtils.isNotBlank(chineseName) && !displayName.equalsIgnoreCase(chineseName))
                        displayName = chineseName + " (" + displayName + ")";
                }
            }
            Text titleText = new Text(displayName);
            TextFlow title = new TextFlow(titleText);
            title.getStyleClass().add("title");

            StringJoiner subtitle = new StringJoiner("\n");
            subtitle.add(i18n("archive.file.name") + ": " + FileUtils.getName(modInfo.getModInfo().getFile()));
            if (StringUtils.isNotBlank(modInfo.getModInfo().getGameVersion())) {
                subtitle.add(i18n("mods.game.version") + ": " + modInfo.getModInfo().getGameVersion());
            }
            if (StringUtils.isNotBlank(modInfo.getModInfo().getVersion())) {
                subtitle.add(i18n("archive.version") + ": " + modInfo.getModInfo().getVersion());
            }
            if (StringUtils.isNotBlank(modInfo.getModInfo().getAuthors())) {
                subtitle.add(i18n("archive.author") + ": " + modInfo.getModInfo().getAuthors());
            }
            Label subtitleLabel = new Label(subtitle.toString());
            subtitleLabel.getStyleClass().add("subtitle");
            subtitleLabel.setWrapText(true);

            VBox details = new VBox(title, subtitleLabel);
            details.getStyleClass().add("two-line-list-item");
            details.setMaxWidth(Double.MAX_VALUE);
            HBox.setHgrow(details, Priority.ALWAYS);
            titleContainer.getChildren().setAll(imageContainer, details);
            setHeading(titleContainer);

            Label description = new Label(modInfo.getModInfo().getDescription().toString());
            description.setWrapText(true);
            FXUtils.copyOnDoubleClick(description);

            ScrollPane descriptionPane = new ScrollPane(description);
            ScrollUtils.installSmoothScrolling(descriptionPane);
            descriptionPane.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
            descriptionPane.setVbarPolicy(ScrollPane.ScrollBarPolicy.AS_NEEDED);
            descriptionPane.setFitToWidth(true);
            // Use the wrapped content height to request a readable viewport within the dialog size limit.
            descriptionPane.prefViewportHeightProperty().bind(Bindings.min(
                    description.heightProperty(),
                    Controllers.getDecorator().contentHeightProperty().multiply(0.5)));

            setBody(descriptionPane);

            Set<String> displayedLoaders = new LinkedHashSet<>();
            if (StringUtils.isNotBlank(modInfo.getModInfo().getId())) {
                for (Pair<String, ? extends RemoteAddonRepository> item : Arrays.asList(
                        pair("addon.curseforge", CurseForgeRemoteAddonRepository.getInstance()),
                        pair("addon.modrinth", ModrinthRemoteAddonRepository.getInstance())
                )) {
                    RemoteAddonRepository repository = item.getValue();
                    JFXHyperlink button = new JFXHyperlink(i18n(item.getKey()));
                    Task.runAsync(() -> {
                        Optional<RemoteAddon.Version> versionOptional = repository.getRemoteVersionByLocalFile(modInfo.getModInfo().getFile());
                        if (versionOptional.isPresent()) {
                            RemoteAddon remoteAddon = repository.getAddonById(DownloadProviders.getDownloadProvider(), versionOptional.get().projectId());
                            FXUtils.runInFX(() -> {
                                Set<String> tags = new LinkedHashSet<>();
                                for (AddonLoader loader : versionOptional.get().loaders()) {
                                    String tag = I18n.translateLoaderName(loader);
                                    if (tag != null) tags.add(tag);
                                }
                                for (String tag : tags) {
                                    if (displayedLoaders.add(tag)) {
                                        Label label = new Label(tag);
                                        label.getStyleClass().add("tag");
                                        title.getChildren().addAll(new Text(" "), label);
                                    }
                                }

                                button.setOnAction(e -> {
                                    fireEvent(new DialogCloseEvent());
                                    Controllers.navigate(new DownloadPage(
                                            new DownloadListPage(RemoteAddon.Type.MOD, repository),
                                            remoteAddon, HMCLGameInstance.Optional.of(gameInstance),
                                            org.jackhuang.hmcl.ui.download.DownloadPage.FOR_MOD));
                                });
                                button.setDisable(false);
                            });
                        }
                    }).start();
                    button.setDisable(true);
                    getActions().add(button);
                }
            }

            if (StringUtils.isNotBlank(modInfo.getModInfo().getUrl())) {
                JFXHyperlink officialPageButton = new JFXHyperlink(i18n("mods.url"));
                officialPageButton.setExternalLink(modInfo.getModInfo().getUrl());
                getActions().add(officialPageButton);
            }

            @Nullable String mcmodUrl = modInfo.getProjectInfo() != null ? modInfo.getProjectInfo().mcmodUrl() : null;
            if (mcmodUrl == null) {
                JFXHyperlink searchButton = new JFXHyperlink(i18n("mods.mcmod.search"));
                searchButton.setExternalLink(NetworkUtils.withQuery("https://search.mcmod.cn/s", mapOf(
                        pair("key", modInfo.getModInfo().getName()),
                        pair("site", "all"),
                        pair("filter", "0")
                )));
                getActions().add(searchButton);
            } else {
                JFXHyperlink mcmodButton = new JFXHyperlink(i18n("mods.mcmod.page"));
                mcmodButton.setExternalLink(mcmodUrl);
                getActions().add(mcmodButton);
            }

            JFXButton okButton = new JFXButton();
            okButton.getStyleClass().add("dialog-accept");
            okButton.setText(i18n("button.ok"));
            okButton.setOnAction(e -> fireEvent(new DialogCloseEvent()));
            getActions().add(okButton);

            onEscPressed(this, okButton::fire);
        }
    }

    private static final Lazy<PopupMenu> menu = new Lazy<>(PopupMenu::new);
    private static final Lazy<JFXPopup> popup = new Lazy<>(() -> new JFXPopup(menu.get()));

    /// Displays a mod's details and file actions in a reusable list row.
    private static final class ModCell extends ItemCell<ModInfoObject> {
        private static final PseudoClass WARNING = PseudoClass.getPseudoClass("warning");
        /// Marks disabled mod rows so CSS can style their inactive appearance.
        private static final PseudoClass INACTIVE = PseudoClass.getPseudoClass("inactive");
        /// Highlights [#pauseButton] when the mod skips update checks.
        private static final PseudoClass PINNED = PseudoClass.getPseudoClass("pinned");

        private final ModListPage page;

        private final ImageContainer imageContainer = new ImageContainer(32);
        private final TwoLineListItem content = new TwoLineListItem();
        private final JFXButton restoreButton = FXUtils.newToggleButton4(SVG.RESTORE);
        /// Toggles update checks for the mod shown in this row.
        private final JFXButton pauseButton = FXUtils.newToggleButton4(SVG.PAUSE);
        /// Tooltip of [#pauseButton].
        private final Tooltip pauseTooltip = new Tooltip(i18n("mods.pin"));
        private final JFXButton revealButton = FXUtils.newToggleButton4(SVG.FOLDER);
        private final JFXButton infoButton = FXUtils.newToggleButton4(SVG.INFO);
        private final JFXSwitch activeSwitch = new JFXSwitch();

        /// Synchronizes row visuals and switch selection when the observed mod's active state changes.
        private final InvalidationListener activeListener = obs -> {
            @Nullable ModInfoObject item = getItem();
            if (item != null) {
                updateActiveState(item.getModInfo().isActive());
            }
        };
        private final WeakInvalidationListener weakActiveListener = new WeakInvalidationListener(activeListener);
        private @Nullable ReadOnlyBooleanProperty observedActiveProperty;

        /// Updates the pause button when the current mod's pin state changes.
        private final InvalidationListener pinnedListener = obs -> {
            @Nullable ModInfoObject item = getItem();
            if (item != null) {
                applyPinState(item.isPinned());
            }
        };
        /// Allows a mod's property to observe this cell without retaining it.
        private final WeakInvalidationListener weakPinnedListener = new WeakInvalidationListener(pinnedListener);
        /// Pin property of the current mod, or null when no mod is displayed.
        private @Nullable ReadOnlyBooleanProperty observedPinnedProperty;

        private Tooltip warningTooltip;

        /// Whether the update checks of this row are disabled.
        private boolean updatesDisabled;

        /// Creates a selectable mod row with file actions for the supplied page.
        ModCell(ListView<ModInfoObject> listView, ModListPage page) {
            super(listView);
            this.page = page;

            getStyleClass().add("mod-info-list-cell");

            HBox container = new HBox(8);
            container.setPickOnBounds(false);
            container.setAlignment(Pos.CENTER_LEFT);
            container.setPadding(new Insets(0, 8, 0, 8));
            HBox.setHgrow(content, Priority.ALWAYS);
            setSelectable();

            imageContainer.setImage(GameInstanceIconType.COMMAND.getIcon());

            pauseButton.getStyleClass().add("pause-button");
            FXUtils.installFastTooltip(pauseButton, pauseTooltip);
            pauseButton.managedProperty().bind(pauseButton.visibleProperty());
            hoverProperty().addListener(obs -> refreshPauseButton());
            refreshPauseButton();
            FXUtils.installFastTooltip(restoreButton, i18n("mods.restore"));
            FXUtils.installFastTooltip(revealButton, i18n("reveal.in_file_manager"));

            // free up space when not visible
            restoreButton.managedProperty().bind(restoreButton.visibleProperty());

            HBox actions = new HBox();
            actions.setAlignment(Pos.CENTER);
            actions.getChildren().setAll(restoreButton, pauseButton, revealButton, infoButton, activeSwitch);

            activeSwitch.setSize(20);
            activeSwitch.setMinSize(30, 30);
            activeSwitch.setPrefSize(30, 30);
            activeSwitch.setMaxSize(30, 30);
            HBox.setMargin(activeSwitch, new Insets(0, 0, 0, 6));

            container.getChildren().setAll(imageContainer, content, actions);

            StackPane.setMargin(container, new Insets(8));
            setContent(container);
        }

        /// Displays mod details and observes the active and pin states for the current item.
        @Override
        protected void updateListItem(@Nullable ModInfoObject dataItem) {
            if (observedActiveProperty != null) {
                observedActiveProperty.removeListener(weakActiveListener);
                observedActiveProperty = null;
            }
            if (observedPinnedProperty != null) {
                observedPinnedProperty.removeListener(weakPinnedListener);
                observedPinnedProperty = null;
            }

            pseudoClassStateChanged(WARNING, false);
            if (warningTooltip != null) {
                Tooltip.uninstall(this, warningTooltip);
                warningTooltip = null;
            }

            if (dataItem == null) {
                pseudoClassStateChanged(INACTIVE, false);
                pauseButton.setOnAction(null);
                applyPinState(false);
                return;
            }

            List<String> warning = new ArrayList<>();

            var tags = new ArrayList<Tag>(2);

            LocalModFile modInfo = dataItem.getModInfo();
            @Nullable ModProjectInfo projectInfo = dataItem.getProjectInfo();

            ModLoaderType modLoaderType = modInfo.getModLoaderType();

            dataItem.iconCache.attachValue(imageContainer.imageProperty(), new WeakReference<>(itemProperty()));

            String displayName = modInfo.getName();
            if (projectInfo != null && I18n.isUseChinese()) {
                String chineseName = projectInfo.mainName();
                if (StringUtils.containsChinese(chineseName)) {
                    if (StringUtils.isNotBlank(chineseName) && !displayName.equalsIgnoreCase(chineseName))
                        displayName = chineseName + " (" + displayName + ")";
                }
            }
            content.setTitle(displayName);

            StringJoiner joiner = new StringJoiner(" | ");
            if (modLoaderType != ModLoaderType.UNKNOWN && StringUtils.isNotBlank(modInfo.getId()))
                joiner.add(modInfo.getId());

            joiner.add(FileUtils.getName(modInfo.getFile()));

            content.setSubtitle(joiner.toString());

            if (modLoaderType == ModLoaderType.UNKNOWN) {
                tags.add(Tag.warning(i18n("mods.unknown")));
            } else if (!page.supportedLoaders.contains(modLoaderType)) {
                warning.add(i18n("mods.warning.loader_mismatch"));
                tags.add(Tag.warning(I18n.translateLoaderType(dataItem.getModInfo().getModLoaderType())));
            }

            String modVersion = modInfo.getVersion();
            if (StringUtils.isNotBlank(modVersion) && !"${version}".equals(modVersion)) {
                tags.add(new Tag(modVersion));
            }

            content.getTags().setAll(tags);

            (observedActiveProperty = modInfo.activeProperty()).addListener(weakActiveListener);
            activeSwitch.setDisableAnimation(true);
            updateActiveState(modInfo.isActive());
            activeSwitch.setOnAction(event -> {
                try {
                    modInfo.setActive(activeSwitch.isSelected());
                } catch (IOException e) {
                    LOG.warning("Unable to change state of mod file " + modInfo.getFile(), e);
                    Controllers.showToast(i18n("mods.toggle.failed"));
                } finally {
                    activeSwitch.setSelected(modInfo.isActive());
                }
            });
            activeSwitch.setDisableAnimation(!AnimationUtils.isAnimationEnabled());
            restoreButton.setVisible(!modInfo.getMod().getOldFiles().isEmpty());
            restoreButton.setOnAction(e -> {
                menu.get().getContent().setAll(modInfo.getMod().getOldFiles().stream()
                        .map(localModFile -> new IconedMenuItem(null, localModFile.getVersion(),
                                () -> page.rollback(modInfo, localModFile),
                                popup.get()))
                        .toList()
                );

                popup.get().show(restoreButton, JFXPopup.PopupVPosition.TOP, JFXPopup.PopupHPosition.RIGHT, 0, restoreButton.getHeight());
            });
            revealButton.setOnAction(e -> FXUtils.showFileInExplorer(modInfo.getFile()));
            infoButton.setOnAction(e -> page.showModInfo(dataItem));

            pauseButton.setDisable(modInfo.isOld());
            (observedPinnedProperty = dataItem.pinnedProperty()).addListener(weakPinnedListener);
            applyPinState(dataItem.isPinned());
            pauseButton.setOnAction(e -> page.setPinned(List.of(dataItem), !dataItem.isPinned()));

            if (!warning.isEmpty()) {
                pseudoClassStateChanged(WARNING, true);

                //noinspection ConstantValue
                this.warningTooltip = warning.size() == 1
                        ? new Tooltip(warning.get(0))
                        : new Tooltip(String.join("\n", warning));
                FXUtils.installFastTooltip(this, warningTooltip);
            }
        }

        /// Updates the row's inactive pseudo-class and switch selection for the given active state.
        private void updateActiveState(boolean active) {
            pseudoClassStateChanged(INACTIVE, !active);
            activeSwitch.setSelected(active);
        }

        /// Mirrors the mod's pin state on [#pauseButton].
        private void applyPinState(boolean pinned) {
            updatesDisabled = pinned;
            pauseButton.setGraphic((pinned ? SVG.PAUSE_FILL : SVG.PAUSE).createIcon());
            pauseButton.pseudoClassStateChanged(PINNED, pinned);
            pauseTooltip.setText(i18n(pinned ? "mods.unpin" : "mods.pin"));
            refreshPauseButton();
        }

        /// Shows [#pauseButton] on nonempty rows that are hovered or pinned.
        private void refreshPauseButton() {
            pauseButton.setVisible(!isEmpty() && getItem() != null && (isHover() || updatesDisabled));
        }
    }
}
