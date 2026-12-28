// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui;

import com.jfoenix.controls.JFXButton;
import com.jfoenix.controls.JFXListView;
import com.jfoenix.controls.JFXTextField;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.beans.InvalidationListener;
import javafx.beans.binding.Bindings;
import javafx.beans.property.*;
import javafx.collections.FXCollections;
import javafx.collections.ListChangeListener;
import javafx.collections.ObservableList;
import javafx.collections.transformation.FilteredList;
import javafx.css.PseudoClass;
import javafx.event.Event;
import javafx.event.EventHandler;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.input.*;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.util.Duration;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.ui.animation.ContainerAnimations;
import org.jackhuang.hmcl.ui.animation.TransitionPane;
import org.jackhuang.hmcl.ui.construct.ComponentList;
import org.jackhuang.hmcl.ui.construct.RipplerContainer;
import org.jackhuang.hmcl.ui.construct.SpinnerPane;
import org.jackhuang.hmcl.util.StringUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.PatternSyntaxException;

import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Displays a list with an optional toolbar, search, multi-selection, and loading/failure indicators.
///
/// @param <T> the type of item in the list
@NotNullByDefault
public abstract class ListPaneBase<T> extends StackPane {
    /// Shortcut that opens and focuses the search bar (`Ctrl+F` on Windows/Linux, `Cmd+F` on macOS).
    private static final KeyCombination SEARCH_SHORTCUT = new KeyCodeCombination(KeyCode.F, KeyCombination.SHORTCUT_DOWN);

    /// Orders the toolbar, list and any footer.
    private final ComponentList content = new ComponentList();
    /// Selects the visible list, progress indicator or failure message.
    private final SpinnerPane spinner = new SpinnerPane();
    /// Displays the filtered view over [#sourceItems].
    private final JFXListView<T> listView = new JFXListView<>();
    /// Backing list holding all unfiltered items.
    private final ObservableList<T> sourceItems = FXCollections.observableArrayList();
    /// View of [#sourceItems] filtered by the active search query.
    private final FilteredList<T> filteredItems = new FilteredList<>(sourceItems);
    /// Selected items temporarily hidden from [#filteredItems] by an active search query.
    private final Set<T> hiddenSelection = new LinkedHashSet<>();

    /// Switches between normal, selecting, and search toolbars.
    private final TransitionPane toolbarPane = new TransitionPane();
    /// Whether search mode is currently active.
    private final BooleanProperty searching = new SimpleBooleanProperty(this, "searching", false);

    /// The node currently installed above the list.
    private @Nullable Node toolbar;
    /// Actions available while browsing.
    private @Nullable HBox normalToolbar;
    /// Actions on the selected items.
    private @Nullable HBox selectingToolbar;
    /// Toolbar containing the search input.
    private @Nullable HBox searchBar;
    /// Text used to filter the list.
    private @Nullable JFXTextField searchField;
    /// Timer for debouncing search input.
    private @Nullable PauseTransition searchPause;
    /// Button appended to [#normalToolbar] to open [#searchBar].
    private @Nullable JFXButton searchButton;
    /// Button inserted into [#selectingToolbar] before [#selectionCancelButton] to open [#searchBar].
    private @Nullable JFXButton selectionSearchButton;
    /// Cancel button at the end of [#selectingToolbar].
    private @Nullable JFXButton selectionCancelButton;
    /// Predicate matching an item against a compiled search query predicate.
    private @Nullable BiPredicate<T, Predicate<@Nullable String>> searchMatcher;

    /// Whether the search toolbar should take precedence over the selecting toolbar.
    private boolean preferSearchToolbar;
    /// Whether the predicate on [#filteredItems] is currently being updated.
    private boolean updatingFilter;
    /// Whether the search shortcut listener has been installed.
    private boolean searchShortcutListenerInstalled;
    /// Whether selection toolbar actions have been installed.
    private boolean selectionToolbarInitialized;
    /// Listener keeping the select-all button disabled state in sync.
    private @Nullable InvalidationListener selectAllListener;
    /// Monotonically increasing identifier for discarding superseded refresh results.
    private long refreshRequestId;

    /// Creates an empty list that obtains cells from [#createItemCell(ListView)].
    protected ListPaneBase() {
        content.getStyleClass().add("no-padding");
        StackPane.setMargin(content, new Insets(10));
        getChildren().add(content);
        listView.getStyleClass().add("no-horizontal-scrollbar");
        listView.setCellFactory(this::createItemCell);
        listView.setItems(filteredItems);
        sourceItems.addListener((ListChangeListener<T>) change -> {
            while (change.next()) {
                if (change.wasRemoved()) {
                    hiddenSelection.removeAll(change.getRemoved());
                }
            }
        });
        getSelectedItems().addListener((InvalidationListener) obs -> {
            if (updatingFilter)
                return;
            preferSearchToolbar = false;
            hiddenSelection.clear();
            updateActiveToolbar();
        });
        FXUtils.ignoreEvent(listView, KeyEvent.KEY_PRESSED, e -> e.getCode() == KeyCode.ESCAPE);
        addEventHandler(KeyEvent.KEY_PRESSED, e -> {
            if (e.getCode() != KeyCode.ESCAPE)
                return;
            if (searchBar != null && toolbar == toolbarPane && toolbarPane.getCurrentNode() == searchBar) {
                closeSearch();
                e.consume();
            } else if (selectionToolbarInitialized && !listView.getSelectionModel().isEmpty()) {
                listView.getSelectionModel().clearSelection();
                e.consume();
            }
        });
        FXUtils.setOverflowHidden(toolbarPane, 8);
        spinner.setContent(listView);
        ComponentList.setVgrow(spinner, Priority.ALWAYS);
        content.getContent().add(spinner);
    }

    /// Creates a new reusable cell for the supplied list.
    protected abstract ItemCell<T> createItemCell(ListView<T> listView);

    /// Owns the graphic and ripple feedback shared by successive items in one virtual cell.
    @NotNullByDefault
    public abstract static class ItemCell<T> extends ListCell<@Nullable T> {
        /// Marks selected rows on pages that enable selection feedback.
        private static final PseudoClass SELECTED = PseudoClass.getPseudoClass("selected");

        /// Holds the page-specific row content.
        private final StackPane contentPane = new StackPane();
        /// Carries row styles and interaction feedback across item changes.
        private final RipplerContainer feedback = new RipplerContainer(contentPane);

        /// Creates a reusable cell sized to the list viewport.
        protected ItemCell(ListView<T> listView) {
            setText(null);
            feedback.getStyleClass().add("md-list-cell");
            FXUtils.limitCellWidth(listView, this, 1);
        }

        /// Creates a cell that displays each node item directly as its content.
        public static <N extends Node> ItemCell<N> forNode(ListView<N> listView) {
            return new ItemCell<>(listView) {
                @Override
                protected void updateListItem(@Nullable N item) {
                    setContent(item);
                }
            };
        }

        /// Replaces the row content while retaining the cell's feedback container.
        protected final void setContent(@Nullable Node content) {
            if (content == null)
                contentPane.getChildren().clear();
            else
                contentPane.getChildren().setAll(content);
        }

        /// Returns the reusable feedback container for this row.
        public final RipplerContainer getFeedbackContainer() {
            return feedback;
        }

        /// Runs the action on a secondary press or popup trigger over an item.
        /// The press focuses the list without changing its selection.
        protected final void onRightClick(Runnable action) {
            addEventFilter(MouseEvent.MOUSE_PRESSED, event -> {
                // macOS Control-click can arrive as a primary press marked as a popup trigger.
                if (getItem() != null && (event.getButton() == MouseButton.SECONDARY || event.isPopupTrigger())) {
                    event.consume();
                    getListView().requestFocus();
                    action.run();
                }
            });
        }

        /// Mirrors the cell's selection state on the styled row.
        protected final void setSelectable() {
            FXUtils.onChangeAndOperate(selectedProperty(), selected -> feedback.pseudoClassStateChanged(SELECTED, selected));
        }

        /// Resets feedback and updates the graphic when the item or empty state changes.
        @Override
        protected final void updateItem(@Nullable T item, boolean empty) {
            boolean changed = item != getItem() || empty != isEmpty();
            super.updateItem(item, empty);

            if (changed) {
                boolean hasItem = !empty && item != null;
                feedback.resetFeedback();
                updateListItem(hasItem ? item : null);
                setGraphic(hasItem ? feedback : null);
            }
        }

        /// Rounds the row height to whole screen pixels, so row separators look the same at fractional display scales.
        @Override
        protected double computePrefHeight(double width) {
            return snapSizeY(super.computePrefHeight(width));
        }

        /// Updates the row for the current item, or releases item-specific bindings when cleared.
        /// The cell has already received its new item. The same cell may be reused after clearing.
        protected abstract void updateListItem(@Nullable T item);
    }

    /// Returns the list view configured by this page.
    protected final JFXListView<T> getListView() {
        return listView;
    }

    /// Returns the mutable backing list holding all unfiltered items.
    protected final ObservableList<T> getSourceItems() {
        return sourceItems;
    }

    /// Returns the currently selected items in the list view.
    protected final ObservableList<T> getSelectedItems() {
        return listView.getSelectionModel().getSelectedItems();
    }

    /// Replaces the toolbar, or removes it if the argument is null.
    protected final void setToolbar(@Nullable Node toolbar) {
        if (this.toolbar != null)
            content.getContent().remove(this.toolbar);
        this.toolbar = toolbar;
        if (toolbar != null)
            content.getContent().add(0, toolbar);
    }

    /// Installs a left-aligned toolbar containing the supplied controls in order.
    /// If search is enabled, the search button is appended automatically.
    protected final void setToolbarButtons(List<Node> buttons) {
        if (normalToolbar == null) {
            normalToolbar = new HBox();
            normalToolbar.setAlignment(Pos.CENTER_LEFT);
            normalToolbar.setPickOnBounds(false);
        }
        normalToolbar.getChildren().setAll(buttons);
        if (searchButton != null)
            normalToolbar.getChildren().add(searchButton);
        installManagedToolbar();
    }

    /// Creates a toolbar refresh button that invokes `action` and is disabled while loading.
    protected final JFXButton createRefreshButton(Runnable action) {
        return createToolbarButton(i18n("button.refresh"), SVG.REFRESH, () -> {
            if (!isLoading())
                action.run();
        });
    }

    /// Runs an asynchronous refresh on the I/O scheduler, discarding superseded results and managing [#loadingProperty()].
    ///
    /// @param loader  background task producing items; returning `null` clears the list
    /// @param onError handles exceptions thrown by `loader` on the JavaFX thread when this refresh is still current
    protected final void refreshAsync(Callable<@Nullable List<T>> loader, Consumer<Throwable> onError) {
        refreshAsync(loader, items -> {
            if (items == null)
                sourceItems.clear();
            else
                sourceItems.setAll(items);
        }, onError);
    }

    /// Runs an asynchronous refresh on the I/O scheduler, discarding superseded results and managing [#loadingProperty()].
    ///
    /// @param loader    background task producing a result on the I/O thread
    /// @param onSuccess handles the loaded result on the JavaFX thread when this refresh is still current
    /// @param onError   handles exceptions thrown by `loader` on the JavaFX thread when this refresh is still current
    protected final <R extends @Nullable Object> void refreshAsync(Callable<R> loader, Consumer<R> onSuccess, Consumer<Throwable> onError) {
        long requestId = ++refreshRequestId;
        setLoading(true);
        Task.supplyAsync(Schedulers.io(), loader)
                .whenCompleteAsync(Schedulers.javafx(), (result, exception) -> {
                    if (requestId != refreshRequestId)
                        return;
                    try {
                        if (exception == null) {
                            onSuccess.accept(result);
                        } else {
                            onError.accept(exception);
                        }
                    } finally {
                        setLoading(false);
                    }
                })
                .start();
    }

    /// Enables debounced search filtering using the shared query syntax and adds search buttons to the managed toolbars.
    protected final void enableSearch(BiPredicate<T, Predicate<@Nullable String>> matcher) {
        this.searchMatcher = matcher;
        if (searchBar == null) {
            searchBar = new HBox();
            searchBar.setAlignment(Pos.CENTER);
            searchBar.setPadding(new Insets(0, 5, 0, 5));

            searchField = new JFXTextField();
            searchField.setPromptText(i18n("search"));
            HBox.setHgrow(searchField, Priority.ALWAYS);

            searchPause = new PauseTransition(Duration.millis(100));
            searchPause.setOnFinished(e -> applySearch());
            searchField.textProperty().addListener((observable, oldValue, newValue) -> {
                if (searching.get() || !StringUtils.isBlank(newValue)) {
                    searchPause.setRate(1);
                    searchPause.playFromStart();
                }
            });

            JFXButton closeSearchBar = createToolbarButton(null, SVG.CLOSE, this::closeSearch);
            searchField.addEventHandler(KeyEvent.KEY_PRESSED, e -> {
                if (e.getCode() == KeyCode.ESCAPE && toolbar == toolbarPane && toolbarPane.getCurrentNode() == searchBar) {
                    closeSearch();
                    e.consume();
                }
            });
            searchBar.getChildren().setAll(searchField, closeSearchBar);

            searchButton = createToolbarButton(i18n("search"), SVG.SEARCH, this::openSearch);
            if (normalToolbar != null && !normalToolbar.getChildren().contains(searchButton)) {
                normalToolbar.getChildren().add(searchButton);
            }

            selectionSearchButton = createToolbarButton(i18n("search"), SVG.SEARCH, this::openSearch);
            if (selectingToolbar != null && !selectingToolbar.getChildren().contains(selectionSearchButton)) {
                int cancelIndex = selectionCancelButton != null
                        ? selectingToolbar.getChildren().indexOf(selectionCancelButton)
                        : -1;
                if (cancelIndex >= 0) {
                    selectingToolbar.getChildren().add(cancelIndex, selectionSearchButton);
                } else {
                    selectingToolbar.getChildren().add(selectionSearchButton);
                }
            }
        }
        installSearchShortcut();
        installManagedToolbar();
    }

    /// Exits search mode, clears the query, and restores all items while keeping any previous selection.
    protected final void closeSearch() {
        if (searchBar == null)
            return;
        searching.set(false);
        preferSearchToolbar = false;
        if (searchField != null)
            searchField.clear();
        if (searchPause != null)
            searchPause.stop();
        updateSearchPredicate(null);
        updateActiveToolbar();
    }

    /// Enables multiple selection and installs a selecting toolbar with the supplied actions plus select-all, optional search, and cancel buttons.
    protected final void enableSelectionToolbar(List<Node> actions) {
        listView.getSelectionModel().setSelectionMode(SelectionMode.MULTIPLE);

        if (!selectionToolbarInitialized) {
            selectionToolbarInitialized = true;
            selectingToolbar = new HBox();
            selectingToolbar.setAlignment(Pos.CENTER_LEFT);
            selectingToolbar.setPickOnBounds(false);
        }

        if (selectAllListener != null) {
            getSelectedItems().removeListener(selectAllListener);
            listView.getItems().removeListener(selectAllListener);
        }

        // Avoid selectAll() because it clears selection first and causes the toolbar to flicker.
        JFXButton selectAllButton = createToolbarButton(i18n("button.select_all"), SVG.SELECT_ALL, () -> {
            int size = listView.getItems().size();
            if (size > 0)
                listView.getSelectionModel().selectRange(0, size);
        });
        selectAllListener = obs -> {
            int total = listView.getItems().size();
            int selected = getSelectedItems().size();
            selectAllButton.setDisable(total == 0 || selected == total);
        };
        getSelectedItems().addListener(selectAllListener);
        listView.getItems().addListener(selectAllListener);
        selectAllListener.invalidated(null);

        selectionCancelButton = createToolbarButton(i18n("button.cancel"), SVG.CANCEL, () -> listView.getSelectionModel().clearSelection());

        assert selectingToolbar != null;
        selectingToolbar.getChildren().setAll(actions);
        selectingToolbar.getChildren().add(selectAllButton);
        if (selectionSearchButton != null)
            selectingToolbar.getChildren().add(selectionSearchButton);
        selectingToolbar.getChildren().add(selectionCancelButton);

        installManagedToolbar();
    }

    /// Sets the placeholder text shown when the list is empty, switching to a no-results message while searching.
    protected final void setEmptyPlaceholder(String emptyText) {
        StackPane placeholderContainer = new StackPane();
        placeholderContainer.getStyleClass().add("notice-pane");
        Label placeholderLabel = new Label();
        placeholderLabel.textProperty().bind(
                Bindings.when(searching).then(i18n("search.no_results_found")).otherwise(emptyText)
        );
        placeholderContainer.getChildren().add(placeholderLabel);
        listView.setPlaceholder(placeholderContainer);
    }

    /// Installs [#toolbarPane] if needed and refreshes its visible child.
    private void installManagedToolbar() {
        updateActiveToolbar();
    }

    /// Installs `Ctrl+F` / `Cmd+F` handling on both this pane and its active scene.
    private void installSearchShortcut() {
        if (searchShortcutListenerInstalled)
            return;
        searchShortcutListenerInstalled = true;

        EventHandler<KeyEvent> shortcutHandler = this::handleSearchShortcut;
        addEventHandler(KeyEvent.KEY_PRESSED, shortcutHandler);
        sceneProperty().addListener((obs, oldScene, newScene) -> {
            if (oldScene != null)
                oldScene.removeEventHandler(KeyEvent.KEY_PRESSED, shortcutHandler);
            if (newScene != null)
                newScene.addEventHandler(KeyEvent.KEY_PRESSED, shortcutHandler);
        });
        Scene currentScene = getScene();
        if (currentScene != null) {
            currentScene.addEventHandler(KeyEvent.KEY_PRESSED, shortcutHandler);
        }
    }

    /// Handles `Ctrl+F` / `Cmd+F` by opening and focusing the search field when appropriate.
    private void handleSearchShortcut(KeyEvent e) {
        if (e.isConsumed() || searchBar == null || searchField == null || !SEARCH_SHORTCUT.match(e))
            return;
        if (e.getTarget() != this && !canHandleSceneSearchShortcut())
            return;
        openSearch();
        e.consume();
    }

    /// Checks whether a scene-level search shortcut should be handled by this list pane.
    private boolean canHandleSceneSearchShortcut() {
        if (isDisabled() || !isTreeVisible())
            return false;
        Scene scene = getScene();
        if (scene == null)
            return false;
        Node focusOwner = scene.getFocusOwner();
        if (focusOwner == null)
            return true;
        if (focusOwner instanceof TextInputControl)
            return false;
        return !isObscuredByFocusedOverlay(focusOwner);
    }

    /// Returns whether this node and all of its ancestors are marked visible.
    private boolean isTreeVisible() {
        for (Node node = this; node != null; node = node.getParent()) {
            if (!node.isVisible())
                return false;
        }
        return getScene() != null;
    }

    /// Returns whether `focusOwner` belongs to a higher sibling branch inside an enclosing [StackPane].
    private boolean isObscuredByFocusedOverlay(Node focusOwner) {
        Node focusBranch = focusOwner;
        for (Parent parent = focusOwner.getParent(); parent != null; focusBranch = parent, parent = parent.getParent()) {
            if (parent == this)
                return false;
            Node thisBranch = findDirectChildContainingThis(parent);
            if (thisBranch != null) {
                if (parent instanceof StackPane stackPane) {
                    int thisIndex = stackPane.getChildren().indexOf(thisBranch);
                    int focusIndex = stackPane.getChildren().indexOf(focusBranch);
                    return focusIndex > thisIndex;
                }
                return false;
            }
        }
        return false;
    }

    /// Returns the direct child of `ancestor` that contains this pane, or null if `ancestor` is not an ancestor.
    private @Nullable Node findDirectChildContainingThis(Parent ancestor) {
        for (Node node = this; node != null; node = node.getParent()) {
            if (node.getParent() == ancestor)
                return node;
        }
        return null;
    }

    /// Switches to the search toolbar and focuses its input field without clearing selection.
    private void openSearch() {
        if (searchBar == null || searchField == null)
            return;
        searching.set(true);
        preferSearchToolbar = true;
        boolean alreadyShowingSearchBar = this.toolbar == toolbarPane && toolbarPane.getCurrentNode() == searchBar;
        updateActiveToolbar();
        if (alreadyShowingSearchBar) {
            focusSearchField();
        }
    }

    /// Selects the appropriate toolbar mode for the current selection and search state.
    private void updateActiveToolbar() {
        boolean hasSelection = selectingToolbar != null && !listView.getSelectionModel().isEmpty();
        boolean isSearchingNow = searchBar != null && searching.get();
        if (isSearchingNow && (preferSearchToolbar || !hasSelection)) {
            changeToolbar(searchBar);
        } else if (hasSelection) {
            changeToolbar(selectingToolbar);
        } else if (normalToolbar != null) {
            changeToolbar(normalToolbar);
        } else if (this.toolbar == toolbarPane) {
            setToolbar(null);
        }
    }

    /// Shows the requested toolbar and focuses the search input when appropriate.
    private void changeToolbar(HBox newToolbar) {
        boolean wasAttached = this.toolbar == toolbarPane;
        if (!wasAttached) {
            setToolbar(toolbarPane);
        }
        @Nullable Node oldToolbar = toolbarPane.getCurrentNode();
        if (!wasAttached || oldToolbar != newToolbar) {
            toolbarPane.setContent(newToolbar, (!wasAttached || oldToolbar == null) ? ContainerAnimations.NONE : ContainerAnimations.FADE);
            if (newToolbar == searchBar) {
                focusSearchField();
            }
        }
    }

    /// Requests focus for [#searchField] on the next pulse and selects its text.
    private void focusSearchField() {
        if (searchField == null)
            return;
        // Defer focus request to the next pulse so the clicked search button does not steal focus back.
        Platform.runLater(() -> {
            if (searching.get() && this.toolbar == toolbarPane && toolbarPane.getCurrentNode() == searchBar) {
                searchField.requestFocus();
                searchField.selectAll();
            }
        });
    }

    /// Applies the current query text to [#filteredItems].
    private void applySearch() {
        if (searchMatcher == null || searchField == null)
            return;
        String queryString = searchField.getText();
        if (StringUtils.isBlank(queryString)) {
            updateSearchPredicate(null);
        } else {
            Predicate<@Nullable String> predicate;
            try {
                predicate = StringUtils.compileQuery(queryString);
            } catch (PatternSyntaxException e) {
                LOG.warning("Illegal regular expression", e);
                updateSearchPredicate(item -> false);
                return;
            }

            BiPredicate<T, Predicate<@Nullable String>> matcher = searchMatcher;
            updateSearchPredicate(item -> item != null && matcher.test(item, predicate));
        }
    }

    /// Updates [#filteredItems]'s predicate while preserving selections across hidden items.
    private void updateSearchPredicate(@Nullable Predicate<T> predicate) {
        if (predicate == null && filteredItems.getPredicate() == null)
            return;

        for (T item : getSelectedItems()) {
            if (item != null)
                hiddenSelection.add(item);
        }

        updatingFilter = true;
        try {
            filteredItems.setPredicate(predicate);
            if (!hiddenSelection.isEmpty()) {
                List<Integer> indicesToSelect = new ArrayList<>();
                for (int i = 0, size = filteredItems.size(); i < size; i++) {
                    T item = filteredItems.get(i);
                    if (hiddenSelection.remove(item) && !listView.getSelectionModel().isSelected(i)) {
                        indicesToSelect.add(i);
                    }
                }
                if (!indicesToSelect.isEmpty()) {
                    int first = indicesToSelect.get(0);
                    if (indicesToSelect.size() == 1) {
                        listView.getSelectionModel().select(first);
                    } else {
                        int[] rest = new int[indicesToSelect.size() - 1];
                        for (int i = 1; i < indicesToSelect.size(); i++) {
                            rest[i - 1] = indicesToSelect.get(i);
                        }
                        listView.getSelectionModel().selectIndices(first, rest);
                    }
                }
            }
        } finally {
            updatingFilter = false;
        }
        updateActiveToolbar();
    }

    /// Adds a node below the list and its status indicator.
    protected final void addFooter(Node footer) {
        content.getContent().add(footer);
    }

    /// Returns the items currently displayed by the list view, including any active filtering.
    public final ObservableList<T> getItems() {
        return listView.getItems();
    }

    /// Returns the property controlling search mode.
    public final BooleanProperty searchingProperty() {
        return searching;
    }

    /// Returns whether search mode is currently active.
    public final boolean isSearching() {
        return searching.get();
    }

    /// Returns the property controlling the loading indicator.
    public final BooleanProperty loadingProperty() {
        return spinner.loadingProperty();
    }

    /// Returns whether the loading indicator is active.
    public final boolean isLoading() {
        return spinner.isLoading();
    }

    /// Shows or hides the loading indicator.
    public final void setLoading(boolean loading) {
        spinner.setLoading(loading);
    }

    /// Returns the failure message property.
    public final StringProperty failedReasonProperty() {
        return spinner.failedReasonProperty();
    }

    /// Returns the failure message, or null when no failure is displayed or pending.
    public final @Nullable String getFailedReason() {
        return spinner.getFailedReason();
    }

    /// Sets the message displayed when loading ends, or clears it with null.
    public final void setFailedReason(@Nullable String reason) {
        spinner.setFailedReason(reason);
    }

    /// Handles failure actions that reach this page, including clicks from its spinner.
    private final ObjectProperty<@Nullable EventHandler<Event>> onFailedAction =
            new SimpleObjectProperty<>(this, "onFailedAction") {
                @Override
                protected void invalidated() {
                    setEventHandler(SpinnerPane.FAILED_ACTION, get());
                }
            };

    /// Returns the handler property for clicks on the failure message.
    public final ObjectProperty<@Nullable EventHandler<Event>> onFailedActionProperty() {
        return onFailedAction;
    }

    /// Returns the handler for clicks on the failure message, or null if absent.
    public final @Nullable EventHandler<Event> getOnFailedAction() {
        return onFailedAction.get();
    }

    /// Sets the handler for clicks on the failure message, or removes it with null.
    public final void setOnFailedAction(@Nullable EventHandler<Event> handler) {
        onFailedAction.set(handler);
    }

    /// Creates a toolbar action with a 20-pixel icon and optional label.
    protected static JFXButton createToolbarButton(@Nullable String text, SVG icon, Runnable action) {
        JFXButton button = new JFXButton();
        button.getStyleClass().add("jfx-tool-bar-button");
        button.setGraphic(icon.createIcon(20));
        button.setText(text);
        button.setOnAction(e -> action.run());
        return button;
    }
}
