// SPDX-FileCopyrightText: Copyright (C) 2025 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.animation;

import javafx.animation.KeyFrame;
import javafx.animation.KeyValue;
import javafx.animation.Timeline;
import javafx.scene.Node;
import javafx.scene.transform.Scale;
import javafx.util.Duration;
import org.jackhuang.hmcl.util.platform.OperatingSystem;
import org.jackhuang.hmcl.util.platform.SystemInfo;

import static org.jackhuang.hmcl.setting.SettingsManager.settings;

/**
 * @author Glavo
 */
public final class AnimationUtils {

    private static final double VERTICAL_POPUP_SCALE = 0.84;

    private AnimationUtils() {
    }

    /**
     * Trigger initialization of this class.
     * Should be called after settings have been loaded.
     */
    public static void init() {
    }

    private static final boolean ENABLED = !settings().isAnimationDisabled();

    /// Enables window animations except on Unix-like desktops other than macOS.
    private static final boolean PLAY_WINDOW_ANIMATION = ENABLED
            && (SystemInfo.CURRENT_OS == OperatingSystem.MACOS || !SystemInfo.CURRENT_OS.isUnixLike());

    public static boolean isAnimationEnabled() {
        return ENABLED;
    }

    public static boolean playWindowAnimation() {
        return PLAY_WINDOW_ANIMATION;
    }

    public static Timeline popupOpening(Node content, Scale scale, boolean expandHorizontally) {
        double startX = expandHorizontally ? 0 : 1;
        double startY = expandHorizontally ? 0 : VERTICAL_POPUP_SCALE;
        Timeline timeline = new Timeline(
                popupFrame(Duration.ZERO, content, scale, 0, startX, startY),
                popupFrame(expandHorizontally ? Motion.MEDIUM2 : Motion.SHORT4, content, scale, 1, 1, 1));
        if (expandHorizontally) {
            timeline.getKeyFrames().add(new KeyFrame(Motion.SHORT4,
                    new KeyValue(content.opacityProperty(), 0, Motion.EASE),
                    new KeyValue(scale.xProperty(), 1, Motion.EASE)));
        }
        return timeline;
    }

    public static Timeline popupClosing(Node content, Scale scale, boolean expandHorizontally) {
        double endX = expandHorizontally ? 0 : 1;
        double endY = expandHorizontally ? 0.01 : VERTICAL_POPUP_SCALE;
        return new Timeline(
                popupFrame(Duration.ZERO, content, scale, content.getOpacity(), scale.getX(), scale.getY()),
                popupFrame(Motion.SHORT4, content, scale, 0, endX, endY));
    }

    private static KeyFrame popupFrame(Duration time, Node content, Scale scale, double opacity, double scaleX, double scaleY) {
        return new KeyFrame(time,
                new KeyValue(content.opacityProperty(), opacity, Motion.EASE),
                new KeyValue(scale.xProperty(), scaleX, Motion.EASE),
                new KeyValue(scale.yProperty(), scaleY, Motion.EASE));
    }

    public static void reset(Node node, boolean opaque) {
        node.setTranslateX(0);
        node.setTranslateY(0);
        node.setScaleX(1);
        node.setScaleY(1);
        node.setOpacity(opaque ? 1 : 0);
    }
}
