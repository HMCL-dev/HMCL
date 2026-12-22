// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui;

import javafx.stage.Stage;
import javafx.stage.Window;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.OptionalLong;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Accesses native window identifiers on the JavaFX application thread.
@NotNullByDefault
final class NativeWindowUtils {
    /// Prevents instantiation.
    private NativeWindowUtils() {
    }

    /// Returns the portal parent identifier for a visible X11 or XWayland stage,
    /// or an empty string if no X11 handle is available.
    static String portalParent(@Nullable Window owner) {
        // A Wayland desktop may still run Glass on XWayland.
        if (!(owner instanceof Stage stage) || !stage.isShowing() || System.getenv("DISPLAY") == null
                || "wayland".equalsIgnoreCase(System.getenv("GDK_BACKEND"))
                || "wayland".equalsIgnoreCase(System.getProperty("glass.platform")))
            return "";
        long handle = getWindowHandle(stage).orElse(0);
        return handle > 0 && handle <= 0xffff_ffffL ? "x11:" + Long.toHexString(handle) : "";
    }

    /// Returns the current Glass handle, or an empty value if the peer is inaccessible.
    static OptionalLong getWindowHandle(Stage stage) {
        try {
            Class<?> windowStageClass = Class.forName("com.sun.javafx.tk.quantum.WindowStage");
            Class<?> glassWindowClass = Class.forName("com.sun.glass.ui.Window");
            Class<?> tkStageClass = Class.forName("com.sun.javafx.tk.TKStage");

            @Nullable Object tkStage = MethodHandles.privateLookupIn(Window.class, MethodHandles.lookup())
                    .findVirtual(Window.class, "getPeer", MethodType.methodType(tkStageClass))
                    .invoke(stage);

            MethodHandles.Lookup windowStageLookup = MethodHandles.privateLookupIn(windowStageClass, MethodHandles.lookup());
            MethodHandle getPlatformWindow = windowStageLookup.findVirtual(windowStageClass, "getPlatformWindow", MethodType.methodType(glassWindowClass));
            @Nullable Object platformWindow = getPlatformWindow.invoke(tkStage);

            long handle = (long) MethodHandles.privateLookupIn(glassWindowClass, MethodHandles.lookup())
                    .findVirtual(glassWindowClass, "getNativeWindow", MethodType.methodType(long.class))
                    .invoke(platformWindow);

            return OptionalLong.of(handle);
        } catch (Throwable ex) {
            LOG.warning("Failed to get window handle", ex);
            return OptionalLong.empty();
        }
    }
}
