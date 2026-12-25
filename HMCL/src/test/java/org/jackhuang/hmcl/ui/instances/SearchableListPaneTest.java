// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.instances;

import javafx.application.Platform;
import javafx.collections.ListChangeListener;
import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.MultipleSelectionModel;
import javafx.scene.control.SelectionMode;
import javafx.scene.control.TextField;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.StackPane;
import org.jackhuang.hmcl.util.platform.OperatingSystem;
import org.jackhuang.hmcl.util.platform.SystemInfo;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/// Exercises search through the page's event dispatch chain and the JavaFX selection model.
@NotNullByDefault
@EnabledIf("org.jackhuang.hmcl.JavaFXLauncher#isStarted")
final class SearchableListPaneTest {
    /// Filters out a row before a selected row, or the selected row itself.
    @ParameterizedTest
    @ValueSource(strings = {"a", "alpha", "missing"})
    void restoresOriginalRowsAfterFiltering(String query) throws Exception {
        var list = searchWithSelection(query);
        onFxThread(() -> {
            assertTrue(list.selection.isEmpty());
            list.find();
            assertEquals(query, list.input.getText());
            list.escape();
            assertEquals(4, list.getItems().size());
            assertEquals(List.of(0, 2), list.selection.getSelectedIndices());
            assertEquals(0, list.selection.getSelectedIndex());
            assertEquals(0, list.view.getFocusModel().getFocusedIndex());
            assertEquals(0, list.backCount);

            list.escape();
            assertTrue(list.selection.isEmpty());
            assertEquals(0, list.backCount);
            list.escape();
            assertEquals(1, list.backCount);
        });
    }

    /// Shift selection in filtered results starts at the focused result.
    @Test
    void startsRangeAtFocusedResult() throws Exception {
        var list = searchWithSelection("a");
        onFxThread(() -> {
            list.view.requestFocus();
            assertEquals(0, list.view.getFocusModel().getFocusedIndex());
            list.view.fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.DOWN, true, false, false, false));
            assertEquals(List.of(0, 1), list.selection.getSelectedIndices());
        });
    }

    /// Shift selection continues from the original anchor even when focus moved independently.
    @Test
    void restoresRangeSelection() throws Exception {
        onFxThread(() -> {
            var list = new TestList(SelectionMode.MULTIPLE);
            var view = list.view;
            list.selection.select(2);
            list.selection.select(0);
            view.getFocusModel().focus(1);
            list.find();
            list.escape();
            assertEquals(0, list.selection.getSelectedIndex());
            assertEquals(1, view.getFocusModel().getFocusedIndex());
            view.fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.UP, true, false, false, false));
            assertEquals(List.of(0, 1, 2), list.selection.getSelectedIndices());
        });
    }

    /// Removed rows are not replaced by newly loaded rows at the same index.
    @Test
    void dropsRemovedRows() throws Exception {
        var list = searchWithSelection("alpha");
        onFxThread(() -> {
            list.sourceItems.set(2, new Label("apple"));
            list.escape();
            assertEquals(List.of(0), list.selection.getSelectedIndices());
        });
    }

    /// Selecting a result supersedes the pre-search selection.
    @Test
    void keepsNewSelectionWhenSearchIsReopened() throws Exception {
        var list = searchWithSelection("a");
        onFxThread(() -> {
            list.selection.select(2);
            list.find();
            list.escape();
            assertEquals(List.of(3), list.selection.getSelectedIndices());
        });
    }

    /// Clearing a result selection returns to the same query and discards the original selection.
    @Test
    void clearingResultsReturnsToSearch() throws Exception {
        var list = searchWithSelection("alpha");
        onFxThread(() -> {
            list.selection.select(0);
            list.escape();
            assertEquals("alpha", list.input.getText());
            assertSame(list.getScene(), list.input.getScene());
            assertEquals(1, list.getItems().size());
            list.escape();
            assertEquals(4, list.getItems().size());
            assertTrue(list.selection.isEmpty());
            assertEquals(0, list.backCount);
        });
    }

    /// Single selection never intercepts Escape after the search field closes.
    @Test
    void singleSelectionAllowsNavigation() throws Exception {
        onFxThread(() -> {
            var list = new TestList(SelectionMode.SINGLE);
            list.find();
            list.selection.select(0);
            list.escape();
            assertNull(list.input.getScene());
            assertEquals(0, list.backCount);
            list.escape();
            assertEquals(1, list.backCount);
        });
    }

    /// Shortcuts ignore disabled pages and additional modifiers, and refocus an open field.
    @Test
    void routesOnlyThePlatformSearchShortcut() throws Exception {
        var list = createList();
        onFxThread(() -> {
            list.setDisable(true);
            list.find();
            assertNull(list.input.getScene());
            list.setDisable(false);
            list.sidebar.fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.F, true, !MAC, false, MAC));
            list.sidebar.fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.F, false, true, true, false));
            assertNull(list.input.getScene());
            list.find();
        });
        onFxThread(() -> {
            assertSame(list.input, list.getScene().getFocusOwner());
            list.sidebar.requestFocus();
            assertSame(list.sidebar, list.getScene().getFocusOwner());
            list.find();
        });
        onFxThread(() -> {
            assertSame(list.input, list.getScene().getFocusOwner());
            list.input.setText("alpha");
            list.input.fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.ESCAPE, false, false, false, false));
            assertSame(list.view, list.getScene().getFocusOwner());
            assertNull(list.input.getScene());
            assertTrue(list.input.getText().isEmpty());
            assertEquals(0, list.backCount);
        });
    }

    /// Whether the platform uses Command as the shortcut modifier.
    private static final boolean MAC = SystemInfo.CURRENT_OS == OperatingSystem.MACOS;

    /// Starts a search from the sidebar and waits for the actual debounce callback.
    private static TestList searchWithSelection(String query) throws Exception {
        CountDownLatch filtered = new CountDownLatch(1);
        var list = createList();
        onFxThread(() -> {
            list.selection.select(2);
            list.selection.select(0);
            list.find();
            list.getItems().addListener((ListChangeListener<Label>) change -> filtered.countDown());
            list.input.setText(query);
        });
        assertTrue(filtered.await(5, TimeUnit.SECONDS));
        return list;
    }

    /// Builds the page and scene on the JavaFX application thread.
    private static TestList createList() throws Exception {
        return CompletableFuture.supplyAsync(() -> new TestList(SelectionMode.MULTIPLE), Platform::runLater).get(10, TimeUnit.SECONDS);
    }

    /// Dispatches work to the application thread and propagates assertion failures.
    private static void onFxThread(Runnable action) throws Exception {
        CompletableFuture.runAsync(action, Platform::runLater).get(10, TimeUnit.SECONDS);
    }

    /// A page with a sidebar and four rows, three of which match the prefix "a".
    @NotNullByDefault
    private static final class TestList extends SearchableListPane<Label> {
        /// Receives keyboard events outside the list.
        private final StackPane sidebar = new StackPane();
        /// Receives focus and range-selection keys.
        private final ListView<Label> view = getListView();
        /// Tracks the selected rows in the filtered view.
        private final MultipleSelectionModel<Label> selection = view.getSelectionModel();
        /// Search input shared by successive toolbar changes.
        private final TextField input = (TextField) searchBar.getChildren().get(0);
        /// Counts Escape events that reach the enclosing navigator.
        private int backCount;

        /// Installs page shortcuts below the simulated navigator.
        TestList(SelectionMode mode) {
            super(mode, "");
            if (mode == SelectionMode.MULTIPLE)
                setSelectionActions();
            sourceItems.addAll(new Label("alpha"), new Label("beta"), new Label("apple"), new Label("apricot"));
            var page = new StackPane(sidebar, this);
            installShortcuts(page, () -> this);
            var navigator = new StackPane(page);
            navigator.addEventHandler(KeyEvent.KEY_PRESSED, event -> {
                if (event.getCode() == KeyCode.ESCAPE)
                    backCount++;
            });
            new Scene(navigator);
            navigator.applyCss();
        }

        /// Sends the platform's search shortcut to the sidebar.
        void find() {
            sidebar.fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.F, false, !MAC, false, MAC));
        }

        /// Sends Escape to the sidebar.
        void escape() {
            sidebar.fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.ESCAPE, false, false, false, false));
        }

        /// Matches the beginning of each label.
        @Override
        protected Predicate<Label> createPredicate(String query) {
            return item -> item.getText().startsWith(query);
        }

        @Override
        protected ItemCell<Label> createItemCell(ListView<Label> listView) {
            return ItemCell.forNode(listView);
        }
    }
}
