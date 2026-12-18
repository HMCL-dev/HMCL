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

package com.jfoenix.skins;

import com.jfoenix.controls.JFXPopup;
import com.jfoenix.controls.JFXPopup.PopupHPosition;
import com.jfoenix.controls.JFXPopup.PopupVPosition;
import com.jfoenix.effects.JFXDepthManager;
import com.sun.javafx.event.RedirectedEvent;
import javafx.animation.*;
import javafx.animation.Animation.Status;
import javafx.event.EventDispatcher;
import javafx.scene.Node;
import javafx.scene.control.Skin;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.transform.Scale;
import javafx.util.Duration;
import org.jackhuang.hmcl.ui.animation.AnimationUtils;
import org.jackhuang.hmcl.ui.animation.Motion;

/// # Material Design Popup Skin
/// TODO: REWORK
///
/// @author Shadi Shaheen
/// @version 2.0
/// @since 2017-03-01
public class JFXPopupSkin implements Skin<JFXPopup> {

    protected JFXPopup control;
    protected StackPane container = new StackPane();
    protected Region popupContent;
    protected Node root;

    private Animation animation;
    private Animation closeAnimation;
    private final EventDispatcher eventDispatcher;

    protected Scale scale;

    public JFXPopupSkin(JFXPopup control) {
        this.control = control;
        eventDispatcher = control.getEventDispatcher();
        if (eventDispatcher != null) {
            control.setEventDispatcher((event, tail) -> {
                if (container.isMouseTransparent()
                        && (event instanceof KeyEvent
                        || event instanceof RedirectedEvent redirected && redirected.getOriginalEvent() instanceof KeyEvent)) {
                    // Leave redirected keys unconsumed so the owner window can handle them.
                    return event;
                }
                return eventDispatcher.dispatchEvent(event, tail);
            });
        }
        // set scale y to 0.01 instead of 0 to allow layout of the content,
        // otherwise it will cause exception in traverse engine, when focusing the 1st node
        scale = new Scale(1.0, 0.01, 0, 0);
        popupContent = control.getPopupContent();
        container.getStyleClass().add("jfx-popup-container");
        container.getChildren().add(popupContent);
        container.getTransforms().add(scale);
        container.setOpacity(0);
        root = JFXDepthManager.createMaterialNode(container, 4);
        animation = AnimationUtils.isAnimationEnabled() ? getAnimation() : null;
    }

    public void reset(PopupVPosition vAlign, PopupHPosition hAlign, double offsetX, double offsetY) {
        // postion the popup according to its animation
        scale.setPivotX(hAlign == PopupHPosition.RIGHT ? container.getWidth() : 0);
        scale.setPivotY(vAlign == PopupVPosition.BOTTOM ? container.getHeight() : 0);
        control.setX(control.getX() + (hAlign == PopupHPosition.RIGHT ? -container.getWidth() + offsetX : offsetX));
        control.setY(control.getY() + (vAlign == PopupVPosition.BOTTOM ? -container.getHeight() + offsetY : offsetY));
    }

    /// Positions the popup node inside an in-scene overlay container and configures the scale pivot.
    public void resetOverlay(Region ownerRoot, PopupVPosition vAlign, PopupHPosition hAlign,
                             double anchorX, double anchorY, double offsetX, double offsetY) {
        double width = container.getWidth();
        double height = container.getHeight();
        scale.setPivotX(hAlign == PopupHPosition.RIGHT ? width : 0);
        scale.setPivotY(vAlign == PopupVPosition.BOTTOM ? height : 0);
        double x = anchorX + (hAlign == PopupHPosition.RIGHT ? -width + offsetX : offsetX);
        double y = anchorY + (vAlign == PopupVPosition.BOTTOM ? -height + offsetY : offsetY);
        double maxX = Math.max(0, ownerRoot.getWidth() - width);
        double maxY = Math.max(0, ownerRoot.getHeight() - height);
        root.setLayoutX(Math.max(0, Math.min(x, maxX)));
        root.setLayoutY(Math.max(0, Math.min(y, maxY)));
    }

    /// Plays the opening animation if enabled, or shows the popup immediately.
    public final void animate() {
        if (!control.isPopupShowing()) {
            return;
        }
        container.setMouseTransparent(false);
        if (animation != null) {
            if (animation.getStatus() == Status.STOPPED) {
                container.setOpacity(1);
                animation.playFromStart();
            }
        } else {
            container.setOpacity(1);
            popupContent.setOpacity(1);
            scale.setX(1.0);
            scale.setY(1.0);
        }
    }

    public final void animateClose(Runnable onFinished) {
        if (closeAnimation != null) {
            return;
        }

        container.setMouseTransparent(true);
        if (animation != null) {
            animation.stop();
        }

        if (!AnimationUtils.isAnimationEnabled()) {
            onFinished.run();
            init();
            return;
        }

        Interpolator interpolator = Motion.EASE;
        closeAnimation = new Timeline(
                new KeyFrame(Duration.ZERO,
                        new KeyValue(popupContent.opacityProperty(), popupContent.getOpacity(), interpolator),
                        new KeyValue(scale.xProperty(), scale.getX(), interpolator),
                        new KeyValue(scale.yProperty(), scale.getY(), interpolator)),
                new KeyFrame(Motion.SHORT4,
                        new KeyValue(popupContent.opacityProperty(), 0, interpolator),
                        new KeyValue(scale.xProperty(), 0, interpolator),
                        new KeyValue(scale.yProperty(), 0.01, interpolator)));
        closeAnimation.setOnFinished(event -> {
            closeAnimation = null;
            onFinished.run();
            init();
        });
        closeAnimation.play();
    }

    public final boolean cancelCloseAnimation() {
        if (closeAnimation == null) {
            return false;
        }

        closeAnimation.stop();
        closeAnimation = null;
        container.setMouseTransparent(false);
        return true;
    }

    @Override
    public JFXPopup getSkinnable() {
        return control;
    }

    @Override
    public Node getNode() {
        return root;
    }

    /// Stops animations, restores the popup dispatcher and releases the skin nodes.
    @Override
    public void dispose() {
        control.setEventDispatcher(eventDispatcher);
        if (animation != null) {
            animation.stop();
            animation = null;
        }
        if (closeAnimation != null) {
            closeAnimation.stop();
            closeAnimation = null;
        }
        container = null;
        control = null;
        popupContent = null;
        root = null;
    }

    protected Animation getAnimation() {
        Interpolator interpolator = Motion.EASE;
        return new Timeline(
                new KeyFrame(
                        Duration.ZERO,
                        new KeyValue(popupContent.opacityProperty(), 0, interpolator),
                        new KeyValue(scale.xProperty(), 0, interpolator),
                        new KeyValue(scale.yProperty(), 0, interpolator)
                ),
                new KeyFrame(Motion.SHORT4,
                        new KeyValue(popupContent.opacityProperty(), 0, interpolator),
                        new KeyValue(scale.xProperty(), 1, interpolator)
                ),
                new KeyFrame(Motion.MEDIUM2,
                        new KeyValue(popupContent.opacityProperty(), 1, interpolator),
                        new KeyValue(scale.yProperty(), 1, interpolator)
                )
        );
    }

    public void init() {
        if (animation != null)
            animation.stop();
        if (closeAnimation != null) {
            closeAnimation.stop();
            closeAnimation = null;
        }
        container.setMouseTransparent(false);
        container.setOpacity(0);
        scale.setX(1.0);
        scale.setY(0.01);
    }
}
