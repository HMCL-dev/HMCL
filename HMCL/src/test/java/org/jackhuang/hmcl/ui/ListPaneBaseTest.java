// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui;

import javafx.application.Platform;
import javafx.collections.ListChangeListener;
import javafx.event.Event;
import javafx.event.EventType;
import javafx.geometry.Bounds;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.MultipleSelectionModel;
import javafx.scene.control.SelectionMode;
import javafx.scene.input.ContextMenuEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.input.PickResult;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/// Exercises item context menu requests on a list with multiple selection.
@NotNullByDefault
@EnabledIf("org.jackhuang.hmcl.JavaFXLauncher#isStarted")
public final class ListPaneBaseTest {

    /// Right-clicking reports the clicked item and never changes the selection, not even temporarily.
    @Test
    void rightClickKeepsSelection() throws Exception {
        onFxThread(() -> {
            for (int[] selected : new int[][]{{}, {1}, {0, 2, 3}}) {
                for (int clicked = 0; clicked < 4; clicked++) {
                    TestPage page = new TestPage();
                    page.select(selected);
                    page.rightClick(clicked, MouseButton.SECONDARY, false);
                    page.assertRequested(clicked, selected);
                }
            }
        });
    }

    /// Control-click on macOS arrives as a primary press that triggers the context menu.
    @Test
    void controlClickOnMacKeepsSelection() throws Exception {
        onFxThread(() -> {
            TestPage page = new TestPage();
            page.select(0, 2, 3);
            page.rightClick(1, MouseButton.PRIMARY, true);
            page.assertRequested(1, 0, 2, 3);
        });
    }

    /// The menu key acts on a single selected item and does nothing for an ambiguous selection.
    @Test
    void keyboardRequestUsesSingleSelection() throws Exception {
        onFxThread(() -> {
            TestPage page = new TestPage();
            page.select(2);
            page.requestContextMenu(page.getListView(), true);
            page.assertRequested(2, 2);

            page = new TestPage();
            page.select(0, 2);
            page.requestContextMenu(page.getListView(), true);
            assertEquals(List.of(), page.requested);
        });
    }

    /// Primary clicks still select the pressed row.
    @Test
    void primaryClickSelects() throws Exception {
        onFxThread(() -> {
            TestPage page = new TestPage();
            page.select(0, 2, 3);
            page.mouse(page.cell(1), MouseEvent.MOUSE_PRESSED, MouseButton.PRIMARY, false);
            page.mouse(page.cell(1), MouseEvent.MOUSE_RELEASED, MouseButton.PRIMARY, false);
            assertEquals(List.of(1), page.selection().getSelectedIndices());
            assertEquals(List.of(), page.requested);
        });
    }

    /// Runs an action on the JavaFX thread and propagates its failure.
    private static void onFxThread(Runnable action) throws Exception {
        FutureTask<@Nullable Void> task = new FutureTask<>(action, null);
        Platform.runLater(task);
        task.get(10, TimeUnit.SECONDS);
    }

    /// A list of four labels that records context menu requests and selection changes.
    @NotNullByDefault
    private static final class TestPage extends ListPaneBase<String> {
        /// Items passed to the context menu action.
        private final List<String> requested = new ArrayList<>();
        /// Number of selection changes since the initial selection was made.
        private int selectionChanges;

        /// Creates a laid-out page without showing a window.
        private TestPage() {
            getListView().getSelectionModel().setSelectionMode(SelectionMode.MULTIPLE);
            setOnItemContextMenuRequested(requested::add);
            getItems().setAll("a", "b", "c", "d");
            new Scene(this, 400, 400);
            applyCss();
            layout();
        }

        /// Creates a cell displaying the item in a label.
        @Override
        protected ItemCell<String> createItemCell(ListView<String> listView) {
            return new ItemCell<>(listView) {
                /// Displays the item text, or nothing when the cell is empty.
                @Override
                protected void updateListItem(@Nullable String item) {
                    setContent(item == null ? null : new Label(item));
                }
            };
        }

        /// Returns the list's selection model.
        private MultipleSelectionModel<String> selection() {
            return getListView().getSelectionModel();
        }

        /// Selects the given rows, then starts counting selection changes.
        private void select(int... indices) {
            for (int index : indices)
                selection().select(index);
            selection().getSelectedIndices().addListener((ListChangeListener<Integer>) change -> selectionChanges++);
            selection().selectedItemProperty().addListener(observable -> selectionChanges++);
        }

        /// Returns the cell displaying the given row.
        private Node cell(int index) {
            return getListView().lookupAll(".list-cell").stream()
                    .filter(node -> Objects.equals(((ItemCell<?>) node).getItem(), getItems().get(index)))
                    .findFirst().orElseThrow();
        }

        /// Fires the events produced by a context menu click on a row.
        private void rightClick(int index, MouseButton button, boolean control) {
            Node cell = cell(index);
            mouse(cell, MouseEvent.MOUSE_PRESSED, button, control);
            requestContextMenu(cell, false);
            mouse(cell, MouseEvent.MOUSE_RELEASED, button, control);
        }

        /// Fires a mouse event at the center of a node; Control marks a popup trigger as on macOS.
        private void mouse(Node node, EventType<MouseEvent> type, MouseButton button, boolean control) {
            Bounds bounds = node.localToScene(node.getLayoutBounds());
            double x = bounds.getCenterX();
            double y = bounds.getCenterY();
            Event.fireEvent(node, new MouseEvent(type, x, y, x, y, button, 1,
                    false, control, false, false,
                    button == MouseButton.PRIMARY, false, button == MouseButton.SECONDARY,
                    false, control || button == MouseButton.SECONDARY, true, new PickResult(node, x, y)));
        }

        /// Fires a context menu request at the center of a node.
        private void requestContextMenu(Node node, boolean keyboard) {
            Bounds bounds = node.localToScene(node.getLayoutBounds());
            double x = bounds.getCenterX();
            double y = bounds.getCenterY();
            Event.fireEvent(node, new ContextMenuEvent(ContextMenuEvent.CONTEXT_MENU_REQUESTED,
                    x, y, x, y, keyboard, new PickResult(node, x, y)));
        }

        /// Asserts that only the given row was requested and that the selection was never touched.
        private void assertRequested(int index, int... selected) {
            assertEquals(List.of(getItems().get(index)), requested);
            assertArrayEquals(selected, selection().getSelectedIndices().stream().mapToInt(Integer::intValue).toArray());
            assertEquals(0, selectionChanges, "The selection must not change temporarily");
        }
    }
}
