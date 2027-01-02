// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.construct;

import com.jfoenix.controls.JFXButton;
import com.jfoenix.controls.JFXPopup;
import com.jfoenix.controls.JFXTextField;
import com.jfoenix.validation.base.ValidatorBase;
import javafx.beans.property.SimpleStringProperty;
import javafx.beans.property.StringProperty;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.DirectoryChooser;
import javafx.stage.FileChooser;
import org.jackhuang.hmcl.ui.Controllers;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.SVG;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.util.Objects;

import static org.jackhuang.hmcl.util.i18n.I18n.i18n;

public class FileSelector extends VBox {
    private final StringProperty value = new SimpleStringProperty();
    private final JFXTextField customField = new JFXTextField();
    private final Label validationMessageLabel = new Label();
    private String chooserTitle = "";
    private SelectionMode selectionMode = SelectionMode.FILE;
    private final ObservableList<FileChooser.ExtensionFilter> extensionFilters = FXCollections.observableArrayList();
    private boolean preserveInvalidInput;

    JFXButton selectButton = FXUtils.newToggleButton4(SVG.FOLDER_OPEN, 15);

    public enum SelectionMode {
        FILE,
        DIRECTORY,
        FILE_OR_DIRECTORY
    }

    public String getValue() {
        return value.get();
    }

    public StringProperty valueProperty() {
        return value;
    }

    public void setValue(String value) {
        this.value.set(value);
    }

    public String getChooserTitle() {
        return chooserTitle;
    }

    public FileSelector setChooserTitle(String chooserTitle) {
        this.chooserTitle = chooserTitle;
        return this;
    }

    public SelectionMode getSelectionMode() {
        return selectionMode;
    }

    public FileSelector setSelectionMode(SelectionMode selectionMode) {
        this.selectionMode = selectionMode;
        return this;
    }

    public ObservableList<FileChooser.ExtensionFilter> getExtensionFilters() {
        return extensionFilters;
    }

    // Sets path validators evaluated on focus loss; invalid input stays visible with its error message.
    public FileSelector setValidators(ValidatorBase... validators) {
        preserveInvalidInput = validators.length > 0;
        customField.getValidators().setAll(validators);
        if (preserveInvalidInput) {
            validateAndApply();
        } else {
            customField.resetValidation();
        }
        return this;
    }

    public FileSelector() {
        customField.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(customField, Priority.ALWAYS);
        customField.skinProperty().addListener((observable, oldSkin, newSkin) -> alignErrorUnderline());
        customField.disabledProperty().addListener((observable, wasDisabled, isDisabled) -> {
            if (isDisabled) {
                customField.resetValidation();
                if (!Objects.equals(customField.getText(), value.get())) {
                    customField.setText(value.get());
                }
            } else if (preserveInvalidInput && StringUtils.isNotBlank(customField.getText())) {
                customField.validate();
            }
        });

        validationMessageLabel.getStyleClass().add("file-selector-error-label");
        validationMessageLabel.setWrapText(true);
        validationMessageLabel.setPadding(new Insets(0, 0, 0, 8));
        validationMessageLabel.setManaged(false);
        validationMessageLabel.setVisible(false);

        customField.setText(value.get());
        customField.setOnAction(e -> commitInput());
        value.addListener((observable, oldValue, newValue) -> {
            if (!Objects.equals(customField.getText(), newValue)) {
                customField.setText(newValue);
            }
            if (preserveInvalidInput) {
                customField.validate();
            }
        });
        customField.focusedProperty().addListener((observable, wasFocused, isFocused) -> {
            if (isFocused) {
                customField.resetValidation();
            } else if (wasFocused) {
                commitInput();
            }
        });
        customField.sceneProperty().addListener((observable, oldScene, newScene) -> {
            if (oldScene != null && newScene == null && customField.validate()) {
                applyValue(customField.getText());
            }
        });
        customField.activeValidatorProperty().addListener((observable, previous, active) -> updateValidationFeedback(active));

        selectButton.setOnAction(e -> {
            switch (selectionMode) {
                case FILE -> openFileChooser(customField);
                case DIRECTORY -> openDirectoryChooser(customField);
                case FILE_OR_DIRECTORY -> {
                    PopupMenu selectPopupMenu = new PopupMenu();
                    JFXPopup selectModePopup = new JFXPopup(selectPopupMenu);

                    selectPopupMenu.getContent().addAll(
                            new IconedMenuItem(SVG.FILE_OPEN, i18n("selector.choose_file"), () -> openFileChooser(customField), selectModePopup),
                            new IconedMenuItem(SVG.FOLDER_OPEN, i18n("selector.choose_directory"), () -> openDirectoryChooser(customField), selectModePopup)
                    );

                    selectModePopup.show(selectButton, JFXPopup.PopupVPosition.TOP, JFXPopup.PopupHPosition.RIGHT, -selectButton.getWidth(), 0);
                }
            }
        });

        HBox selectorRow = new HBox(3, customField, selectButton);
        selectorRow.setAlignment(Pos.CENTER_LEFT);

        getStyleClass().add("file-selector");
        setAlignment(Pos.CENTER_LEFT);
        setSpacing(6);
        getChildren().setAll(selectorRow, validationMessageLabel);
    }

    private void alignErrorUnderline() {
        Node line = customField.lookup(".input-line");
        if (line instanceof Region region) {
            region.setPrefHeight(2);
            region.setTranslateY(0);
        }
    }

    private void commitInput() {
        if (customField.isDisabled()) {
            return;
        }
        if (customField.validate()) {
            applyValue(customField.getText());
        } else if (!preserveInvalidInput) {
            customField.setText(value.get());
        }
    }

    private void validateAndApply() {
        if (customField.validate()) {
            applyValue(customField.getText());
        }
    }

    private void applyValue(@Nullable String newValue) {
        if (!Objects.equals(value.get(), newValue)) {
            value.set(newValue);
        }
    }

    private void updateValidationFeedback(@Nullable ValidatorBase active) {
        String message = active != null ? active.getMessage() : null;
        boolean showMessage = StringUtils.isNotBlank(message);
        validationMessageLabel.setText(showMessage ? message : "");
        validationMessageLabel.setVisible(showMessage);
        validationMessageLabel.setManaged(showMessage);
    }

    private void openFileChooser(JFXTextField customField) {
        FileChooser chooser = new FileChooser();
        chooser.getExtensionFilters().addAll(getExtensionFilters());
        chooser.setTitle(StringUtils.isBlank(chooserTitle) ? i18n("selector.choose_file") : chooserTitle);
        Path file = Controllers.showOpenDialog(chooser);
        if (file != null) {
            String path = FileUtils.getAbsolutePath(file);
            customField.setText(path);
            commitInput();
        }
    }

    private void openDirectoryChooser(JFXTextField customField) {
        DirectoryChooser chooser = new DirectoryChooser();
        chooser.setTitle(StringUtils.isBlank(chooserTitle) ? i18n("selector.choose_directory") : chooserTitle);
        Path dir = Controllers.showDialog(chooser);
        if (dir != null) {
            String path = FileUtils.getAbsolutePath(dir);
            customField.setText(path);
            commitInput();
        }
    }
}
