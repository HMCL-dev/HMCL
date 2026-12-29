// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.instances;

import com.jfoenix.controls.JFXButton;
import com.jfoenix.controls.JFXSwitch;
import javafx.beans.InvalidationListener;
import javafx.beans.WeakInvalidationListener;
import javafx.beans.property.BooleanProperty;
import javafx.beans.property.ReadOnlyBooleanProperty;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.ListView;
import javafx.scene.control.SelectionMode;
import javafx.scene.image.Image;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.stage.FileChooser;
import org.jackhuang.hmcl.addon.datapack.DataPack;
import org.jackhuang.hmcl.game.World;
import org.jackhuang.hmcl.image.ImageLoaders;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.ui.Controllers;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.SVG;
import org.jackhuang.hmcl.ui.animation.AnimationUtils;
import org.jackhuang.hmcl.ui.construct.*;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.javafx.ItemPropertyAsyncCache;
import org.jackhuang.hmcl.util.javafx.MappedObservableList;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Manages the data packs of the selected world.
@NotNullByDefault
public final class DataPackListPage extends SearchableListPane<DataPackListPage.DataPackInfoObject> implements WorldManagePage.WorldRefreshable {
    private final World world;
    private final DataPack dataPack;
    final BooleanProperty readOnly;

    /// Displays the packs in the managed world's data pack directory.
    public DataPackListPage(WorldManagePage worldManagePage) {
        this(worldManagePage, new DataPack(worldManagePage.getWorld().getFile().resolve("datapacks")));
    }

    /// Shares the data pack model with the filtered view.
    private DataPackListPage(WorldManagePage worldManagePage, DataPack dataPack) {
        super(MappedObservableList.create(dataPack.getPacks(), DataPackInfoObject::new),
                SelectionMode.MULTIPLE, i18n("datapack.empty"));
        this.dataPack = dataPack;
        world = worldManagePage.getWorld();
        readOnly = worldManagePage.readOnlyProperty();
        FXUtils.applyDragListener(this, it -> Objects.equals("zip", FileUtils.getExtension(it)),
                this::installMultiDataPack, this::refresh);

        refresh();

        initializeView();
    }

    @Override
    protected ItemCell<DataPackInfoObject> createItemCell(ListView<DataPackInfoObject> listView) {
        return new DataPackCell(listView, readOnly);
    }

    /// Configures the list and its page actions.
    private void initializeView() {
        var listView = getListView();

        toolbarNormal.getChildren().setAll(
                createToolbarButton(i18n("button.refresh"), SVG.REFRESH, this::refresh),
                createToolbarButton(i18n("datapack.add"), SVG.ADD, this::add),
                createToolbarButton(i18n("button.reveal_dir"), SVG.FOLDER_OPEN, this::openDataPackFolder),
                createToolbarButton(i18n("search"), SVG.SEARCH, this::openSearch)
        );

        JFXButton removeButton = createToolbarButton(i18n("button.remove"), SVG.DELETE_FOREVER, () ->
                Controllers.confirm(i18n("button.remove.confirm"), i18n("button.remove"), () ->
                        removeSelected(listView.getSelectionModel().getSelectedItems()), null));
        JFXButton enableButton = createToolbarButton(i18n("mods.enable"), SVG.CHECK, () ->
                setSelectedEnabled(listView.getSelectionModel().getSelectedItems(), true));
        JFXButton disableButton = createToolbarButton(i18n("mods.disable"), SVG.CLOSE, () ->
                setSelectedEnabled(listView.getSelectionModel().getSelectedItems(), false));
        removeButton.disableProperty().bind(readOnly);
        enableButton.disableProperty().bind(readOnly);
        disableButton.disableProperty().bind(readOnly);

        setSelectionActions(removeButton, enableButton, disableButton);
    }

    private void installMultiDataPack(List<Path> dataPackPath) {
        dataPackPath.forEach(this::installSingleDataPack);
        if (readOnly.get()) {
            Controllers.showToast(i18n("datapack.reload.toast"));
        }
    }

    private void installSingleDataPack(Path dataPack) {
        try {
            this.dataPack.installPack(dataPack, world.getGameVersion());
        } catch (IOException | IllegalArgumentException e) {
            LOG.warning("Unable to parse datapack file " + dataPack, e);
        }
    }

    public void refresh() {
        setLoading(true);
        Task.runAsync(dataPack::loadFromDir)
                .whenCompleteAsync(Schedulers.javafx(), (ignored, failureCause) -> setLoading(false))
                .start();
    }

    public void add() {
        FileChooser chooser = new FileChooser();
        chooser.setTitle(i18n("datapack.add.title"));
        chooser.getExtensionFilters().setAll(new FileChooser.ExtensionFilter(i18n("extension.datapack"), "*.zip"));
        List<Path> res = Controllers.showOpenMultipleDialog(chooser);
        if (res != null) {
            installMultiDataPack(res);
        }

        dataPack.loadFromDir();
    }

    void removeSelected(ObservableList<DataPackInfoObject> selectedItems) {
        List<String> failed = new ArrayList<>();
        selectedItems.stream()
                .map(DataPackInfoObject::getPackInfo)
                .forEach(pack -> {
                    try {
                        dataPack.deletePack(pack);
                    } catch (IOException e) {
                        failed.add(pack.getPath().toString());
                        LOG.warning("Failed to delete datapack \"" + pack.getId() + "\"", e);
                    }
                });
        if (!failed.isEmpty())
            Controllers.dialog(i18n("datapack.delete.failed") + "\n" + String.join(",\n", failed),
                    i18n("message.error"), MessageDialogPane.MessageType.ERROR);
    }

    void setSelectedEnabled(ObservableList<DataPackInfoObject> selectedItems, boolean enabled) {
        List<String> failed = new ArrayList<>();
        selectedItems.stream()
                .map(DataPackInfoObject::getPackInfo)
                .forEach(pack -> {
                    try {
                        pack.setActive(enabled);
                    } catch (IOException e) {
                        failed.add(pack.getPath().toString());
                        LOG.warning("Failed to enable or disable datapack \"" + pack.getId() + "\"", e);
                    }
                });
        if (!failed.isEmpty())
            Controllers.dialog(i18n("datapack.toggle.failed") + "\n" + String.join(",\n", failed),
                    i18n("message.error"), MessageDialogPane.MessageType.ERROR);
    }

    void openDataPackFolder() {
        FXUtils.openFolder(dataPack.getPath());
    }

    /// Matches pack IDs and descriptions.
    @Override
    protected Predicate<DataPackInfoObject> createPredicate(String query) {
        Predicate<@Nullable String> predicate = StringUtils.compileQuery(query);
        return item -> predicate.test(item.getTitle()) || predicate.test(item.getSubtitle());
    }

    static class DataPackInfoObject {
        private final DataPack.Pack packInfo;
        private final ItemPropertyAsyncCache<Image, DataPackInfoObject> iconCache;

        DataPackInfoObject(DataPack.Pack packInfo) {
            this.packInfo = packInfo;
            this.iconCache = new ItemPropertyAsyncCache.Soft<>(this, this::loadIcon, this::getDefaultIcon);
        }

        String getTitle() {
            return packInfo.getId();
        }

        String getSubtitle() {
            return packInfo.getDescription().toStringSingleLine();
        }

        DataPack.Pack getPackInfo() {
            return packInfo;
        }

        private Image getDefaultIcon() {
            return FXUtils.newBuiltinImage("/assets/img/unknown_pack.png");
        }

        /// Loads the icon, using the default icon if it is absent or invalid.
        private Image loadIcon() {
            Image icon = packInfo.loadIcon(ImageLoaders.DEFAULT);
            return FXUtils.isValidIcon(icon) ? icon : getDefaultIcon();
        }
    }

    private static final class DataPackCell extends ItemCell<DataPackInfoObject> {
        private final JFXSwitch activeSwitch = new JFXSwitch();
        ImageContainer imageContainer = new ImageContainer(32);
        final TwoLineListItem content = new TwoLineListItem();

        private final InvalidationListener activeListener = obs -> activeSwitch.setSelected(getItem().getPackInfo().isActive());
        private final WeakInvalidationListener weakActiveListener = new WeakInvalidationListener(activeListener);
        private @Nullable ReadOnlyBooleanProperty observedActiveProperty;

        /// Creates a selectable data pack row whose switch follows the read-only state.
        DataPackCell(ListView<DataPackInfoObject> listView, BooleanProperty isReadOnlyProperty) {
            super(listView);

            HBox container = new HBox(8);
            container.setPickOnBounds(false);
            container.setAlignment(Pos.CENTER_LEFT);
            container.setPadding(new Insets(0, 8, 0, 8));
            HBox.setHgrow(content, Priority.ALWAYS);
            setSelectable();

            activeSwitch.disableProperty().bind(isReadOnlyProperty);
            activeSwitch.setSize(20);
            activeSwitch.setMinSize(30, 30);
            activeSwitch.setPrefSize(30, 30);
            activeSwitch.setMaxSize(30, 30);
            HBox.setMargin(activeSwitch, new Insets(0, 0, 0, 6));

            imageContainer.setImage(FXUtils.newBuiltinImage("/assets/img/unknown_pack.png"));

            StackPane.setMargin(container, new Insets(8));
            container.getChildren().setAll(imageContainer, content, activeSwitch);
            setContent(container);
        }

        @Override
        protected void updateListItem(@Nullable DataPackInfoObject dataItem) {
            if (observedActiveProperty != null)
                observedActiveProperty.removeListener(weakActiveListener);
            if (dataItem == null) return;
            content.setTitle(dataItem.getTitle());
            content.setSubtitle(dataItem.getSubtitle());

            DataPack.Pack packInfo = dataItem.getPackInfo();
            (observedActiveProperty = packInfo.activeProperty()).addListener(weakActiveListener);
            activeSwitch.setDisableAnimation(true);
            activeSwitch.setSelected(packInfo.isActive());
            activeSwitch.setOnAction(event -> {
                try {
                    packInfo.setActive(activeSwitch.isSelected());
                } catch (IOException e) {
                    LOG.warning("Unable to change state of datapack " + packInfo.getPath(), e);
                    Controllers.showToast(i18n("datapack.toggle.failed"));
                } finally {
                    activeSwitch.setSelected(packInfo.isActive());
                }
            });
            activeSwitch.setDisableAnimation(!AnimationUtils.isAnimationEnabled());
            dataItem.iconCache.attachValue(imageContainer.imageProperty(), new WeakReference<>(itemProperty()));
        }
    }
}
