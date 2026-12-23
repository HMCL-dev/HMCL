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
        if (!(owner instanceof Stage stage) || !stage.isShowing()
                || !isX11GtkBackend(System.getenv("DISPLAY"), System.getenv("WAYLAND_DISPLAY"),
                System.getenv("GDK_BACKEND"), System.getProperty("glass.platform")))
            return "";
        long handle = getWindowHandle(stage, true).orElse(0);
        return handle > 0 && handle <= 0xffff_ffffL ? "x11:" + Long.toHexString(handle) : "";
    }

    /// Returns whether the environment indicates an X11/XWayland GTK Glass backend.
    static boolean isX11GtkBackend(@Nullable String display, @Nullable String waylandDisplay,
                                   @Nullable String gdkBackend, @Nullable String glassPlatform) {
        if (display == null || display.isEmpty())
            return false;
        if (glassPlatform != null && !glassPlatform.isEmpty()
                && !"gtk".equalsIgnoreCase(glassPlatform) && !"linux".equalsIgnoreCase(glassPlatform))
            return false;
        if (gdkBackend == null)
            return true;
        boolean hasWaylandDisplay = waylandDisplay != null && !waylandDisplay.isEmpty();
        boolean sawAnyBackend = false;
        for (String backend : gdkBackend.split(",")) {
            String trimmed = backend.trim();
            if (trimmed.isEmpty())
                continue;
            sawAnyBackend = true;
            if ("x11".equalsIgnoreCase(trimmed) || "*".equals(trimmed))
                return true;
            if ("wayland".equalsIgnoreCase(trimmed) && hasWaylandDisplay)
                return false;
        }
        return !sawAnyBackend;
    }

    /// Returns the current Glass handle, or an empty value if the peer is inaccessible.
    static OptionalLong getWindowHandle(Stage stage) {
        return getWindowHandle(stage, false);
    }

    /// Returns the current Glass handle, optionally restricting results to GTK windows.
    private static OptionalLong getWindowHandle(Stage stage, boolean requireGtkWindow) {
        try {
            Class<?> windowStageClass = Class.forName("com.sun.javafx.tk.quantum.WindowStage");
            Class<?> glassWindowClass = Class.forName("com.sun.glass.ui.Window");
            Class<?> tkStageClass = Class.forName("com.sun.javafx.tk.TKStage");

            @Nullable Object tkStage = MethodHandles.privateLookupIn(Window.class, MethodHandles.lookup())
                    .findVirtual(Window.class, "getPeer", MethodType.methodType(tkStageClass))
                    .invoke(stage);
            if (tkStage == null)
                return OptionalLong.empty();

            MethodHandles.Lookup windowStageLookup = MethodHandles.privateLookupIn(windowStageClass, MethodHandles.lookup());
            MethodHandle getPlatformWindow = windowStageLookup.findVirtual(windowStageClass, "getPlatformWindow", MethodType.methodType(glassWindowClass));
            @Nullable Object platformWindow = getPlatformWindow.invoke(tkStage);
            if (platformWindow == null)
                return OptionalLong.empty();
            if (requireGtkWindow && !"com.sun.glass.ui.gtk.GtkWindow".equals(platformWindow.getClass().getName()))
                return OptionalLong.empty();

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
