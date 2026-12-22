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

    /// Treats missing DISPLAY, Wayland glass platform, or leading Wayland GDK backend as non-X11.
    @Test
    void isWaylandBackend() {
        assertTrue(NativeWindowUtils.isWaylandBackend(null, null, null));
        assertTrue(NativeWindowUtils.isWaylandBackend("", null, null));
        assertTrue(NativeWindowUtils.isWaylandBackend(":0", null, "wayland"));
        assertTrue(NativeWindowUtils.isWaylandBackend(":0", "wayland", "gtk"));
        assertTrue(NativeWindowUtils.isWaylandBackend(":0", "wayland,x11", "gtk"));
        assertTrue(NativeWindowUtils.isWaylandBackend(":0", " , WAYLAND , x11", "gtk"));
        assertFalse(NativeWindowUtils.isWaylandBackend(":0", "x11,wayland", "gtk"));
        assertFalse(NativeWindowUtils.isWaylandBackend(":0", "x11", "gtk"));
        assertFalse(NativeWindowUtils.isWaylandBackend(":0", null, "gtk"));
    }
}
