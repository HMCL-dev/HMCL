// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.auth.yggdrasil;

import org.jackhuang.hmcl.util.Immutable;
import org.jetbrains.annotations.Nullable;

import java.util.Map;

@Immutable
public record Texture(@Nullable String url, @Nullable Map<String, String> metadata) {
    public Texture() {
        this(null, null);
    }
}
