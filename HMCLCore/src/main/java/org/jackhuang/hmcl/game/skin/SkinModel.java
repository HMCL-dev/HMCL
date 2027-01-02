// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.game.skin;

public enum SkinModel {
    WIDE("default"), SLIM("slim");

    public final String modelName;

    SkinModel(String modelName) {
        this.modelName = modelName;
    }

    public boolean isSlim() {
        return modelName.equals("slim");
    }
}
