// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.auth.offline;

import org.jackhuang.hmcl.auth.yggdrasil.TextureModel;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;

/// Tests loading locally configured offline skins.
@NotNullByDefault
public final class SkinTest {

    /// A skin or cape path that was never set, or was cleared in the skin dialog, means that there is no such texture.
    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " "})
    public void testLocalFileWithoutPaths(@Nullable String path) throws Exception {
        Skin skin = new Skin(Skin.Type.LOCAL_FILE, null, TextureModel.SLIM, path, path);

        Skin.@Nullable LoadedSkin loaded = skin.load("test").run();

        assertNotNull(loaded);
        assertEquals(TextureModel.SLIM, loaded.model());
        assertNull(loaded.skin());
        assertNull(loaded.cape());
    }

    /// A configured path that cannot be read is still reported as an error.
    @Test
    public void testLocalFileWithMissingFile() {
        Skin skin = new Skin(Skin.Type.LOCAL_FILE, null, TextureModel.WIDE, null, "missing-cape.png");

        assertThrows(IOException.class, () -> skin.load("test").run());
    }
}
