// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.construct;

import javafx.scene.Node;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.text.Text;
import org.jetbrains.annotations.NotNullByDefault;

/// Displays a section header with a full-width horizontal underline.
///
/// @author huangyuhui
@NotNullByDefault
public class ClassTitle extends StackPane {
    /// The header content displayed above the underline.
    private final Node content;

    /// Creates a section header displaying the given text above a full-width underline.
    public ClassTitle(String text) {
        this.content = new Text(text);

        getChildren().setAll(new VBox(content));
        getStyleClass().add("class-title");
    }

    /// Returns the header content node displayed above the underline.
    public Node getContent() {
        return content;
    }
}
