// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.relation;

import org.jackhuang.hmcl.addon.mod.parse.JarNode;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.nio.file.Path;
import java.util.List;

/// Several copies of the same mod embedded in one installed file.
///
/// Some mods ship one copy of an embedded library per game version. The launcher picks the copy the
/// installed game version selects, so the other copies are not mistaken for missing or mismatched
/// dependencies.
///
/// @param file the installed file embedding the copies
/// @param modId the mod id shared by the copies
/// @param copies the embedded jars declaring that id, in tree order
/// @param selected the copy the installed game version selects, or `null` when no copy applies
@NotNullByDefault
public record MultiVersionBundle(Path file,
                                 String modId,
                                 @Unmodifiable List<JarNode> copies,
                                 @Nullable JarNode selected) {

    @Override
    public String toString() {
        return modId + " x" + copies.size() + " in " + file.getFileName()
                + (selected == null ? " (unresolved)" : " -> " + selected.getPath());
    }
}
