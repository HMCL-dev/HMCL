// SPDX-FileCopyrightText: Copyright (C) 2025 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon;

import org.jackhuang.hmcl.addon.update.AddonUpdateConditions;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/// @param <T> this type of addon
public abstract class LocalAddonFile<T extends LocalAddonFile<T>> implements Comparable<T> {

    protected LocalAddonFile() {
    }

    public abstract Path getFile();

    /// Without extension
    public abstract String getFileName();

    public boolean isDisabled() {
        return FileUtils.getName(getFile()).endsWith(LocalAddonManager.DISABLED_EXTENSION);
    }

    public abstract void markDisabled() throws IOException;

    public abstract void setOld(boolean old) throws IOException;

    public abstract boolean keepOldFiles();

    public abstract void delete() throws IOException;

    /// @return the update target version restrictions for this addon file, or null if not upgradable.
    @Nullable
    public AddonUpdateConditions getTargetVersionRestrictions() {
        return null;
    }

    public void onUpdated(String newFileNameWithExt) {
    }

    @Override
    public int compareTo(@NotNull T o) {
        return getFileName().compareToIgnoreCase(o.getFileName());
    }

    @NotNullByDefault
    public record Description(@Unmodifiable List<Part> parts) {

        public Description {
            parts = List.copyOf(parts);
        }

        public Description(String text) {
            this(List.of(new Part(text, "black")));
        }

        @Override
        public String toString() {
            StringBuilder builder = new StringBuilder();
            for (Part part : parts) {
                builder.append(part.text);
            }
            return builder.toString();
        }

        public String toStringSingleLine() {
            return toString().lines().map(String::trim).filter(StringUtils::isNotBlank).collect(Collectors.joining(" | "));
        }

        public record Part(String text, String color) {

            public Part {
                Objects.requireNonNull(text);
                Objects.requireNonNull(color);
            }

            public Part(String text) {
                this(text, "");
            }
        }
    }
}
