// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.construct;

import com.jfoenix.effects.JFXDepthManager;
import javafx.scene.Node;
import javafx.scene.effect.DropShadow;
import javafx.scene.effect.Shadow;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Optional;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Displays the top dialog and retains the entries it covers until they are removed.
@NotNullByDefault
public class JFXDialogPane extends StackPane {
    /// Entries in insertion order, with the displayed entry last.
    private final ArrayList<Node> stack = new ArrayList<>();

    /// Cached projection of the task panel's background, excluded from layout and picking.
    private @Nullable Region taskShadow;

    /// Returns the number of entries, including covered dialogs.
    public int size() {
        return stack.size();
    }

    /// Returns the displayed entry, or an empty optional if the stack is empty.
    public Optional<Node> peek() {
        if (stack.isEmpty()) {
            return Optional.empty();
        } else {
            return Optional.of(stack.get(stack.size() - 1));
        }
    }

    /// Displays the new entry in place of the previous top entry.
    public void push(Node node) {
        stack.add(node);
        showEntry(node);

        LOG.info(this + " " + stack);
    }

    /// Removes the first matching entry, restoring the previous dialog if necessary.
    public void pop(Node node) {
        @Nullable Node previous = peek().orElse(null);
        boolean flag = stack.remove(node);
        @Nullable Node current = peek().orElse(null);
        if (previous != current)
            showEntry(current);

        LOG.info(this + " " + stack + ", removed: " + flag + ", object: " + node);
    }

    /// Keeps animated task rows out of the shadow input. Other dialogs may have
    /// transparent backgrounds and need the outline of their entire subtree.
    private void showEntry(@Nullable Node node) {
        if (taskShadow != null) {
            taskShadow.backgroundProperty().unbind();
            taskShadow = null;
        }

        if (node instanceof TaskDialogPane task) {
            setEffect(null);
            DropShadow depth = JFXDepthManager.getShadowAt(4);
            Region shadow = new Region();
            shadow.setManaged(false);
            shadow.setMouseTransparent(true);
            shadow.setCache(true);
            shadow.backgroundProperty().bind(task.backgroundProperty());
            // Shadow paints only the blur, preserving the panel's antialiased corners.
            shadow.setEffect(new Shadow(depth.getBlurType(), depth.getColor(), depth.getRadius()));
            shadow.setTranslateX(depth.getOffsetX());
            shadow.setTranslateY(depth.getOffsetY());
            taskShadow = shadow;
            getChildren().setAll(shadow, task);
        } else if (node != null) {
            JFXDepthManager.setDepth(this, 4);
            getChildren().setAll(node);
        } else {
            setEffect(null);
            getChildren().clear();
        }
    }

    /// Matches the shadow to the panel even when the stack is constrained by its host.
    @Override
    protected void layoutChildren() {
        super.layoutChildren();
        if (taskShadow != null) {
            Node task = stack.get(stack.size() - 1);
            taskShadow.resizeRelocate(task.getLayoutX(), task.getLayoutY(),
                    task.getLayoutBounds().getWidth(), task.getLayoutBounds().getHeight());
        }
    }

    /// Returns whether there are no entries.
    public boolean isEmpty() {
        return stack.isEmpty();
    }
}
