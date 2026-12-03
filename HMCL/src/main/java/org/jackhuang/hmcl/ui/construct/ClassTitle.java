// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.construct;

import javafx.scene.Node;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.shape.Rectangle;
import javafx.scene.text.Text;
import org.jackhuang.hmcl.util.Lang;
import org.jetbrains.annotations.NotNullByDefault;

/// Displays a section header with a full-width horizontal underline.
///
/// @author huangyuhui
@NotNullByDefault
public class ClassTitle extends StackPane {
    /// The header content displayed above the underline.
    private final Node content;

    /// Creates a section header containing plain text.
    public ClassTitle(String text) {
        this(new Text(text));
    }

    /// Creates a section header wrapping the given content node above a full-width underline.
    public ClassTitle(Node content) {
        this.content = content;

        VBox vbox = new VBox();
        vbox.getChildren().addAll(content, new Divider());
        getChildren().setAll(vbox);
        getStyleClass().add("class-title");
    }

    /// Creates a section header with text on the left and an auxiliary node on the right.
    public ClassTitle(String text, Node rightNode) {
        this(Lang.apply(new BorderPane(), borderPane -> {
            borderPane.setLeft(Lang.apply(new VBox(), vBox -> vBox.getChildren().setAll(new Text(text))));
            borderPane.setRight(rightNode);
        }));
    }

    /// Returns the header content node displayed above the underline.
    public Node getContent() {
        return content;
    }

    /// Hosts the underline [Rectangle] without feeding its stretched width back into layout minimums.
    @NotNullByDefault
    private static final class Divider extends Region {
        /// The logical thickness of the underline, in pixels.
        private static final double HEIGHT = 1.0;

        /// The unmanaged underline shape styled by `.class-title Rectangle`.
        private final Rectangle line = new Rectangle();

        /// Creates a 1-pixel underline that tracks the allocated width during layout.
        private Divider() {
            line.setManaged(false);
            line.setHeight(HEIGHT);
            getChildren().add(line);
        }

        /// Returns zero so the underline never prevents the header from shrinking.
        @Override
        protected double computeMinWidth(double height) {
            return 0;
        }

        /// Returns zero so the header's preferred width is determined solely by its content.
        @Override
        protected double computePrefWidth(double height) {
            return 0;
        }

        /// Returns the fixed underline thickness.
        @Override
        protected double computeMinHeight(double width) {
            return HEIGHT;
        }

        /// Returns the fixed underline thickness.
        @Override
        protected double computePrefHeight(double width) {
            return HEIGHT;
        }

        /// Returns the fixed underline thickness.
        @Override
        protected double computeMaxHeight(double width) {
            return HEIGHT;
        }

        /// Stretches the unmanaged underline to match this region's allocated width.
        @Override
        protected void layoutChildren() {
            line.setWidth(getWidth());
        }
    }
}
