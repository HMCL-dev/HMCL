// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.construct;

import com.jfoenix.controls.JFXButton;
import com.jfoenix.controls.JFXPopup;
import com.jfoenix.controls.JFXTextField;
import javafx.beans.property.*;
import javafx.geometry.Pos;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import org.jackhuang.hmcl.Metadata;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.PathChooser;
import org.jackhuang.hmcl.ui.SVG;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import static org.jackhuang.hmcl.util.i18n.I18n.i18n;

@NotNullByDefault
public class FileSelector extends HBox {
    private final PathChooser chooser = new PathChooser();
    private final JFXTextField pathField = new JFXTextField();
    private final StringProperty text = new SimpleStringProperty(this, "text");
    private final JFXButton selectButton = FXUtils.newToggleButton4(SVG.FOLDER_OPEN, 15);
    private final ReadOnlyObjectWrapper<@Nullable Path> path = new ReadOnlyObjectWrapper<>(this, "path", null);
    private final BooleanProperty convertToRelativePath = new SimpleBooleanProperty(this, "convertToRelativePath", false);
    private final List<Predicate<Path>> pathValidators = new ArrayList<>();

    public FileSelector(SelectionMode selectionMode) {
        pathField.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(pathField, Priority.ALWAYS);
        pathField.setValidators(new Validator(i18n("selector.invalid_path"), s -> StringUtils.isBlank(s) || getPath() != null));

        selectButton.setOnAction(e -> {
            chooser.setInitialDirectory(pathField.getText());
            switch (selectionMode) {
                case OPEN_FILE -> postOpen(chooser.showOpen());
                case DIRECTORY -> postOpen(chooser.showOpenDirectory());
                case SAVE_FILE -> postOpen(chooser.showSave());
                case FILE_OR_DIRECTORY -> {
                    PopupMenu selectPopupMenu = new PopupMenu();
                    JFXPopup selectModePopup = new JFXPopup(selectPopupMenu);

                    selectPopupMenu.getContent().addAll(
                            new IconedMenuItem(SVG.FILE_OPEN, i18n("selector.choose_file"), () -> postOpen(chooser.showOpen()), selectModePopup),
                            new IconedMenuItem(SVG.FOLDER_OPEN, i18n("selector.choose_directory"), () -> postOpen(chooser.showOpenDirectory()), selectModePopup)
                    );

                    selectModePopup.show(selectButton, JFXPopup.PopupVPosition.TOP, JFXPopup.PopupHPosition.RIGHT, -selectButton.getWidth(), 0);
                }
            }
        });

        setAlignment(Pos.CENTER_LEFT);
        setSpacing(3);
        getChildren().addAll(pathField, selectButton);

        FXUtils.bindString(pathField, text);
        pathValidators.add(candidate -> switch (selectionMode) {
            case DIRECTORY -> Files.isDirectory(candidate) || Files.notExists(candidate);
            case OPEN_FILE -> Files.isRegularFile(candidate);
            case SAVE_FILE -> !Files.isDirectory(candidate);
            case FILE_OR_DIRECTORY -> Files.exists(candidate);
        });
        pathField.textProperty().addListener(o -> updatePath());
        convertToRelativePath.addListener(o -> {
            updatePath();
            @Nullable Path selectedPath = getPath();
            if (selectedPath != null)
                setText(selectedPath.toString());
        });
        updatePath();
    }

    private void updatePath() {
        @Nullable String input = pathField.getText();
        path.set(FileUtils.tryGetPath(input)
                .filter(path -> !StringUtils.isBlank(input))
                .map(this::processPath)
                .filter(candidate -> pathValidators.stream().allMatch(validator -> validator.test(candidate)))
                .orElse(null));
        pathField.validate();
    }

    public @Nullable String getText() {
        return text.get();
    }

    public void setText(@Nullable String value) {
        text.set(value);
    }

    public StringProperty textProperty() {
        return text;
    }

    public PathChooser getChooser() {
        return chooser;
    }

    /// Appends a path check and revalidates the current input.
    public void addPathValidator(Predicate<Path> validator) {
        pathValidators.add(validator);
        updatePath();
    }

    /// A read-only property that tracks [#getPath()] as the input changes.
    public ReadOnlyObjectProperty<@Nullable Path> pathProperty() {
        return path.getReadOnlyProperty();
    }

    /// Returns the normalized path from the current input, or `null` if the input is blank
    /// or fails validation.
    public @Nullable Path getPath() {
        return path.get();
    }

    public void fire() {
        selectButton.fire();
    }

    private void postOpen(@Nullable Path path) {
        if (path != null)
            setText(processPath(path).toString());
    }

    private Path processPath(Path path) {
        Path absolutePath = FileUtils.toAbsolute(path);
        if (!convertToRelativePath.get() || !Metadata.CURRENT_DIRECTORY.getRoot().equals(absolutePath.getRoot()))
            return absolutePath;

        Path relativePath = Metadata.CURRENT_DIRECTORY.relativize(absolutePath);
        return relativePath.toString().isBlank() ? Path.of(".") : relativePath;
    }

    public BooleanProperty convertToRelativePathProperty() {
        return convertToRelativePath;
    }

    public enum SelectionMode {
        OPEN_FILE,
        SAVE_FILE,
        DIRECTORY,
        FILE_OR_DIRECTORY
    }
}
