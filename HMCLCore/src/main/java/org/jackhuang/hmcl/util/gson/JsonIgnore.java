// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.gson;

import org.jetbrains.annotations.NotNullByDefault;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/// Marks a field to be skipped during reflective serialization and deserialization
/// by the Gson instances configured by [JsonUtils]. On a record component,
/// this annotation applies to the corresponding field.
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.FIELD)
@NotNullByDefault
public @interface JsonIgnore {
}
