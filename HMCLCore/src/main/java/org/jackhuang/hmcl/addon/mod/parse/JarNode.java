// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.parse;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/// A jar and the jars embedded in it.
///
/// One instance describes either the root mod file or a jar nested at any depth. Instances are
/// built by the parser and then read-only, so they can be shared between threads.
@NotNullByDefault
public final class JarNode {
    /// The file path for the root, or the entry path inside the parent for a nested jar.
    private final String path;
    /// The uncompressed size of the jar in bytes, or `-1` when unknown.
    private final long size;
    /// The mechanisms that declared this jar; empty for the root and for undeclared jars.
    private final @Unmodifiable Set<JiJSource> sources;
    /// The Maven coordinates declared for this jar, when available.
    private final @Nullable MavenArtifact artifact;
    /// The mods this jar declares through its own metadata.
    private final @Unmodifiable List<ModInfo> mods;
    /// The jars embedded in this jar, in declaration order.
    private final @Unmodifiable List<JarNode> children;
    /// The non-fatal problems found while reading this jar.
    private final @Unmodifiable List<JarProblem> problems;
    /// The embedding jar, or `null` for the root.
    private @Nullable JarNode parent;

    /// Creates a node and links its children back to it.
    JarNode(String path,
            long size,
            Set<JiJSource> sources,
            @Nullable MavenArtifact artifact,
            List<ModInfo> mods,
            List<JarNode> children,
            List<JarProblem> problems) {
        this.path = path;
        this.size = size;
        this.sources = sources.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(EnumSet.copyOf(sources));
        this.artifact = artifact;
        this.mods = List.copyOf(mods);
        this.children = List.copyOf(children);
        this.problems = List.copyOf(problems);

        for (JarNode child : this.children) {
            child.parent = this;
        }
    }

    public String getPath() {
        return path;
    }

    /// Returns the location including every ancestor, for example `mods/a.jar!/META-INF/jars/b.jar`.
    public String getFullPath() {
        return parent == null ? path : parent.getFullPath() + "!/" + path;
    }

    public @Nullable JarNode getParent() {
        return parent;
    }

    /// Returns the nesting depth: zero for the root, one for its embedded jars, and so on.
    public int getDepth() {
        return parent == null ? 0 : parent.getDepth() + 1;
    }

    public long getSize() {
        return size;
    }

    public @Unmodifiable Set<JiJSource> getSources() {
        return sources;
    }

    public @Nullable MavenArtifact getArtifact() {
        return artifact;
    }

    public @Unmodifiable List<ModInfo> getMods() {
        return mods;
    }

    public @Unmodifiable List<JarNode> getChildren() {
        return children;
    }

    public @Unmodifiable List<JarProblem> getProblems() {
        return problems;
    }

    public boolean isRoot() {
        return parent == null;
    }

    /// Returns every jar embedded in this one at any depth, in depth-first pre-order.
    public @Unmodifiable List<JarNode> descendants() {
        List<JarNode> result = new ArrayList<>();
        collectDescendants(result);
        return List.copyOf(result);
    }

    /// Returns this jar followed by every jar embedded in it, in depth-first pre-order.
    public @Unmodifiable List<JarNode> descendantsAndSelf() {
        List<JarNode> result = new ArrayList<>();
        result.add(this);
        collectDescendants(result);
        return List.copyOf(result);
    }

    /// Appends the descendants in depth-first pre-order.
    private void collectDescendants(List<JarNode> result) {
        for (JarNode child : children) {
            result.add(child);
            child.collectDescendants(result);
        }
    }

    @Override
    public String toString() {
        return mods.isEmpty() ? path : path + " " + mods;
    }
}
