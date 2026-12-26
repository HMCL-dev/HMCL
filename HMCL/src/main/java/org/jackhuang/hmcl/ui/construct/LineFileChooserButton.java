// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.construct;

import javafx.beans.property.*;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.scene.Scene;
import javafx.stage.DirectoryChooser;
import javafx.stage.FileChooser;
import javafx.stage.Window;
import org.jackhuang.hmcl.Metadata;
import org.jackhuang.hmcl.ui.FileChooserUtils;
import org.jackhuang.hmcl.ui.SVG;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Opens a chooser and displays the selected location as trailing text.
public class LineFileChooserButton extends LineButton {
    /// CSS class for file chooser buttons.
    private static final String DEFAULT_STYLE_CLASS = "line-file-select-button";

    /// Creates a single-file chooser button with an edit icon.
    public LineFileChooserButton() {
        getStyleClass().add(DEFAULT_STYLE_CLASS);
        setTrailingIcon(SVG.EDIT);
    }

    /// Normalizes the path and makes it relative to the working directory when requested and possible.
    private String processPath(Path path) {
        if (isConvertToRelativePath() && path.isAbsolute()) {
            try {
                return Metadata.CURRENT_DIRECTORY.relativize(path).normalize().toString();
            } catch (IllegalArgumentException e) {
                // the given path can't be relativized against current path
            }
        }
        return path.normalize().toString();
    }

    /// Fires the button action and updates the location only if a path is selected.
    @Override
    public void fire() {
        super.fire();

        @Nullable Scene scene = this.getScene();

        @Nullable Window owner = scene != null ? scene.getWindow() : null; // TODO: Allow user to set owner stage
        @Nullable String windowTitle = getFileChooserTitle();

        @Nullable Path initialDirectory = null;
        @Nullable String current = getLocation();
        if (current != null) {
            try {
                Path file = FileUtils.toAbsolute(Path.of(current));
                if (Files.exists(file)) {
                    if (Files.isRegularFile(file))
                        initialDirectory = file.getParent();
                    else if (Files.isDirectory(file))
                        initialDirectory = file;
                }
            } catch (IllegalArgumentException e) {
                LOG.warning("Failed to resolve path: " + current);
            }
        }

        @Nullable Path path;
        Type type = getType();
        if (type == Type.OPEN_DIRECTORY) {
            var directoryChooser = new DirectoryChooser();
            if (windowTitle != null)
                directoryChooser.setTitle(windowTitle);
            if (initialDirectory != null)
                directoryChooser.setInitialDirectory(initialDirectory.toFile());

            path = FileChooserUtils.showDialog(owner, directoryChooser);
        } else {
            var fileChooser = new FileChooser();
            if (windowTitle != null)
                fileChooser.setTitle(windowTitle);
            if (initialDirectory != null)
                fileChooser.setInitialDirectory(initialDirectory.toFile());

            if (extensionFilters != null)
                fileChooser.getExtensionFilters().setAll(extensionFilters);

            fileChooser.setInitialFileName(getInitialFileName());

            path = switch (type) {
                case OPEN_FILE -> FileChooserUtils.showOpenDialog(owner, fileChooser);
                case SAVE_FILE -> FileChooserUtils.showSaveDialog(owner, fileChooser);
                default -> throw new AssertionError("Unknown Type: " + type);
            };
        }

        if (path != null) {
            setLocation(processPath(path));
        }
    }

    /// Selected path as displayed on the button.
    private final StringProperty location = new StringPropertyBase() {
        /// Returns the button that owns this property.
        @Override
        public Object getBean() {
            return LineFileChooserButton.this;
        }

        /// Returns the property name used by JavaFX.
        @Override
        public String getName() {
            return "location";
        }

        /// Synchronizes the displayed location with the changed property.
        @Override
        protected void invalidated() {
            setTrailingText(get());
        }
    };

    /// Returns the selected path property.
    public StringProperty locationProperty() {
        return location;
    }

    /// Returns the displayed location, or null if unset.
    public @Nullable String getLocation() {
        return locationProperty().get();
    }

    /// Updates the displayed location without opening a chooser.
    public void setLocation(@Nullable String location) {
        locationProperty().set(location);
    }

    /// Optional title for the next dialog.
    private final StringProperty fileChooserTitle = new SimpleStringProperty(this, "fileChooserTitle");

    /// Returns the dialog title property.
    public StringProperty fileChooserTitleProperty() {
        return fileChooserTitle;
    }

    /// Returns the dialog title, or null if unset.
    public @Nullable String getFileChooserTitle() {
        return fileChooserTitleProperty().get();
    }

    /// Sets the dialog title, or clears it with null.
    public void setFileChooserTitle(@Nullable String fileChooserTitle) {
        fileChooserTitleProperty().set(fileChooserTitle);
    }

    /// Lazily created chooser mode property.
    private @Nullable ObjectProperty<Type> type;

    /// Returns the chooser mode property, initially [Type#OPEN_FILE].
    public ObjectProperty<Type> typeProperty() {
        if (type == null) {
            type = new SimpleObjectProperty<>(this, "type", Type.OPEN_FILE);
        }
        return type;
    }

    /// Returns the mode used on the next activation.
    public Type getType() {
        return type != null ? type.get() : Type.OPEN_FILE;
    }

    /// Sets the mode for the next activation.
    public void setType(Type type) {
        typeProperty().set(type);
    }

    /// Lazily created suggested filename property.
    private @Nullable ObjectProperty<String> initialFileName;

    /// Returns the suggested filename property.
    public final ObjectProperty<String> initialFileNameProperty() {
        if (initialFileName == null)
            initialFileName = new SimpleObjectProperty<>(this, "initialFileName");

        return initialFileName;
    }

    /// Returns the suggested filename, or null if unset.
    public final @Nullable String getInitialFileName() {
        return initialFileName != null ? initialFileName.get() : null;
    }

    /// Sets the suggested filename, or clears it with null.
    public final void setInitialFileName(@Nullable String value) {
        initialFileNameProperty().set(value);
    }

    /// Filters copied into file dialogs on activation.
    private @Nullable ObservableList<FileChooser.ExtensionFilter> extensionFilters;

    /// Returns the mutable list of filters for file dialogs.
    public ObservableList<FileChooser.ExtensionFilter> getExtensionFilters() {
        if (extensionFilters == null)
            extensionFilters = FXCollections.observableArrayList();
        return extensionFilters;
    }

    /// Lazily created relative path preference.
    private @Nullable BooleanProperty convertToRelativePath;

    /// Returns the preference for displaying paths relative to the working directory.
    public BooleanProperty convertToRelativePathProperty() {
        if (convertToRelativePath == null)
            convertToRelativePath = new BooleanPropertyBase(false) {
                /// Returns the button that owns this property.
                @Override
                public Object getBean() {
                    return LineFileChooserButton.this;
                }

                /// Returns the property name used by JavaFX.
                @Override
                public String getName() {
                    return "convertToRelativePath";
                }

                /// Synchronizes the displayed location with the changed property.
                @Override
                protected void invalidated() {
                    @Nullable String location = getLocation();
                    if (location == null)
                        return;
                    try {
                        setLocation(processPath(FileUtils.toAbsolute(Path.of(getLocation()))));
                    } catch (IllegalArgumentException ignored) {
                    }
                }
            };
        return convertToRelativePath;
    }

    /// Returns whether to attempt relative path conversion.
    public boolean isConvertToRelativePath() {
        return convertToRelativePath != null && convertToRelativePath.get();
    }

    /// Changes the preference and reformats the current location when possible.
    public void setConvertToRelativePath(boolean convertToRelativePath) {
        convertToRelativePathProperty().set(convertToRelativePath);
    }

    /// Available dialog operations.
    public enum Type {
        /// Selects a file to open.
        OPEN_FILE,
        /// Selects a directory.
        OPEN_DIRECTORY,
        /// Selects a destination for saving a file.
        SAVE_FILE
    }
}
