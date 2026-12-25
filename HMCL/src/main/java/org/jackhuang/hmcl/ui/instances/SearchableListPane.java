// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.instances;

import com.jfoenix.controls.JFXTextField;
import javafx.animation.Animation;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.beans.binding.Bindings;
import javafx.beans.property.BooleanProperty;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.collections.transformation.FilteredList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.control.SelectionMode;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyCodeCombination;
import javafx.scene.input.KeyCombination;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.util.Duration;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.ListPaneBase;
import org.jackhuang.hmcl.ui.SVG;
import org.jackhuang.hmcl.ui.animation.ContainerAnimations;
import org.jackhuang.hmcl.ui.animation.TransitionPane;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.PatternSyntaxException;

import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Displays a searchable list with an optional toolbar for actions on selected rows.
///
/// @param <T> the type of row in the list
@NotNullByDefault
abstract class SearchableListPane<T> extends ListPaneBase<T> {
    /// Matches the platform search shortcut without additional modifiers.
    private static final KeyCombination SEARCH = new KeyCodeCombination(KeyCode.F, KeyCombination.SHORTCUT_DOWN);

    /// Routes shortcuts from anywhere on the page, including its sidebar, to the displayed list.
    /// An enabled list consumes Escape when it closes search or clears a multiple selection.
    static void installShortcuts(Node page, Supplier<@Nullable Node> content) {
        page.addEventFilter(KeyEvent.KEY_PRESSED, event -> {
            if (SEARCH.match(event) && content.get() instanceof SearchableListPane<?> list && !list.isDisabled()) {
                list.openSearch();
                event.consume();
            }
        });
        page.addEventHandler(KeyEvent.KEY_PRESSED, event -> {
            if (event.getCode() == KeyCode.ESCAPE && content.get() instanceof SearchableListPane<?> list
                    && !list.isDisabled() && list.dismiss()) {
                event.consume();
            }
        });
    }

    /// The unfiltered rows, shared with the caller.
    protected final ObservableList<T> sourceItems;
    /// The view displayed by the list.
    private final FilteredList<T> filteredItems;
    /// Displays the toolbar for the current mode.
    private final TransitionPane toolbar = new TransitionPane();
    /// Actions available while browsing.
    protected final HBox toolbarNormal = new HBox();
    /// Actions available while one or more rows are selected in multiple selection mode.
    private final HBox toolbarSelecting = new HBox();
    /// Contains the input and close button. Pages may prepend additional controls.
    protected final HBox searchBar = new HBox();
    /// The query being edited.
    private final JFXTextField searchField = new JFXTextField();
    /// Delays filtering until typing pauses.
    private final PauseTransition searchPause = new PauseTransition(Duration.millis(100));
    /// Remains true while a selection temporarily hides the search bar.
    private final BooleanProperty searching = new SimpleBooleanProperty();
    /// Rows to reselect on close unless the user selects a search result.
    private final Set<T> savedSelection = Collections.newSetFromMap(new IdentityHashMap<>());

    /// Creates a list with an initially empty, mutable source.
    protected SearchableListPane(SelectionMode mode, String emptyMessage) {
        this(FXCollections.observableArrayList(), mode, emptyMessage);
    }

    /// Displays a filtered view of the supplied source. Multiple selection enables the selection toolbar.
    /// The empty message is shown when there are no rows outside a search.
    protected SearchableListPane(ObservableList<T> source, SelectionMode mode, String emptyMessage) {
        sourceItems = source;
        filteredItems = new FilteredList<>(source);
        getStyleClass().add("notice-pane");
        getListView().setItems(filteredItems);

        searchBar.setAlignment(Pos.CENTER);
        searchBar.setPadding(new Insets(0, 5, 0, 5));
        searchField.setPromptText(i18n("search"));
        HBox.setHgrow(searchField, Priority.ALWAYS);
        searchBar.getChildren().addAll(searchField, createToolbarButton(null, SVG.CLOSE, this::closeSearch));
        FXUtils.onEscPressed(searchField, this::dismiss);
        FXUtils.onChange(searchField.textProperty(), text -> {
            if (searching.get())
                searchPause.playFromStart();
        });
        searchPause.setOnFinished(event -> {
            String query = searchField.getText();
            try {
                filteredItems.setPredicate(query.isBlank() ? null : createPredicate(query));
            } catch (PatternSyntaxException e) {
                LOG.warning("Illegal regular expression", e);
                filteredItems.setPredicate(item -> false);
            }
        });

        setToolbar(toolbar);
        FXUtils.setOverflowHidden(toolbar, 8);
        showToolbar(toolbarNormal);
        var selection = getListView().getSelectionModel();
        selection.setSelectionMode(mode);
        if (mode == SelectionMode.MULTIPLE)
            FXUtils.onChange(selection.selectedItemProperty(), this::selectionChanged);

        Label label = new Label();
        label.textProperty().bind(Bindings.when(searching).then(i18n("search.no_results_found")).otherwise(emptyMessage));
        StackPane placeholder = new StackPane(label);
        placeholder.getStyleClass().add("notice-pane");
        getListView().setPlaceholder(placeholder);
    }

    /// Appends select-all and cancel controls to the supplied actions for the selected rows.
    protected final void setSelectionActions(Node... actions) {
        var selection = getListView().getSelectionModel();
        // selectAll() briefly clears the selection and would switch toolbars twice.
        var selectAll = createToolbarButton(i18n("button.select_all"), SVG.SELECT_ALL,
                () -> selection.selectRange(0, filteredItems.size()));
        selectAll.disableProperty().bind(Bindings.size(selection.getSelectedIndices()).isEqualTo(Bindings.size(filteredItems)));
        toolbarSelecting.getChildren().setAll(actions);
        toolbarSelecting.getChildren().addAll(selectAll,
                createToolbarButton(i18n("button.cancel"), SVG.CANCEL, selection::clearSelection));
    }

    /// Keeps the current results stable while the user acts on a selection.
    private void selectionChanged(@Nullable T item) {
        if (item != null) {
            if (searching.get()) {
                savedSelection.clear();
                searchPause.pause();
            }
            showToolbar(toolbarSelecting);
        } else if (searching.get()) {
            showToolbar(searchBar);
            if (searchPause.getStatus() == Animation.Status.PAUSED)
                searchPause.play();
        } else {
            showToolbar(toolbarNormal);
        }
    }

    /// Returns a filter for a nonblank query.
    ///
    /// @throws PatternSyntaxException if the query contains an invalid regular expression
    protected abstract Predicate<T> createPredicate(String query);

    /// Opens or refocuses the search field without changing the current query.
    /// Temporarily clears a multiple selection until search closes or another row is selected.
    protected final void openSearch() {
        searching.set(true);
        var selection = getListView().getSelectionModel();
        if (selection.getSelectionMode() == SelectionMode.MULTIPLE && !selection.isEmpty()) {
            // JavaFX can retain stale selected indices across a FilteredList replacement.
            savedSelection.addAll(selection.getSelectedItems());
            selection.clearSelection();
        } else {
            showToolbar(searchBar);
        }
    }

    /// Closes search or clears a multiple selection, returning false if neither is active.
    private boolean dismiss() {
        if (toolbar.getCurrentNode() == searchBar) {
            closeSearch();
        } else if (toolbar.getCurrentNode() == toolbarSelecting) {
            getListView().getSelectionModel().clearSelection();
        } else {
            return false;
        }
        return true;
    }

    /// Cancels pending filtering and restores only saved row objects still in the source.
    private void closeSearch() {
        searching.set(false);
        searchPause.stop();
        searchField.clear();
        filteredItems.setPredicate(null);
        if (!savedSelection.isEmpty()) {
            var selection = getListView().getSelectionModel();
            for (int i = 0; i < sourceItems.size(); i++) {
                if (savedSelection.contains(sourceItems.get(i)))
                    selection.select(i);
            }
            savedSelection.clear();
        }
        if (toolbar.getCurrentNode() == searchBar)
            showToolbar(toolbarNormal);
    }

    /// Defers focus until the button or key that opened the bar has finished handling input.
    private void showToolbar(HBox next) {
        if (toolbar.getCurrentNode() != next)
            toolbar.setContent(next, ContainerAnimations.FADE);
        if (next == searchBar) {
            Platform.runLater(() -> {
                if (toolbar.getCurrentNode() == searchBar)
                    searchField.requestFocus();
            });
        }
    }
}
