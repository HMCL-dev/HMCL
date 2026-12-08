// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util;

import org.jetbrains.annotations.Contract;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

/// A tuple holding a key and a value.
///
/// @param <K> the type of the key
/// @param <V> the type of the value
/// @param key the key
/// @param value the value
/// @author huangyuhui
@NotNullByDefault
public record Pair<K extends @Nullable Object, V extends @Nullable Object>(K key, V value) {

    /// Creates a new [Pair] containing the given key and value.
    ///
    /// @param <K> the type of the key
    /// @param <V> the type of the value
    /// @param key the key
    /// @param value the value
    /// @return a new pair with the given key and value
    @Contract(value = "_, _ -> new", pure = true)
    public static <K extends @Nullable Object, V extends @Nullable Object> Pair<K, V> pair(K key, V value) {
        return new Pair<>(key, value);
    }

    /// Returns the key of this pair.
    ///
    /// @return the key
    @Contract(pure = true)
    public K getKey() {
        return key;
    }

    /// Returns the value of this pair.
    ///
    /// @return the value
    @Contract(pure = true)
    public V getValue() {
        return value;
    }

    /// Returns a string representation of this pair in the form `(key, value)`.
    ///
    /// @return a string representation of this pair
    @Override
    public String toString() {
        return "(" + key + ", " + value + ")";
    }
}
