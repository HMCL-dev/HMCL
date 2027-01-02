/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package com.jfoenix.skins;

import com.jfoenix.controls.JFXProgressBar;
import com.jfoenix.utils.TreeShowingProperty;
import javafx.animation.*;
import javafx.scene.Node;
import javafx.scene.control.SkinBase;
import javafx.scene.layout.StackPane;
import javafx.scene.shape.Rectangle;
import javafx.util.Duration;
import org.jackhuang.hmcl.ui.animation.AnimationUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

/// Displays a rounded progress segment or a repeating sweep while progress is unknown.
///
/// @author Shadi Shaheen
/// @version 2.0
/// @since 2017-10-06
@NotNullByDefault
public class JFXProgressBarSkin extends SkinBase<JFXProgressBar> {

    /// Preferred track height and minimum nonzero fill width, in logical pixels.
    private static final double DEFAULT_HEIGHT = 4;

    /// Duration of one indeterminate sweep.
    private static final Duration INDETERMINATE_DURATION = Duration.seconds(1);

    /// Duration of a smooth change between known progress values.
    private static final Duration DETERMINATE_DURATION = Duration.seconds(0.2);

    /// Background defining the bounds of the sweep.
    private final StackPane track = new StackPane();

    /// CSS-styled fill, sized directly to avoid a per-frame rounded clip.
    private final Rectangle bar = new Rectangle();

    /// Running or paused animation, if any.
    private @Nullable Animation transition;

    /// Tracks whether the control and its ancestors are visible in a showing window.
    private final TreeShowingProperty treeShowingProperty;

    /// Whether the last update selected a repeating sweep.
    private boolean wasIndeterminate;

    /// Creates the track and fill and observes progress and visibility changes.
    public JFXProgressBarSkin(JFXProgressBar control) {
        super(control);

        treeShowingProperty = new TreeShowingProperty(control);
        registerChangeListener(treeShowingProperty, obs -> updateProgress(false));
        registerChangeListener(control.progressProperty(), obs -> updateProgress(true));

        track.getStyleClass().setAll("track");
        bar.getStyleClass().setAll("bar");
        bar.setArcWidth(DEFAULT_HEIGHT);
        bar.setArcHeight(DEFAULT_HEIGHT);
        // Changes to the fill must not request layout of the control or its list cell.
        bar.setManaged(false);
        getChildren().setAll(track, bar);
        control.requestLayout();
    }

    @Override
    public double computeBaselineOffset(double topInset, double rightInset, double bottomInset, double leftInset) {
        return Node.BASELINE_OFFSET_SAME_AS_HEIGHT;
    }

    @Override
    protected double computePrefWidth(double height, double topInset, double rightInset, double bottomInset, double leftInset) {
        return Math.max(100, leftInset + DEFAULT_HEIGHT + rightInset);
    }

    @Override
    protected double computePrefHeight(double width, double topInset, double rightInset, double bottomInset, double leftInset) {
        return topInset + DEFAULT_HEIGHT + bottomInset;
    }

    @Override
    protected double computeMaxWidth(double height, double topInset, double rightInset, double bottomInset, double leftInset) {
        return getSkinnable().prefWidth(height);
    }

    @Override
    protected double computeMaxHeight(double width, double topInset, double rightInset, double bottomInset, double leftInset) {
        return getSkinnable().prefHeight(width);
    }

    @Override
    protected void layoutChildren(double x, double y, double w, double h) {
        track.resizeRelocate(x, y, w, h);
        bar.relocate(x, y);
        bar.setHeight(h);
        bar.setWidth(0);
        bar.setTranslateX(0);
        clearAnimation();
        updateProgress(false);
    }

    /// Starts or resumes a visible sweep, or sets the fill for known progress.
    private void updateProgress(boolean playProgressAnimation) {
        double progress = Math.min(getSkinnable().getProgress(), 1.0);
        boolean isIndeterminate = progress < 0.0;
        boolean isTreeShowing = treeShowingProperty.get();

        if (isIndeterminate != wasIndeterminate) {
            wasIndeterminate = isIndeterminate;
            clearAnimation();
            bar.setTranslateX(0);
            bar.setWidth(0);
        }

        if (isIndeterminate) { // indeterminate
            if (isTreeShowing) {
                if (transition == null) {
                    transition = createIndeterminateTransition();
                    transition.playFromStart();
                } else {
                    transition.play();
                }
            } else if (transition != null) {
                transition.pause();
            }
        } else { // determinate
            clearAnimation();
            if (isTreeShowing && playProgressAnimation
                    && AnimationUtils.isAnimationEnabled()
                    && getSkinnable().isSmoothProgress()) {
                transition = createDeterminateTransition(progress);
                transition.playFromStart();
            } else {
                bar.setWidth(computeBarWidth(progress));
            }
        }
    }

    /// Creates a sweep whose ends stay inside the current track.
    private Transition createIndeterminateTransition() {
        double fullWidth = track.getWidth();
        double minWidth = 0;
        double maxWidth = fullWidth * 0.4;
        Transition transition = new Transition() {
            {
                setInterpolator(Interpolator.LINEAR);
                setCycleDuration(INDETERMINATE_DURATION);
            }

            @Override
            protected void interpolate(double frac) {
                double currentWidth;

                if (frac <= 0.5) {
                    currentWidth = Interpolator.EASE_IN.interpolate(minWidth, maxWidth, frac / 0.5);
                } else {
                    currentWidth = Interpolator.EASE_OUT.interpolate(maxWidth, minWidth, (frac - 0.5) / 0.5);
                }

                double targetCenter;
                if (frac <= 0.1) {
                    targetCenter = 0.0;
                } else if (frac >= 0.9) {
                    targetCenter = fullWidth;
                } else {
                    targetCenter = ((frac - 0.1) / 0.8) * fullWidth;
                }

                double left = Math.max(0, targetCenter - currentWidth / 2);
                double right = Math.min(fullWidth, targetCenter + currentWidth / 2);
                bar.setWidth(right - left);
                bar.setTranslateX(left);
            }
        };

        transition.setCycleCount(Transition.INDEFINITE);
        return transition;
    }

    /// Interpolates from the displayed width, including when a previous change was interrupted.
    private Timeline createDeterminateTransition(double targetProgress) {
        Timeline timeline = new Timeline(
                new KeyFrame(Duration.ZERO,
                        new KeyValue(bar.widthProperty(), bar.getWidth(), Interpolator.EASE_OUT)),
                new KeyFrame(DETERMINATE_DURATION,
                        new KeyValue(bar.widthProperty(), computeBarWidth(targetProgress), Interpolator.EASE_OUT))
        );
        timeline.setOnFinished(e -> {
            if (transition == timeline) {
                transition = null;
            }
        });
        return timeline;
    }

    /// Stops the current animation, including a sweep paused while hidden.
    private void clearAnimation() {
        if (transition != null) {
            transition.stop();
            transition = null;
        }
    }

    @Override
    public void dispose() {
        super.dispose();
        treeShowingProperty.dispose();
        clearAnimation();
    }

    /// Keeps small positive values visible without extending beyond a narrow track.
    private double computeBarWidth(double progress) {
        assert progress >= 0 && progress <= 1;
        double width = track.getWidth();
        return progress > 0 ? Math.min(width, Math.max(width * progress, DEFAULT_HEIGHT)) : 0;
    }
}
