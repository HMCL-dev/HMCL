// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui;

import javafx.stage.FileChooser;
import org.jackhuang.hmcl.util.platform.linux.portal.XdgPortalFileChooser.Filter;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/// Covers toolkit-independent chooser helper behavior.
@NotNullByDefault
final class FileChooserUtilsTest {
    /// Selects the first matching filter and clears the selection when no filter matches.
    @Test
    void applySelectedFilter() {
        FileChooser chooser = new FileChooser();
        FileChooser.ExtensionFilter first = new FileChooser.ExtensionFilter("Text", "*.txt", "*.md");
        FileChooser.ExtensionFilter duplicate = new FileChooser.ExtensionFilter("Text", "*.txt", "*.md");
        FileChooser.ExtensionFilter images = new FileChooser.ExtensionFilter("Images", "*.png");
        chooser.getExtensionFilters().setAll(first, duplicate, images);
        chooser.setSelectedExtensionFilter(images);

        FileChooserUtils.applySelectedFilter(chooser, new Filter("Text", List.of("*.txt", "*.md")));
        assertSame(first, chooser.getSelectedExtensionFilter());

        chooser.getExtensionFilters().setAll(images);
        FileChooserUtils.applySelectedFilter(chooser, new Filter("Text", List.of("*.txt", "*.md")));
        assertNull(chooser.getSelectedExtensionFilter());
    }

    /// Returns null when unwrapping an absent owner window.
    @Test
    void resolveOwnerNull() {
        assertNull(FileChooserUtils.resolveOwner(null));
    }

    /// Returns an empty list when collecting the owner chain of an absent window.
    @Test
    void collectOwnerChainNull() {
        assertEquals(List.of(), FileChooserUtils.collectOwnerChain(null));
    }

    /// Selects X11/XWayland GTK Glass only when DISPLAY is set and the environment allows X11.
    @Test
    void isX11GtkBackend() {
        assertFalse(NativeWindowUtils.isX11GtkBackend(null, null, null, null));
        assertFalse(NativeWindowUtils.isX11GtkBackend("", null, null, null));
        assertFalse(NativeWindowUtils.isX11GtkBackend(":0", null, null, "wayland"));
        assertFalse(NativeWindowUtils.isX11GtkBackend(":0", null, null, "Monocle"));
        assertTrue(NativeWindowUtils.isX11GtkBackend(":0", null, null, null));
        assertTrue(NativeWindowUtils.isX11GtkBackend(":0", null, null, "gtk"));
        assertTrue(NativeWindowUtils.isX11GtkBackend(":0", null, null, "linux"));
        assertTrue(NativeWindowUtils.isX11GtkBackend(":0", "wayland-0", null, "gtk"));
        assertFalse(NativeWindowUtils.isX11GtkBackend(":0", "wayland-0", "wayland", "gtk"));
        assertFalse(NativeWindowUtils.isX11GtkBackend(":0", "wayland-0", "wayland,x11", "gtk"));
        assertFalse(NativeWindowUtils.isX11GtkBackend(":0", "wayland-0", " , WAYLAND , x11", "gtk"));
        assertTrue(NativeWindowUtils.isX11GtkBackend(":0", null, "wayland,x11", "gtk"));
        assertFalse(NativeWindowUtils.isX11GtkBackend(":0", null, "wayland", "gtk"));
        assertFalse(NativeWindowUtils.isX11GtkBackend(":0", "wayland-0", "wayland,*", "gtk"));
        assertTrue(NativeWindowUtils.isX11GtkBackend(":0", null, "wayland,*", "gtk"));
        assertTrue(NativeWindowUtils.isX11GtkBackend(":0", "wayland-0", "x11,wayland", "gtk"));
        assertTrue(NativeWindowUtils.isX11GtkBackend(":0", "wayland-0", " , ", "gtk"));
    }
}
