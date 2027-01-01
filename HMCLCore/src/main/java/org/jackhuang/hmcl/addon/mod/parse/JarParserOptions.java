// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.parse;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Unmodifiable;

import java.util.List;
import java.util.Objects;

/// Configures how a [JarParser] reads mod files.
///
/// Every limit bounds one kind of work, so malformed or hostile input cannot make parsing
/// unbounded.
@NotNullByDefault
public final class JarParserOptions {
    /// The options used by [JarParser#DEFAULT].
    private static final JarParserOptions DEFAULT = builder().build();

    /// Whether jars embedded in a file are listed and opened at all.
    private final boolean scanNestedJars;
    /// The deepest level whose jars are opened; the root is level zero.
    private final int maxDepth;
    /// The largest metadata file read, in bytes.
    private final int maxMetadataSize;
    /// The largest embedded jar opened, in uncompressed bytes.
    private final int maxNestedJarSize;
    /// Whether `.jar` entries no metadata declares are listed too.
    private final boolean includeUndeclaredJars;
    /// The metadata readers applied to every jar.
    private final @Unmodifiable List<IJarMetadataReader> readers;

    private JarParserOptions(Builder builder) {
        this.scanNestedJars = builder.scanNestedJars;
        this.maxDepth = builder.maxDepth;
        this.maxMetadataSize = builder.maxMetadataSize;
        this.maxNestedJarSize = builder.maxNestedJarSize;
        this.includeUndeclaredJars = builder.includeUndeclaredJars;
        this.readers = List.copyOf(builder.readers);
    }

    /// Returns the default options.
    public static JarParserOptions defaults() {
        return DEFAULT;
    }

    /// Returns a builder seeded with the default options.
    public static Builder builder() {
        return new Builder();
    }

    public boolean isScanNestedJars() {
        return scanNestedJars;
    }

    public int getMaxDepth() {
        return maxDepth;
    }

    public int getMaxMetadataSize() {
        return maxMetadataSize;
    }

    public int getMaxNestedJarSize() {
        return maxNestedJarSize;
    }

    public boolean isIncludeUndeclaredJars() {
        return includeUndeclaredJars;
    }

    public @Unmodifiable List<IJarMetadataReader> getReaders() {
        return readers;
    }

    /// Collects [JarParserOptions] values. Out-of-range values are rejected as they are set.
    @NotNullByDefault
    public static final class Builder {
        /// Whether embedded jars are scanned.
        private boolean scanNestedJars = true;
        /// The deepest opened level.
        private int maxDepth = 8;
        /// The metadata size limit.
        private int maxMetadataSize = 4 << 20;
        /// The embedded jar size limit.
        private int maxNestedJarSize = 256 << 20;
        /// Whether undeclared jars are listed.
        private boolean includeUndeclaredJars;
        /// The metadata readers.
        private List<IJarMetadataReader> readers = JarMetadataReaders.all();

        private Builder() {
        }

        public Builder scanNestedJars(boolean scanNestedJars) {
            this.scanNestedJars = scanNestedJars;
            return this;
        }

        /// Sets the deepest level whose jars are opened. The root is level zero, so `1` opens the
        /// jars directly embedded in the root and lists deeper ones without opening them.
        ///
        /// @throws IllegalArgumentException if the value is not positive
        public Builder maxDepth(int maxDepth) {
            if (maxDepth < 1)
                throw new IllegalArgumentException("maxDepth must be positive: " + maxDepth);
            this.maxDepth = maxDepth;
            return this;
        }

        /// Sets the largest metadata file read, in bytes.
        ///
        /// @throws IllegalArgumentException if the value is not positive
        public Builder maxMetadataSize(int maxMetadataSize) {
            if (maxMetadataSize < 1)
                throw new IllegalArgumentException("maxMetadataSize must be positive: " + maxMetadataSize);
            this.maxMetadataSize = maxMetadataSize;
            return this;
        }

        /// Sets the largest embedded jar opened, in uncompressed bytes.
        ///
        /// @throws IllegalArgumentException if the value is not positive
        public Builder maxNestedJarSize(int maxNestedJarSize) {
            if (maxNestedJarSize < 1)
                throw new IllegalArgumentException("maxNestedJarSize must be positive: " + maxNestedJarSize);
            this.maxNestedJarSize = maxNestedJarSize;
            return this;
        }

        public Builder includeUndeclaredJars(boolean includeUndeclaredJars) {
            this.includeUndeclaredJars = includeUndeclaredJars;
            return this;
        }

        /// Replaces the metadata readers applied to every jar.
        public Builder readers(@Unmodifiable List<IJarMetadataReader> readers) {
            this.readers = List.copyOf(Objects.requireNonNull(readers));
            return this;
        }

        public JarParserOptions build() {
            return new JarParserOptions(this);
        }
    }
}
