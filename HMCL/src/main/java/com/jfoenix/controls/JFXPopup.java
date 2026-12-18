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

package com.jfoenix.controls;

import com.jfoenix.skins.JFXPopupSkin;
import javafx.application.Platform;
import javafx.beans.DefaultProperty;
import javafx.beans.property.ObjectProperty;
import javafx.beans.property.ReadOnlyBooleanProperty;
import javafx.beans.property.ReadOnlyBooleanWrapper;
import javafx.beans.property.SimpleObjectProperty;
import javafx.beans.value.ChangeListener;
import javafx.event.EventHandler;
import javafx.geometry.NodeOrientation;
import javafx.geometry.Point2D;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.PopupControl;
import javafx.scene.control.Skin;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.Pane;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.stage.Window;
import javafx.stage.WindowEvent;
import org.jetbrains.annotations.Nullable;

/// JFXPopup is the material design implementation of a popup.
///
/// @author Shadi Shaheen
/// @version 2.0
/// @since 2017-03-01
@DefaultProperty(value = "popupContent")
public class JFXPopup extends PopupControl {

    public enum PopupHPosition {
        RIGHT,
        LEFT;

        public PopupHPosition getOpposite() {
            return (this == RIGHT) ? LEFT : RIGHT;
        }
    }

    public enum PopupVPosition {
        TOP, BOTTOM
    }

    /// Creates empty popup.
    public JFXPopup() {
        this(null);
    }

    /// creates popup with a specified container and content
    ///
    /// @param content the node that will be shown in the popup
    public JFXPopup(Region content) {
        setPopupContent(content);
        initialize();
    }

    private final ReadOnlyBooleanWrapper popupShowing = new ReadOnlyBooleanWrapper(this, "popupShowing", false);
    private boolean overlayShowing;
    private @Nullable StackPane overlayOwnerRoot;
    private @Nullable Scene overlayOwnerScene;
    private @Nullable Window overlayOwnerWindow;
    private @Nullable Pane overlayPane;
    private @Nullable EventHandler<MouseEvent> overlayMouseFilter;
    private @Nullable EventHandler<KeyEvent> overlayKeyFilter;
    private @Nullable ChangeListener<Boolean> overlayFocusListener;

    private void initialize() {
        this.setAutoFix(false);
        this.setAutoHide(true);
        this.setHideOnEscape(true);
        this.setConsumeAutoHidingEvents(false);
        this.getStyleClass().add(DEFAULT_STYLE_CLASS);
        this.showingProperty().addListener((observable, oldValue, newValue) -> updatePopupShowing());
        this.popupContent.addListener((observable, oldValue, newValue) -> {
            if (oldValue != null) {
                oldValue.getProperties().remove(JFXPopup.class, this);
            }
            if (newValue != null) {
                newValue.getProperties().put(JFXPopup.class, this);
            }
        });
        Region initialContent = getPopupContent();
        if (initialContent != null) {
            initialContent.getProperties().put(JFXPopup.class, this);
        }
    }

    private void updatePopupShowing() {
        popupShowing.set(overlayShowing || super.isShowing());
    }

    /// Returns whether this popup is currently showing, either as an in-scene overlay or a native popup window.
    public boolean isPopupShowing() {
        return popupShowing.get();
    }

    /// Property representing whether this popup is currently showing, either as an in-scene overlay or a native popup window.
    public ReadOnlyBooleanProperty popupShowingProperty() {
        return popupShowing.getReadOnlyProperty();
    }

    /// Resolves the owning [JFXPopup] for a node inside the popup content, whether hosted in an overlay or a native window.
    public static @Nullable JFXPopup fromNode(@Nullable Node node) {
        Node current = node;
        while (current != null) {
            if (current.getProperties().get(JFXPopup.class) instanceof JFXPopup popup) {
                return popup;
            }
            current = current.getParent();
        }
        if (node != null && node.getScene() != null && node.getScene().getWindow() instanceof JFXPopup popup) {
            return popup;
        }
        return null;
    }

    @Override
    protected Skin<?> createDefaultSkin() {
        return new JFXPopupSkin(this);
    }

    /***************************************************************************
     *                                                                         *
     * Setters / Getters                                                       *
     *                                                                         *
     **************************************************************************/

    private final ObjectProperty<Region> popupContent = new SimpleObjectProperty<>(new Pane());

    public final ObjectProperty<Region> popupContentProperty() {
        return this.popupContent;
    }

    public final Region getPopupContent() {
        return this.popupContentProperty().get();
    }

    public final void setPopupContent(final Region popupContent) {
        this.popupContentProperty().set(popupContent);
    }

    /***************************************************************************
     *                                                                         *
     * Public API                                                              *
     *                                                                         *
     **************************************************************************/

    /// show the popup using the default position
    public void show(Node node) {
        this.show(node, PopupVPosition.TOP, PopupHPosition.LEFT, 0, 0);
    }

    /// show the popup according to the specified position
    ///
    /// @param vAlign can be TOP/BOTTOM
    /// @param hAlign can be LEFT/RIGHT
    public void show(Node node, PopupVPosition vAlign, PopupHPosition hAlign) {
        this.show(node, vAlign, hAlign, 0, 0);
    }

    /// show the popup according to the specified position with a certain offset
    ///
    /// @param vAlign      can be TOP/BOTTOM
    /// @param hAlign      can be LEFT/RIGHT
    /// @param initOffsetX on the x-axis
    /// @param initOffsetY on the y-axis
    public void show(Node node, PopupVPosition vAlign, PopupHPosition hAlign, double initOffsetX, double initOffsetY) {
        show(node, vAlign, hAlign, initOffsetX, initOffsetY, false);
    }

    public void show(Node node, PopupVPosition vAlign, PopupHPosition hAlign, double initOffsetX, double initOffsetY, boolean attachToNode) {
        boolean relocate = cancelCloseAnimation();
        if (!isPopupShowing() || relocate) {
            Scene scene = node.getScene();
            if (scene == null || scene.getWindow() == null) {
                throw new IllegalStateException("Can not show popup. The node must be attached to a scene/window.");
            }
            Window parent = scene.getWindow();
            final Point2D origin = node.localToScene(0, 0);

            boolean isRTL = node.getEffectiveNodeOrientation() == NodeOrientation.RIGHT_TO_LEFT;
            PopupHPosition effectiveHAlign = isRTL ? hAlign.getOpposite() : hAlign;
            double effectiveOffsetX = isRTL ? -initOffsetX : initOffsetX;

            if (scene.getRoot() instanceof StackPane ownerRoot && (!relocate || overlayShowing)) {
                showInOverlay(node, scene, parent, ownerRoot, origin, vAlign, hAlign, effectiveHAlign, effectiveOffsetX, initOffsetY, relocate);
                return;
            }

            double anchorX = parent.getX() + scene.getX() + origin.getX() + (hAlign == PopupHPosition.RIGHT ? ((Region) node).getWidth() : 0);
            double anchorY = parent.getY() + origin.getY() + scene.getY() + (vAlign == PopupVPosition.BOTTOM ? ((Region) node).getHeight() : 0);

            if (relocate) {
                // Reopening skips the normal show layout; alignment needs the updated content size.
                getScene().getRoot().applyCss();
                getScene().getRoot().layout();
                setAnchorX(anchorX);
                setAnchorY(anchorY);
            } else if (attachToNode) {
                this.show(node, anchorX, anchorY);
            } else {
                this.show(parent, anchorX, anchorY);
            }

            ((JFXPopupSkin) getSkin()).reset(vAlign, effectiveHAlign, effectiveOffsetX, initOffsetY);
            Platform.runLater(() -> ((JFXPopupSkin) getSkin()).animate());
        }
    }

    private void showInOverlay(Node node, Scene scene, Window parent, StackPane ownerRoot, Point2D originInScene,
                               PopupVPosition vAlign, PopupHPosition hAlign, PopupHPosition effectiveHAlign,
                               double effectiveOffsetX, double initOffsetY, boolean relocate) {
        if (getSkin() == null) {
            setSkin(createDefaultSkin());
        }
        JFXPopupSkin skin = (JFXPopupSkin) getSkin();
        Node skinNode = skin.getNode();

        if (!relocate) {
            Pane host = new Pane();
            host.setPickOnBounds(false);
            host.getChildren().setAll(skinNode);
            ownerRoot.getChildren().add(host);

            overlayPane = host;
            overlayOwnerRoot = ownerRoot;
            overlayOwnerScene = scene;
            overlayOwnerWindow = parent;

            overlayMouseFilter = event -> {
                if (isAutoHide() && event.getTarget() instanceof Node target && !isDescendantOf(target, skinNode)) {
                    hide();
                }
            };
            overlayKeyFilter = event -> {
                if (isHideOnEscape() && event.getCode() == KeyCode.ESCAPE) {
                    hide();
                    event.consume();
                }
            };
            overlayFocusListener = (observable, oldValue, focused) -> {
                if (isAutoHide() && !focused) {
                    hide();
                }
            };

            scene.addEventFilter(MouseEvent.MOUSE_PRESSED, overlayMouseFilter);
            scene.addEventFilter(KeyEvent.KEY_PRESSED, overlayKeyFilter);
            parent.focusedProperty().addListener(overlayFocusListener);

            overlayShowing = true;
            updatePopupShowing();
        }

        if (overlayPane != null) {
            overlayPane.applyCss();
            overlayPane.layout();
        }

        Point2D originInRoot = ownerRoot.sceneToLocal(originInScene);
        double anchorX = originInRoot.getX() + (hAlign == PopupHPosition.RIGHT ? ((Region) node).getWidth() : 0);
        double anchorY = originInRoot.getY() + (vAlign == PopupVPosition.BOTTOM ? ((Region) node).getHeight() : 0);

        skin.resetOverlay(ownerRoot, vAlign, effectiveHAlign, anchorX, anchorY, effectiveOffsetX, initOffsetY);
        Platform.runLater(skin::animate);
    }

    private static boolean isDescendantOf(Node node, Node ancestor) {
        Node current = node;
        while (current != null) {
            if (current == ancestor) {
                return true;
            }
            current = current.getParent();
        }
        return false;
    }

    public void show(Window window, double x, double y, PopupVPosition vAlign, PopupHPosition hAlign, double initOffsetX, double initOffsetY) {
        boolean relocate = cancelCloseAnimation();
        if (!isPopupShowing() || relocate) {
            if (window == null) {
                throw new IllegalStateException("Can not show popup. The node must be attached to a scene/window.");
            }
            Window parent = window;
            final double anchorX = parent.getX() + x + initOffsetX;
            final double anchorY = parent.getY() + y + initOffsetY;
            this.show(parent, anchorX, anchorY);
            ((JFXPopupSkin) getSkin()).reset(vAlign, hAlign, initOffsetX, initOffsetY);
            Platform.runLater(() -> ((JFXPopupSkin) getSkin()).animate());
        }
    }

    public boolean cancelCloseAnimation() {
        return isPopupShowing() && getSkin() instanceof JFXPopupSkin skin && skin.cancelCloseAnimation();
    }

    @Override
    public void hide() {
        if (!(getSkin() instanceof JFXPopupSkin skin)) {
            if (overlayShowing) {
                hideImmediately();
            } else {
                super.hide();
            }
            return;
        }

        if (isPopupShowing()) {
            skin.animateClose(this::hideImmediately);
        } else {
            skin.init();
        }
    }

    private void hideImmediately() {
        if (overlayShowing) {
            cleanupOverlay();
            EventHandler<WindowEvent> onHidden = getOnHidden();
            if (onHidden != null) {
                onHidden.handle(new WindowEvent(this, WindowEvent.WINDOW_HIDDEN));
            }
        } else {
            super.hide();
        }
    }

    private void cleanupOverlay() {
        if (overlayOwnerScene != null) {
            if (overlayMouseFilter != null) {
                overlayOwnerScene.removeEventFilter(MouseEvent.MOUSE_PRESSED, overlayMouseFilter);
            }
            if (overlayKeyFilter != null) {
                overlayOwnerScene.removeEventFilter(KeyEvent.KEY_PRESSED, overlayKeyFilter);
            }
        }
        if (overlayOwnerWindow != null && overlayFocusListener != null) {
            overlayOwnerWindow.focusedProperty().removeListener(overlayFocusListener);
        }
        if (overlayOwnerRoot != null && overlayPane != null) {
            overlayOwnerRoot.getChildren().remove(overlayPane);
        }
        overlayMouseFilter = null;
        overlayKeyFilter = null;
        overlayFocusListener = null;
        overlayPane = null;
        overlayOwnerRoot = null;
        overlayOwnerScene = null;
        overlayOwnerWindow = null;
        overlayShowing = false;
        updatePopupShowing();
    }

    /***************************************************************************
     *                                                                         *
     * Stylesheet Handling                                                     *
     *                                                                         *
     **************************************************************************/

    /// Initialize the style class to 'jfx-popup'.
    ///
    /// This is the selector class from which CSS can be used to style
    /// this control.
    private static final String DEFAULT_STYLE_CLASS = "jfx-popup";
}
