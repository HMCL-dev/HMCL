// SPDX-FileCopyrightText: Copyright (C) 2024 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.main;

import com.jfoenix.controls.JFXButton;
import javafx.beans.InvalidationListener;
import javafx.beans.WeakInvalidationListener;
import javafx.beans.property.ObjectProperty;
import javafx.beans.property.ReadOnlyObjectProperty;
import javafx.beans.property.SimpleObjectProperty;
import javafx.collections.ObservableSet;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import org.jackhuang.hmcl.java.JavaManager;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.ui.Controllers;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.ListPaneBase;
import org.jackhuang.hmcl.ui.SVG;
import org.jackhuang.hmcl.ui.construct.MessageDialogPane;
import org.jackhuang.hmcl.ui.construct.PageCloseEvent;
import org.jackhuang.hmcl.ui.decorator.DecoratorPage;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;

import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/**
 * @author Glavo
 */
public final class JavaRestorePage extends ListPaneBase<JavaRestorePage.DisabledJavaItem> implements DecoratorPage {

    private final ObjectProperty<State> state = new SimpleObjectProperty<>(State.fromTitle(i18n("java.disabled.management")));

    @SuppressWarnings("FieldCanBeLocal")
    private final InvalidationListener listener;

    public JavaRestorePage(ObservableSet<String> disabledJava) {
        getListView().setPadding(Insets.EMPTY);
        this.listener = o -> {
            ArrayList<DisabledJavaItem> result = new ArrayList<>(disabledJava.size());
            for (String path : disabledJava) {
                Path realPath = null;

                try {
                    realPath = Paths.get(path).toRealPath();
                } catch (IOException ignored) {
                }

                result.add(new DisabledJavaItem(disabledJava, path, realPath));
            }
            result.sort((a, b) -> {
                if (a.realPath == null && b.realPath != null)
                    return -1;
                if (a.realPath != null && b.realPath == null)
                    return 1;
                return a.path.compareTo(b.path);
            });
            getSourceItems().setAll(result);

            if (result.isEmpty()) {
                fireEvent(new PageCloseEvent());
            }
        };
        disabledJava.addListener(new WeakInvalidationListener(listener));
        listener.invalidated(disabledJava);
    }

    @Override
    protected ItemCell<DisabledJavaItem> createItemCell(@NotNull ListView<DisabledJavaItem> listView) {
        ItemCell<DisabledJavaItem> cell = ItemCell.forNode(listView);
        cell.getFeedbackContainer().setPressFeedbackEnabled(false);
        return cell;
    }

    @Override
    public ReadOnlyObjectProperty<State> stateProperty() {
        return state;
    }

    static final class DisabledJavaItem extends Control {
        final ObservableSet<String> disabledJava;
        final String path;
        final Path realPath;

        DisabledJavaItem(ObservableSet<String> disabledJava, String path, Path realPath) {
            this.disabledJava = disabledJava;
            this.path = path;
            this.realPath = realPath;
        }

        @Override
        protected Skin<?> createDefaultSkin() {
            return new DisabledJavaItemSkin(this);
        }

        void onReveal() {
            if (realPath != null) {
                Path target;
                Path parent = realPath.getParent();
                if (parent != null
                        && parent.getParent() != null
                        && parent.getFileName() != null
                        && parent.getFileName().toString().equals("bin")
                        && Files.exists(parent.getParent().resolve("release"))) {
                    target = parent.getParent();
                } else {
                    target = realPath;
                }

                FXUtils.showFileInExplorer(target);
            }
        }

        void onRestore() {
            disabledJava.remove(path);
            JavaManager.getAddJavaTask(realPath).whenCompleteAsync(Schedulers.javafx(), (ignored, exception) -> {
                if (exception != null) {
                    LOG.warning("Failed to add java", exception);
                    Controllers.dialog(i18n("java.add.failed"), i18n("message.error"), MessageDialogPane.MessageType.ERROR);
                }
            }).start();
        }

        void onRemove() {
            disabledJava.remove(path);
        }
    }

    private static final class DisabledJavaItemSkin extends SkinBase<DisabledJavaItem> {
        DisabledJavaItemSkin(DisabledJavaItem skinnable) {
            super(skinnable);

            skinnable.setPickOnBounds(false);
            BorderPane root = new BorderPane();

            Label label = new Label(skinnable.path);
            label.setMouseTransparent(true);
            BorderPane.setAlignment(label, Pos.CENTER_LEFT);
            root.setCenter(label);

            HBox right = new HBox();
            right.setAlignment(Pos.CENTER_RIGHT);
            {
                JFXButton revealButton = FXUtils.newToggleButton4(SVG.FOLDER_OPEN);
                revealButton.setOnAction(e -> skinnable.onReveal());
                FXUtils.installFastTooltip(revealButton, i18n("reveal.in_file_manager"));

                if (skinnable.realPath == null) {
                    revealButton.setDisable(true);

                    JFXButton removeButton = FXUtils.newToggleButton4(SVG.DELETE_FOREVER);
                    removeButton.setOnAction(e -> skinnable.onRemove());
                    FXUtils.installFastTooltip(removeButton, i18n("java.disabled.management.remove"));

                    right.getChildren().setAll(revealButton, removeButton);
                } else {
                    JFXButton restoreButton = FXUtils.newToggleButton4(SVG.RESTORE);
                    restoreButton.setOnAction(e -> skinnable.onRestore());
                    FXUtils.installFastTooltip(restoreButton, i18n("java.disabled.management.restore"));

                    right.getChildren().setAll(revealButton, restoreButton);
                }
            }
            root.setRight(right);

            root.setPickOnBounds(false);
            root.setPadding(new Insets(8));

            this.getChildren().setAll(root);
        }
    }

}
