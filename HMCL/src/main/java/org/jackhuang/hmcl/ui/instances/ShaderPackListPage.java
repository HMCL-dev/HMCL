// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.instances;

import com.jfoenix.controls.JFXButton;
import com.jfoenix.controls.JFXDialogLayout;
import com.jfoenix.controls.JFXTextField;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.beans.binding.Bindings;
import javafx.beans.value.ObservableValue;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.collections.transformation.FilteredList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.image.Image;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.stage.FileChooser;
import javafx.util.Duration;
import org.jackhuang.hmcl.addon.RemoteAddon;
import org.jackhuang.hmcl.addon.RemoteAddonRepository;
import org.jackhuang.hmcl.addon.repository.CurseForgeRemoteAddonRepository;
import org.jackhuang.hmcl.addon.repository.ModrinthRemoteAddonRepository;
import org.jackhuang.hmcl.addon.shader.ShaderLoaderType;
import org.jackhuang.hmcl.addon.shader.ShaderPackFile;
import org.jackhuang.hmcl.addon.shader.ShaderPackManager;
import org.jackhuang.hmcl.game.HMCLGameInstance;
import org.jackhuang.hmcl.image.ImageLoaders;
import org.jackhuang.hmcl.setting.DownloadProviders;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.ui.*;
import org.jackhuang.hmcl.ui.animation.ContainerAnimations;
import org.jackhuang.hmcl.ui.animation.TransitionPane;
import org.jackhuang.hmcl.ui.construct.*;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.i18n.I18n;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.javafx.ItemPropertyAsyncCache;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.PatternSyntaxException;

import static org.jackhuang.hmcl.ui.FXUtils.onEscPressed;
import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Lists, imports and removes shader packs for the selected game instance.
/// Page actions run on the JavaFX application thread. File operations run in the background.
@NotNullByDefault
public final class ShaderPackListPage extends ListPaneBase<ShaderPackListPage.ShaderPackInfoObject> {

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
    /// Whether clearing the selection should return to the search field.
    private boolean searching;
    /// Timer for debouncing search input to avoid executing search on every keystroke.
    private final PauseTransition searchPause = new PauseTransition(Duration.millis(100));

    /// All loaded items before search filtering.
    private final ObservableList<ShaderPackInfoObject> sourceItems = FXCollections.observableArrayList();

    /// Source items matching the current search.
    private final FilteredList<ShaderPackInfoObject> filteredItems = new FilteredList<>(sourceItems);

    /// Keeps the weak instance listener alive while this page is in use.
    private final WeakListenerHolder listenerHolder = new WeakListenerHolder();
    /// The selected instance's manager, or `null` when no instance is selected.
    private @Nullable ShaderPackManager shaderPackManager;
    /// Identifies the latest scan so an older result cannot replace it.
    private int refreshId;

    /// Creates a page that follows the parent page's instance selection.
    /// A missing context or an empty selection clears the list.
    public ShaderPackListPage(ObservableValue<? extends HMCLGameInstance.@Nullable Optional> instanceContext) {
        initializeView();

        // Drag-over events run on the FX thread. Leave archive inspection to the import task.
        FXUtils.applyDragListener(this, file -> shaderPackManager != null &&
                (Files.isDirectory(file) || "zip".equalsIgnoreCase(FileUtils.getExtension(file))), this::addFiles);

        listenerHolder.onWeakChangeAndOperate(instanceContext, current -> {
            @Nullable HMCLGameInstance instance = current == null ? null : current.instance();
            shaderPackManager = instance == null ? null : instance.getShaderPackManager();
            sourceItems.clear();
            refresh();
        });
    }

    /// Creates a selectable shader pack row.
    @Override
    protected ItemCell<ShaderPackInfoObject> createItemCell(ListView<ShaderPackInfoObject> listView) {
        return new ShaderPackListCell(listView);
    }

    /// Configures the list and its page actions.
    private void initializeView() {
        getStyleClass().add("notice-pane");
        var listView = getListView();
        listView.setItems(filteredItems);

        var selection = listView.getSelectionModel();
        selection.setSelectionMode(SelectionMode.MULTIPLE);

        // selectAll() clears the selection first, causing the toolbar to flicker.
        var selectAllButton = createToolbarButton(i18n("button.select_all"), SVG.SELECT_ALL, () ->
                selection.selectRange(0, filteredItems.size()));
        selectAllButton.disableProperty().bind(Bindings.size(selection.getSelectedItems()).isEqualTo(Bindings.size(filteredItems)));
        toolbarSelecting.getChildren().setAll(
                createToolbarButton(i18n("button.remove"), SVG.DELETE_FOREVER, this::removeSelected),
                selectAllButton,
                createToolbarButton(i18n("button.cancel"), SVG.CANCEL, selection::clearSelection)
        );

        searchBar.setAlignment(Pos.CENTER);
        searchBar.setPadding(new Insets(0, 5, 0, 5));
        searchField.setPromptText(i18n("search"));
        HBox.setHgrow(searchField, Priority.ALWAYS);
        searchPause.setOnFinished(e -> search());
        FXUtils.onChange(searchField.textProperty(), text -> searchPause.playFromStart());

        JFXButton closeSearchBar = createToolbarButton(null, SVG.CLOSE, () -> {
            searching = false;
            searchField.clear();
            searchPause.stop();
            filteredItems.setPredicate(null);
            changeToolbar(toolbarNormal);
        });
        onEscPressed(searchField, closeSearchBar::fire);
        searchBar.getChildren().setAll(searchField, closeSearchBar);

        toolbarNormal.setAlignment(Pos.CENTER_LEFT);
        toolbarNormal.setPickOnBounds(false);
        toolbarNormal.getChildren().setAll(
                createToolbarButton(i18n("button.refresh"), SVG.REFRESH, this::refresh),
                createToolbarButton(i18n("shaderpack.add"), SVG.ADD, this::onAddFiles),
                createToolbarButton(i18n("button.reveal_dir"), SVG.FOLDER_OPEN, this::onOpenFolder),
                createToolbarButton(i18n("download"), SVG.DOWNLOAD, this::onDownload),
                createToolbarButton(i18n("search"), SVG.SEARCH, () -> {
                    searching = true;
                    changeToolbar(searchBar);
                })
        );

        FXUtils.onChangeAndOperate(selection.selectedItemProperty(), selectedItem -> {
            if (selectedItem == null)
                changeToolbar(searching ? searchBar : toolbarNormal);
            else
                changeToolbar(toolbarSelecting);
        });
        FXUtils.setOverflowHidden(toolbarPane, 8);
        setToolbar(toolbarPane);

        addEventHandler(KeyEvent.KEY_PRESSED, e -> {
            if (e.getCode() == KeyCode.ESCAPE && !selection.isEmpty()) {
                selection.clearSelection();
                e.consume();
            }
        });

        Label placeholderLabel = new Label();
        placeholderLabel.textProperty().bind(Bindings.when(filteredItems.predicateProperty().isNull())
                .then(i18n("shaderpack.empty")).otherwise(i18n("search.no_results_found")));
        StackPane placeholderContainer = new StackPane(placeholderLabel);
        placeholderContainer.getStyleClass().add("notice-pane");
        listView.setPlaceholder(placeholderContainer);
    }

    /// Scans the current instance in the background. Only the most recent scan
    /// can replace the list or clear it after a failure.
    private void refresh() {
        int request = ++refreshId;
        @Nullable ShaderPackManager manager = shaderPackManager;
        if (manager == null) {
            setLoading(false);
            return;
        }

        setLoading(true);
        Task.supplyAsync(Schedulers.io(), () -> {
            manager.refresh();
            return manager.getLocalFiles().stream().map(ShaderPackInfoObject::new).toList();
        }).whenCompleteAsync(Schedulers.javafx(), (@Nullable @Unmodifiable List<ShaderPackInfoObject> result, @Nullable Throwable error) -> {
            if (request != refreshId)
                return;

            if (result != null) {
                sourceItems.setAll(result);
            } else {
                LOG.warning("Failed to load shader packs", error);
                sourceItems.clear();
            }
            setLoading(false);
        }).start();
    }

    /// Imports the dropped or selected paths into the instance selected at submission.
    /// Reports failed paths together and refreshes the list if the instance is still current.
    private void addFiles(@Unmodifiable List<Path> files) {
        @Nullable ShaderPackManager manager = shaderPackManager;
        if (manager == null)
            return;

        List<Path> failures = new ArrayList<>();
        Task.runAsync(Schedulers.io(), () -> {
            for (Path file : files) {
                try {
                    if (manager.getDirectory().toAbsolutePath().normalize().startsWith(file.toAbsolutePath().normalize()))
                        throw new IllegalArgumentException("Cannot import a directory into itself");
                    manager.importShaderPack(file);
                } catch (Exception e) {
                    LOG.warning("Failed to add shader pack " + file, e);
                    failures.add(file);
                }
            }
        }).whenCompleteAsync(Schedulers.javafx(), (@Nullable Void ignored, @Nullable Throwable error) -> {
            if (!failures.isEmpty()) {
                StringBuilder message = new StringBuilder(i18n("shaderpack.add.failed"));
                for (Path file : failures)
                    message.append('\n').append(file);
                Controllers.dialog(message.toString(), i18n("message.error"), MessageDialogPane.MessageType.ERROR);
            }
            if (manager == shaderPackManager)
                refresh();
        }).start();
    }

    /// Requests confirmation for a snapshot of the selection. Cancels the removal
    /// if the instance changes before confirmation.
    private void removeSelected() {
        @Nullable ShaderPackManager manager = shaderPackManager;
        if (manager == null)
            return;

        @Unmodifiable List<ShaderPackFile> files = getListView().getSelectionModel().getSelectedItems().stream()
                .map(ShaderPackInfoObject::getFile).toList();
        Controllers.confirm(i18n("button.remove.confirm"), i18n("button.remove"), () -> {
            if (manager != shaderPackManager)
                return;

            Task.runAsync(Schedulers.io(), () -> manager.removeShaderPacks(files))
                    .whenCompleteAsync(Schedulers.javafx(), (@Nullable Void ignored, @Nullable Throwable error) -> {
                        if (error != null) {
                            LOG.warning("Failed to delete shader packs", error);
                            Controllers.dialog(i18n("shaderpack.delete.failed"), i18n("message.error"), MessageDialogPane.MessageType.ERROR);
                        }
                        if (manager == shaderPackManager)
                            refresh();
                    }).start();
        }, null);
    }

    /// Opens the ZIP file chooser and imports the selected archives.
    private void onAddFiles() {
        @Nullable ShaderPackManager manager = shaderPackManager;
        if (manager == null)
            return;

        FileChooser fileChooser = new FileChooser();
        fileChooser.setTitle(i18n("shaderpack.add"));
        fileChooser.getExtensionFilters().add(new FileChooser.ExtensionFilter(i18n("extension.shaderpack"), "*.zip"));
        @Nullable @Unmodifiable List<Path> files = Controllers.showOpenMultipleDialog(fileChooser);
        if (manager == shaderPackManager && files != null && !files.isEmpty())
            addFiles(files);
    }

    /// Opens shader pack downloads with the displayed instance selected.
    private void onDownload() {
        if (shaderPackManager == null)
            return;
        var downloads = Controllers.getDownloadPage();
        downloads.showShaderDownloads().selectInstance(shaderPackManager.getInstance().getId());
        Controllers.navigate(downloads);
    }

    /// Opens the selected instance's shader pack directory, creating it if necessary.
    private void onOpenFolder() {
        if (shaderPackManager != null)
            FXUtils.openFolder(shaderPackManager.getDirectory());
    }

    /// Shows the requested toolbar and focuses the search field when entering search mode.
    private void changeToolbar(HBox toolbar) {
        if (toolbar != toolbarPane.getCurrentNode()) {
            toolbarPane.setContent(toolbar, ContainerAnimations.FADE);
            if (toolbar == searchBar)
                Platform.runLater(searchField::requestFocus);
        }
    }

    /// Filters by file name, pack name, version or description. An invalid regular
    /// expression matches no items.
    private void search() {
        String query = searchField.getText();
        if (query.isBlank()) {
            filteredItems.setPredicate(null);
            return;
        }

        Predicate<@Nullable String> predicate;
        try {
            predicate = StringUtils.compileQuery(query);
        } catch (PatternSyntaxException e) {
            filteredItems.setPredicate(item -> false);
            return;
        }

        filteredItems.setPredicate(item -> {
            var file = item.getFile();
            return predicate.test(FileUtils.getName(file.getFile()))
                    || predicate.test(file.getName())
                    || predicate.test(file.getMeta().version())
                    || predicate.test(file.getMeta().description());
        });
    }

    /// A local shader pack and its lazily loaded icon, shared by the row and details dialog.
    @NotNullByDefault
    public static final class ShaderPackInfoObject {
        /// The pack captured by the scan that produced this item.
        private final ShaderPackFile file;
        /// Loads the icon on demand and supplies a placeholder while it is loading.
        private final ItemPropertyAsyncCache<Image, ShaderPackInfoObject> iconCache;

        /// Creates an item without decoding its icon.
        private ShaderPackInfoObject(ShaderPackFile file) {
            this.file = file;
            this.iconCache = new ItemPropertyAsyncCache.Soft<>(this, this::loadIcon, this::getDefaultIcon);
        }

        /// Returns the local pack represented by this item.
        public ShaderPackFile getFile() {
            return file;
        }

        /// Sets the pack name and displays each candidate loader separately in declaration order.
        private void setHeading(TwoLineListItem title) {
            title.setTitle(file.getName());
            title.getTags().clear();
            file.getPossibleLoaders().stream().sorted().map(I18n::translateLoaderType).forEach(title::addTag);
            @Nullable String version = file.getMeta().version();
            if (StringUtils.isNotBlank(version))
                title.addTag(version);
        }

        /// Returns the default icon for the pack's inferred shader loaders.
        private Image getDefaultIcon() {
            return FXUtils.newBuiltinImage("/assets/img/unknown_pack.png");
        }

        /// Loads the pack icon, falling back to the default for missing or invalid images.
        private Image loadIcon() {
            @Nullable Image icon = file.loadIcon(ImageLoaders.DEFAULT);
            return FXUtils.isValidIcon(icon) ? icon : getDefaultIcon();
        }
    }

    /// A reusable row with file and pack information actions.
    @NotNullByDefault
    private static final class ShaderPackListCell extends ItemCell<ShaderPackInfoObject> {
        /// Displays the current pack's icon.
        private final ImageContainer imageContainer = new ImageContainer(24);
        /// Displays the pack name, description and tags.
        private final TwoLineListItem content = new TwoLineListItem();
        /// Reveals the pack in the file manager.
        private final JFXButton btnReveal = FXUtils.newToggleButton4(SVG.FOLDER);
        /// Opens the pack details.
        private final JFXButton btnInfo = FXUtils.newToggleButton4(SVG.INFO);

        /// Creates a selectable row that opens details on a secondary click.
        ShaderPackListCell(ListView<ShaderPackInfoObject> listView) {
            super(listView);

            HBox root = new HBox(8);
            root.setPickOnBounds(false);
            root.setAlignment(Pos.CENTER_LEFT);

            HBox.setHgrow(content, Priority.ALWAYS);
            FXUtils.installFastTooltip(btnReveal, i18n("reveal.in_file_manager"));

            root.getChildren().setAll(imageContainer, content, btnReveal, btnInfo);

            setSelectable();
            onRightClick(btnInfo::fire);

            StackPane.setMargin(root, new Insets(8));
            setContent(root);
        }

        /// Displays the new pack or releases actions referencing the previous item.
        @Override
        protected void updateListItem(@Nullable ShaderPackInfoObject item) {
            if (item == null) {
                btnReveal.setOnAction(null);
                btnInfo.setOnAction(null);
                imageContainer.imageProperty().set(null);
                return;
            }

            ShaderPackFile file = item.getFile();
            item.iconCache.attachValue(imageContainer.imageProperty(), new WeakReference<>(itemProperty()));
            item.setHeading(content);
            content.setSubtitle(Objects.requireNonNullElse(file.getMeta().description(), ""));
            btnReveal.setOnAction(event -> FXUtils.showFileInExplorer(file.getFile()));
            btnInfo.setOnAction(event -> Controllers.dialog(new ShaderPackInfoDialog(item)));
        }
    }

    /// Displays local metadata and links to matching repository projects.
    @NotNullByDefault
    private static final class ShaderPackInfoDialog extends JFXDialogLayout {

        /// Creates a scrollable description and starts project lookups for the selected pack.
        ShaderPackInfoDialog(ShaderPackInfoObject infoObject) {
            ShaderPackFile shaderPackFile = infoObject.getFile();

            HBox titleContainer = new HBox();
            titleContainer.setSpacing(8);
            titleContainer.setPadding(new Insets(0, 0, 12, 0));

            maxWidthProperty().bind(Controllers.getDecorator().contentWidthProperty().multiply(0.7));

            ImageContainer imageContainer = new ImageContainer(40);
            infoObject.iconCache.attachValue(imageContainer.imageProperty(), null);

            TwoLineListItem title = new TwoLineListItem();
            title.getTitleLabel().setWrapText(true);
            infoObject.setHeading(title);
            title.setSubtitle(FileUtils.getName(shaderPackFile.getFile()));

            titleContainer.getChildren().setAll(imageContainer, title);
            setHeading(titleContainer);

            Label description = new Label(Objects.requireNonNullElse(shaderPackFile.getMeta().description(), ""));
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

            Path file = shaderPackFile.getFile();
            if (Files.isRegularFile(file)) {
                addProjectLink(title, file, i18n("addon.curseforge"), CurseForgeRemoteAddonRepository.getInstance());
                addProjectLink(title, file, i18n("addon.modrinth"), ModrinthRemoteAddonRepository.getInstance());
            }

            JFXButton okButton = new JFXButton();
            okButton.getStyleClass().add("dialog-accept");
            okButton.setText(i18n("button.ok"));
            okButton.setOnAction(e -> fireEvent(new DialogCloseEvent()));
            getActions().add(okButton);

            onEscPressed(this, okButton::fire);
        }

        /// Enables a link and appends any additional loader tags when the repository
        /// identifies this archive. Unmatched archives leave the link disabled.
        private void addProjectLink(TwoLineListItem title, Path file, String name, RemoteAddonRepository repository) {
            JFXHyperlink button = new JFXHyperlink(name);
            button.setDisable(true);
            getActions().add(button);

            Task.runAsync(Schedulers.io(), () -> {
                var version = repository.getRemoteVersionByLocalFile(file);
                if (version.isEmpty())
                    return;

                RemoteAddon addon = repository.getAddonById(DownloadProviders.getDownloadProvider(), version.get().projectId());
                FXUtils.runInFX(() -> {
                    title.addTagsIfNotExist(version.get().loaders().stream().map(I18n::translateLoaderName).toList());
                    button.setExternalLink(addon.pageUrl());
                    button.setDisable(false);
                });
            }).start();
        }
    }
}
