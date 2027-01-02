// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.auth.offline;

import org.jackhuang.hmcl.game.skin.SkinModel;

public record LoadedOfflineSkin(SkinModel model, HashedTexture skin, HashedTexture cape) {
}
