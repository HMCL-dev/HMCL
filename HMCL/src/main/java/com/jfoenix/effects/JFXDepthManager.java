/*
 * Copyright (c) 2016 JFoenix
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of
 * this software and associated documentation files (the "Software"), to deal in
 * the Software without restriction, including without limitation the rights to
 * use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of
 * the Software, and to permit persons to whom the Software is furnished to do so,
 * subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS
 * FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR
 * COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER
 * IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN
 * CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */

package com.jfoenix.effects;

import javafx.scene.Node;
import javafx.scene.effect.BlurType;
import javafx.scene.effect.DropShadow;
import javafx.scene.layout.Pane;
import javafx.scene.paint.Color;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Unmodifiable;

/// Applies material shadows to nodes or their containers.
///
/// @author Shadi Shaheen
/// @version 1.0
/// @since 2016-03-09
@NotNullByDefault
public final class JFXDepthManager {
    /// Prevents instantiation.
    private JFXDepthManager() {
        throw new AssertionError();
    }

    /// Shared shadow templates indexed by depth.
    private static final DropShadow @Unmodifiable [] depth = {
            new DropShadow(BlurType.GAUSSIAN, Color.TRANSPARENT, 0, 0, 0, 0),
            new DropShadow(BlurType.GAUSSIAN, Color.rgb(0, 0, 0, 0.12), 4, 0, 0, 0),
            new DropShadow(BlurType.GAUSSIAN, Color.rgb(0, 0, 0, 0.16), 8, 0, 0, 4),
            new DropShadow(BlurType.GAUSSIAN, Color.rgb(0, 0, 0, 0.20), 12, 0, 0, 4),
            new DropShadow(BlurType.GAUSSIAN, Color.rgb(0, 0, 0, 0.24), 16, 0, 0, 4),
            new DropShadow(BlurType.GAUSSIAN, Color.rgb(0, 0, 0, 0.28), 20, 0, 0, 8)
    };

    /// Replaces the node's effect with a shadow that follows its transforms.
    /// Nonpositive levels clear the effect. Levels above five use level five.
    /// Use [#createMaterialNode(Node, int)] to apply the shadow to a parent instead.
    public static void setDepth(Node control, int level) {
        // Even a fully transparent shadow sends the subtree through an offscreen render pass.
        if (level <= 0) {
            control.setEffect(null);
            return;
        }
        level = Math.min(level, depth.length - 1);
        control.setEffect(new DropShadow(BlurType.GAUSSIAN,
                depth[level].getColor(),
                depth[level].getRadius(),
                depth[level].getSpread(),
                depth[level].getOffsetX(),
                depth[level].getOffsetY()));
    }

    /// Returns the number of shadow templates, including level zero.
    public static int getLevels() {
        return depth.length;
    }

    /// Returns the shared, mutable shadow template for the given level.
    ///
    /// @throws ArrayIndexOutOfBoundsException if the level is outside `[0, getLevels())`
    public static DropShadow getShadowAt(int level) {
        return depth[level];
    }

    /// Wraps the node in a pane sized to its preferred dimensions and applies
    /// [#setDepth(Node, int)] to the pane.
    public static Node createMaterialNode(Node control, int level) {
        Node container = new Pane(control) {
            @Override
            protected double computeMaxWidth(double height) {
                return computePrefWidth(height);
            }

            @Override
            protected double computeMaxHeight(double width) {
                return computePrefHeight(width);
            }

            @Override
            protected double computePrefWidth(double height) {
                return control.prefWidth(height);
            }

            @Override
            protected double computePrefHeight(double width) {
                return control.prefHeight(width);
            }
        };
        container.getStyleClass().add("depth-container");
        container.setPickOnBounds(false);
        setDepth(container, level);
        return container;
    }

    /// Replaces the node's effect with a small downward shadow.
    public static void pop(Node control) {
        control.setEffect(new DropShadow(BlurType.GAUSSIAN, Color.rgb(0, 0, 0, 0.26), 5, 0.05, 0, 1));
    }

}

