package com.jfoenix.controls;

import javafx.animation.*;
import javafx.beans.property.ReadOnlyBooleanProperty;
import javafx.geometry.Bounds;
import javafx.geometry.Rectangle2D;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.scene.control.Skin;
import javafx.scene.control.Tooltip;
import javafx.scene.control.skin.TooltipSkin;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseEvent;
import javafx.scene.text.Text;
import javafx.stage.Window;
import javafx.stage.WindowEvent;
import javafx.util.Duration;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.animation.AnimationUtils;
import org.jackhuang.hmcl.ui.animation.Motion;
import org.jackhuang.hmcl.util.MathUtils;

import java.lang.ref.WeakReference;

public class JFXTooltip extends Tooltip {
    private static final String TOOLTIP_KEY = "javafx.scene.control.Tooltip";
    private static final double ANCHOR_GAP = 4;
    private static final double HIDDEN_SCALE = 0.8;

    private final Timeline animation = new Timeline();
    private final PauseTransition timeout = new PauseTransition();
    private WeakReference<Node> anchor = new WeakReference<>(null);
    private boolean hiding;

    public JFXTooltip() {
        this("");
    }

    public JFXTooltip(String text) {
        super(text);
        setWrapText(true);
        setMaxWidth(200);
        setShowDelay(Motion.LONG2);
        setShowDuration(Duration.seconds(5));
        setHideDelay(Duration.ZERO);
        setHideOnEscape(true);
        timeout.setOnFinished(event -> hide());
        animation.setOnFinished(event -> {
            if (hiding)
                super.hide();
        });
        addEventHandler(WindowEvent.WINDOW_HIDDEN, event -> {
            animation.stop();
            timeout.stop();
            hiding = false;
        });
    }

    public static void install(Node node, Tooltip tooltip) {
        var properties = node.getProperties();
        Object previous = properties.get(TOOLTIP_KEY);
        if (previous != tooltip) {
            if (previous instanceof Tooltip oldTooltip)
                Tooltip.uninstall(node, oldTooltip);
            if (tooltip != null)
                Tooltip.install(node, tooltip);
        }
        if (tooltip instanceof JFXTooltip materialTooltip) {
            materialTooltip.setAnchor(node);
            if (properties.putIfAbsent(JFXTooltip.class, Boolean.TRUE) == null)
                installInteractionHandlers(node);
        }
    }

    private static void installInteractionHandlers(Node node) {
        ReadOnlyBooleanProperty focusVisible = FXUtils.focusVisibleProperty(node);
        var focus = focusVisible != null ? focusVisible : node.focusedProperty();
        focus.addListener((observable, oldValue, newValue) -> updateFocus(node, newValue));
        node.addEventFilter(MouseEvent.MOUSE_ENTERED, event -> {
            JFXTooltip installed = installedTooltip(node);
            if (installed != null)
                installed.setAnchor(node);
        });
        node.addEventFilter(MouseEvent.MOUSE_PRESSED, event -> {
            JFXTooltip installed = installedTooltip(node);
            if (installed != null)
                installed.hide();
        });
        node.addEventFilter(KeyEvent.KEY_PRESSED, event -> {
            if (event.getCode() != KeyCode.ESCAPE)
                return;
            JFXTooltip installed = installedTooltip(node);
            if (installed != null && installed.isShowing()) {
                installed.hide();
                event.consume();
            }
        });
    }

    private static void updateFocus(Node node, boolean focused) {
        JFXTooltip tooltip = installedTooltip(node);
        if (tooltip == null)
            return;

        Scene scene = node.getScene();
        Window window = scene == null ? null : scene.getWindow();
        String text = tooltip.getText();
        if (focused && !node.isDisabled() && !node.isPressed() && window != null && window.isFocused()
                && text != null && !text.isBlank()) {
            tooltip.setAnchor(node);
            tooltip.show(window, 0, 0);
        } else {
            tooltip.hide();
        }
    }

    private static JFXTooltip installedTooltip(Node node) {
        return node.getProperties().get(TOOLTIP_KEY) instanceof JFXTooltip tooltip ? tooltip : null;
    }

    private void setAnchor(Node node) {
        if (anchor.get() != node)
            anchor = new WeakReference<>(node);
    }

    @Override
    protected Skin<?> createDefaultSkin() {
        var skin = new TooltipSkin(this);
        var label = (Label) skin.getNode();
        var text = new Text("Ag");
        Runnable updateLineSpacing = () -> {
            text.setFont(label.getFont());
            label.setLineSpacing(Math.max(0, 16 - text.getLayoutBounds().getHeight()));
        };
        label.fontProperty().addListener(observable -> updateLineSpacing.run());
        updateLineSpacing.run();
        return skin;
    }

    @Override
    public void show(Window owner, double x, double y) {
        boolean wasShowing = isShowing();
        hiding = false;
        super.show(owner, x, y);
        if (!isShowing())
            return;
        var root = getScene().getRoot();
        root.applyCss();
        root.layout();
        positionAtAnchor();
        timeout.stop();
        Duration duration = getShowDuration();
        if (duration != null && !duration.isIndefinite() && duration.greaterThan(Duration.ZERO)) {
            timeout.setDuration(duration);
            timeout.playFromStart();
        }
        boolean animated = canAnimate();
        if (!wasShowing && animated)
            setAppearance(root, 0, HIDDEN_SCALE);
        animate(root, true, animated);
    }

    private void positionAtAnchor() {
        Node node = anchor.get();
        Bounds bounds = node == null ? null : node.localToScreen(node.getBoundsInLocal());
        if (bounds == null)
            return;
        Rectangle2D screen = FXUtils.getScreenForBounds(bounds).getVisualBounds();
        double x = bounds.getMinX() + (bounds.getWidth() - getWidth()) / 2;
        double y = bounds.getMaxY() + ANCHOR_GAP;
        if (y + getHeight() > screen.getMaxY())
            y = bounds.getMinY() - getHeight() - ANCHOR_GAP;
        setX(MathUtils.clamp(x, screen.getMinX(), Math.max(screen.getMinX(), screen.getMaxX() - getWidth())));
        setY(MathUtils.clamp(y, screen.getMinY(), Math.max(screen.getMinY(), screen.getMaxY() - getHeight())));
    }

    @Override
    public void hide() {
        if (isShowing() && !hiding) {
            hiding = true;
            timeout.stop();
            animate(getScene().getRoot(), false, canAnimate());
        }
    }

    private boolean canAnimate() {
        Window owner = getOwnerWindow();
        return AnimationUtils.isAnimationEnabled() && owner != null && owner.isShowing();
    }

    private void animate(Node root, boolean visible, boolean animated) {
        animation.stop();
        double opacity = visible ? 1 : 0;
        double scale = visible ? 1 : HIDDEN_SCALE;
        if (!animated) {
            setAppearance(root, opacity, scale);
            if (!visible)
                super.hide();
            return;
        }
        Interpolator interpolator = visible ? Motion.STANDARD_DECELERATE : Motion.STANDARD_ACCELERATE;
        animation.getKeyFrames().setAll(new KeyFrame(visible ? Motion.SHORT3 : Motion.SHORT2,
                new KeyValue(root.opacityProperty(), opacity, interpolator),
                new KeyValue(root.scaleXProperty(), scale, interpolator),
                new KeyValue(root.scaleYProperty(), scale, interpolator)));
        animation.playFromStart();
    }

    private static void setAppearance(Node root, double opacity, double scale) {
        root.setOpacity(opacity);
        root.setScaleX(scale);
        root.setScaleY(scale);
    }
}
