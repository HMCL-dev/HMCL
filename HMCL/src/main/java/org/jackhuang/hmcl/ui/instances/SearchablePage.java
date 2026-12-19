// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.instances;

import javafx.scene.Node;
import javafx.scene.control.ListView;
import javafx.scene.control.MultipleSelectionModel;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyCodeCombination;
import javafx.scene.input.KeyCombination;
import javafx.scene.input.KeyEvent;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.util.List;

/// Represents a page that provides search functionality with an expandable search bar.
public interface SearchablePage {

    /// Strict Ctrl/Cmd+F match. Extra modifiers such as Alt or Shift are rejected.
    KeyCombination SEARCH_SHORTCUT = new KeyCodeCombination(KeyCode.F, KeyCombination.SHORTCUT_DOWN);

    /// Opens the search bar and requests focus for the search input field.
    void openSearch();

    /// Returns whether the search bar is currently visible/expanded.
    boolean isSearchBarVisible();

    /// Closes the search bar, stops pending search timers, and restores the previous toolbar.
    void closeSearch();

    /// Saves the current {@link ListView} selection, runs {@code restoreFilter}, then selects the same items again.
    /// Clearing a {@code FilteredList} predicate otherwise replaces the backing list and drops the selection.
    static <T> void restoreSelectionAfterFilterReset(ListView<T> listView, Runnable restoreFilter) {
        MultipleSelectionModel<T> selectionModel = listView.getSelectionModel();
        @Unmodifiable List<T> selected = List.copyOf(selectionModel.getSelectedItems());
        restoreFilter.run();
        if (selected.isEmpty()) {
            return;
        }
        selectionModel.clearSelection();
        for (T item : selected) {
            int index = listView.getItems().indexOf(item);
            if (index >= 0) {
                selectionModel.select(index);
            }
        }
    }

    /// Forwards Ctrl/Cmd+F to {@code node} when it is an enabled searchable page.
    static boolean tryOpenSearch(@Nullable Node node, KeyEvent e) {
        if (!SEARCH_SHORTCUT.match(e)) {
            return false;
        }
        SearchablePage page = asEnabled(node);
        if (page == null) {
            return false;
        }
        page.openSearch();
        e.consume();
        return true;
    }

    /// Forwards Escape to {@code node} when its search bar is visible.
    static boolean tryCloseSearch(@Nullable Node node, KeyEvent e) {
        if (e.getCode() != KeyCode.ESCAPE) {
            return false;
        }
        SearchablePage page = asEnabled(node);
        if (page == null || !page.isSearchBarVisible()) {
            return false;
        }
        page.closeSearch();
        e.consume();
        return true;
    }

    /// Returns {@code node} as a searchable page when it is present and enabled.
    static @Nullable SearchablePage asEnabled(@Nullable Node node) {
        if (node == null || node.isDisabled() || !(node instanceof SearchablePage page)) {
            return null;
        }
        return page;
    }
}
