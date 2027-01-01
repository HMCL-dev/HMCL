// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.parse;

import org.jackhuang.hmcl.addon.mod.ModLoaderType;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/// What one loader metadata file says about one mod.
///
/// A single jar may declare several mods, for example the same mod for Fabric and NeoForge, or a
/// jar and the library it embeds. Fields left unset by the metadata stay `null` instead of being
/// filled with placeholders.
@NotNullByDefault
public final class ModInfo {
    /// The loader whose metadata declared this mod.
    private final ModLoaderType loader;
    /// The mod id, or `null` when the metadata declares none.
    private final @Nullable String id;
    /// The display name, or `null`.
    private final @Nullable String name;
    /// The version as declared, or `null`.
    private final @Nullable String version;
    /// The description as declared, or `null`.
    private final @Nullable String description;
    /// The home page, or `null`.
    private final @Nullable String url;
    /// The icon entry path inside the declaring jar, or `null`.
    private final @Nullable String iconPath;
    /// The declared authors, in declaration order.
    private final @Unmodifiable List<String> authors;
    /// The declared dependencies, in declaration order.
    private final @Unmodifiable List<ModDependency> dependencies;
    /// Additional ids this mod answers to.
    private final @Unmodifiable List<String> provides;

    /// Creates a mod from a builder.
    private ModInfo(Builder builder) {
        this.loader = builder.loader;
        this.id = builder.id;
        this.name = builder.name;
        this.version = builder.version;
        this.description = builder.description;
        this.url = builder.url;
        this.iconPath = builder.iconPath;
        this.authors = List.copyOf(builder.authors);
        this.dependencies = List.copyOf(builder.dependencies);
        this.provides = List.copyOf(builder.provides);
    }

    public ModLoaderType getLoader() {
        return loader;
    }

    public @Nullable String getId() {
        return id;
    }

    public @Nullable String getName() {
        return name;
    }

    public @Nullable String getVersion() {
        return version;
    }

    public @Nullable String getDescription() {
        return description;
    }

    public @Nullable String getUrl() {
        return url;
    }

    public @Nullable String getIconPath() {
        return iconPath;
    }

    public @Unmodifiable List<String> getAuthors() {
        return authors;
    }

    public @Unmodifiable List<ModDependency> getDependencies() {
        return dependencies;
    }

    public @Unmodifiable List<String> getProvides() {
        return provides;
    }

    @Override
    public String toString() {
        StringBuilder builder = new StringBuilder();
        builder.append(loader).append(':');
        if (id != null)
            builder.append(id);
        else
            builder.append('?');
        if (version != null)
            builder.append(' ').append(version);
        return builder.toString();
    }

    /// Creates a builder for a mod declared by the given loader.
    public static Builder builder(ModLoaderType loader) {
        return new Builder(loader);
    }

    /// Collects the values of a [ModInfo].
    @NotNullByDefault
    public static final class Builder {
        /// The loader whose metadata declares the mod.
        private final ModLoaderType loader;
        /// The mod id.
        private @Nullable String id;
        /// The display name.
        private @Nullable String name;
        /// The declared version.
        private @Nullable String version;
        /// The description.
        private @Nullable String description;
        /// The home page.
        private @Nullable String url;
        /// The icon entry path.
        private @Nullable String iconPath;
        /// The authors.
        private final List<String> authors = new ArrayList<>(0);
        /// The dependencies.
        private final List<ModDependency> dependencies = new ArrayList<>(0);
        /// The aliases.
        private final List<String> provides = new ArrayList<>(0);

        private Builder(ModLoaderType loader) {
            this.loader = Objects.requireNonNull(loader);
        }

        public Builder id(@Nullable String id) {
            this.id = id == null || id.isBlank() ? null : id.trim();
            return this;
        }

        public Builder name(@Nullable String name) {
            this.name = name == null || name.isBlank() ? null : name.trim();
            return this;
        }

        public Builder version(@Nullable String version) {
            this.version = version == null || version.isBlank() ? null : version.trim();
            return this;
        }

        public Builder description(@Nullable String description) {
            this.description = description == null || description.isBlank() ? null : description.trim();
            return this;
        }

        public Builder url(@Nullable String url) {
            this.url = url == null || url.isBlank() ? null : url.trim();
            return this;
        }

        public Builder iconPath(@Nullable String iconPath) {
            this.iconPath = iconPath == null || iconPath.isBlank() ? null : iconPath.trim();
            return this;
        }

        /// Appends an author, ignoring blank values.
        public Builder author(@Nullable String author) {
            if (author != null && !author.isBlank())
                authors.add(author.trim());
            return this;
        }

        /// Appends every author, ignoring blanks.
        public Builder authors(@Unmodifiable List<String> authors) {
            for (String author : authors) {
                author(author);
            }
            return this;
        }

        /// Appends a dependency.
        public Builder dependency(ModDependency dependency) {
            dependencies.add(Objects.requireNonNull(dependency));
            return this;
        }

        /// Appends a dependency unless an equivalent one is already declared.
        public Builder dependencyIfAbsent(ModDependency dependency) {
            if (!dependencies.contains(dependency))
                dependencies.add(Objects.requireNonNull(dependency));
            return this;
        }

        /// Appends every dependency.
        public Builder dependencies(@Unmodifiable List<ModDependency> dependencies) {
            for (ModDependency dependency : dependencies) {
                dependencyIfAbsent(dependency);
            }
            return this;
        }

        /// Appends an alias this mod answers to.
        public Builder provide(@Nullable String modId) {
            if (modId != null && !modId.isBlank()) {
                String trimmed = modId.trim();
                if (!provides.contains(trimmed))
                    provides.add(trimmed);
            }
            return this;
        }

        /// Appends every alias.
        public Builder provides(@Unmodifiable List<String> modIds) {
            for (String modId : modIds) {
                provide(modId);
            }
            return this;
        }

        /// Returns the collected mod.
        public ModInfo build() {
            return new ModInfo(this);
        }
    }
}
