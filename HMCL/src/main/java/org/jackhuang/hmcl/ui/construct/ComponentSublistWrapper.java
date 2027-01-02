// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.construct;

import javafx.animation.*;
import javafx.application.Platform;
import javafx.beans.InvalidationListener;
import javafx.css.PseudoClass;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.shape.Rectangle;
import javafx.util.Duration;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.SVG;
import org.jackhuang.hmcl.ui.animation.AnimationUtils;
import org.jackhuang.hmcl.ui.animation.Motion;
import org.jackhuang.hmcl.util.StringUtils;
import org.jetbrains.annotations.Nullable;

/// @author Glavo
final class ComponentSublistWrapper extends VBox implements NoPaddingComponent {
    private VBox container;
    private Animation expandAnimation;
    private boolean expanded = false;

    /// Creates an expandable row whose background corners also clip its header and expanded content.
    ComponentSublistWrapper(ComponentSublist sublist) {
        this.getStyleClass().add("options-sublist-wrapper");
        backgroundProperty().addListener(observable -> ComponentList.updateRowClip(this));

        Node expandIcon = SVG.KEYBOARD_ARROW_DOWN.createIcon(20);
        expandIcon.getStyleClass().add("expand-icon");
        expandIcon.setMouseTransparent(true);

        LineButton header = new LineButton();
        header.getStyleClass().add("options-sublist-header");
        header.titleProperty().bind(sublist.titleProperty());
        header.subtitleProperty().bind(sublist.subtitleProperty());
        header.leadingProperty().bind(sublist.leadingProperty());
        header.trailingTextProperty().bind(sublist.descriptionProperty());
        HBox headerActions = new HBox(LineComponent.SPACING, expandIcon);
        headerActions.setAlignment(Pos.CENTER_LEFT);
        headerActions.setPickOnBounds(false);
        header.setTrailingIcon(headerActions);
        header.setOnAction(event -> {
            if (expandAnimation != null && expandAnimation.getStatus() == Animation.Status.RUNNING) {
                expandAnimation.stop();
            }

            boolean expanded = !this.expanded;
            this.expanded = expanded;
            if (expanded) {
                sublist.doLazyInit();

                if (container == null) {
                    this.container = new VBox();
                    this.container.getStyleClass().add("container");
                    FXUtils.setLimitHeight(container, 0);

                    Rectangle rectangle = FXUtils.setOverflowHidden(container);
                    rectangle.getStyleClass().add("overflow-hidden");

                    var last = PseudoClass.getPseudoClass("last");

                    InvalidationListener updateArc = o -> {
                        if (ComponentSublistWrapper.this.getPseudoClassStates().contains(last)) {
                            rectangle.setArcHeight(4);
                            rectangle.setArcWidth(4);
                        } else {
                            rectangle.setArcHeight(0);
                            rectangle.setArcWidth(0);
                        }
                    };
                    updateArc.invalidated(null);
                    ComponentSublistWrapper.this.getPseudoClassStates().addListener(updateArc);

                    container.getChildren().setAll(sublist);
                    ComponentSublistWrapper.this.getChildren().add(container);

                    this.applyCss();
                }

                this.layout();
            }

            Platform.runLater(() -> {
                double targetRotate = expanded ? -180 : 0;
                if (container != null && (!expanded || container.getMinHeight() == Region.USE_COMPUTED_SIZE)) {
                    double currentHeight = container.getHeight() > 0 ? container.getHeight() : computeContentHeight(sublist);
                    setContentHeight(currentHeight);
                }

                if (AnimationUtils.isAnimationEnabled()) {
                    double currentRotate = expandIcon.getRotate();
                    Duration duration = Motion.LONG2.multiply(Math.abs(currentRotate - targetRotate) / 180.0);
                    Interpolator interpolator = Motion.EASE_IN_OUT_CUBIC_EMPHASIZED;
                    double targetHeight = expanded ? computeContentHeight(sublist) : 0;

                    expandAnimation = new Timeline(
                            new KeyFrame(duration,
                                    new KeyValue(container.minHeightProperty(), targetHeight, interpolator),
                                    new KeyValue(container.prefHeightProperty(), targetHeight, interpolator),
                                    new KeyValue(container.maxHeightProperty(), targetHeight, interpolator),
                                    new KeyValue(expandIcon.rotateProperty(), targetRotate, interpolator))
                    );
                    expandAnimation.setOnFinished(e -> {
                        if (this.expanded) {
                            releaseContentHeight();
                        }
                    });

                    expandAnimation.play();
                } else {
                    if (expanded) {
                        releaseContentHeight();
                    } else {
                        setContentHeight(0);
                    }
                    expandIcon.setRotate(targetRotate);
                }
            });
        });

        FXUtils.onChangeAndOperate(sublist.largeTitleProperty(), header::setLargeTitle);

        InvalidationListener updateTitleTrailing = observable -> {
            Node titleTrailing = sublist.getTitleTrailing();
            String tip = sublist.getTip();

            if (titleTrailing == null && StringUtils.isBlank(tip)) {
                header.setTitleTrailing(null);
                return;
            }

            HBox box = new HBox(4);
            box.addEventHandler(MouseEvent.MOUSE_CLICKED, event -> event.consume());
            if (titleTrailing != null) {
                box.getChildren().add(titleTrailing);
            }
            if (!StringUtils.isBlank(tip)) {
                var tipContainer = new StackPane(SVG.INFO.createIcon(16));
                FXUtils.installFastTooltip(tipContainer, tip);
                box.getChildren().add(tipContainer);
            }
            header.setTitleTrailing(box);
        };
        sublist.tipProperty().addListener(updateTitleTrailing);
        sublist.titleTrailingProperty().addListener(updateTitleTrailing);
        updateTitleTrailing.invalidated(null);

        InvalidationListener updateTrailing = observable -> {
            @Nullable Node trailing = sublist.getTrailing();
            if (trailing == null)
                headerActions.getChildren().setAll(expandIcon);
            else
                headerActions.getChildren().setAll(trailing, expandIcon);
        };
        sublist.trailingProperty().addListener(updateTrailing);
        updateTrailing.invalidated(null);

        this.getChildren().add(header);
    }

    /// Keeps the outer clip aligned with the row during layout and expand/collapse transitions.
    @Override
    public void resize(double width, double height) {
        super.resize(width, height);
        if (getClip() instanceof Region clip)
            clip.resize(width, height);
    }

    /// Returns the preferred height for the current sublist content.
    private double computeContentHeight(ComponentSublist sublist) {
        sublist.applyCss();

        double width = sublist.getWidth();
        if (width <= 0 && container != null) {
            width = container.getWidth();
        }
        if (width <= 0) {
            width = getWidth();
        }
        return sublist.prefHeight(width);
    }

    /// Applies the same fixed height to all height constraints used during expand/collapse animation.
    private void setContentHeight(double height) {
        if (container == null) {
            return;
        }

        container.setMinHeight(height);
        container.setPrefHeight(height);
        container.setMaxHeight(height);
    }

    // Restores natural height sizing while expanded so nested content can grow or shrink without clipping.
    private void releaseContentHeight() {
        if (container == null) {
            return;
        }

        container.setMinHeight(Region.USE_COMPUTED_SIZE);
        container.setPrefHeight(Region.USE_COMPUTED_SIZE);
        container.setMaxHeight(Region.USE_COMPUTED_SIZE);
    }
}
