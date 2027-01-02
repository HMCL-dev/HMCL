// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.parse;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/// Reads mod files and the jars embedded in them.
///
/// The parser is thread-safe and reuses no state between calls, so one instance may serve a whole
/// mods directory.
@NotNullByDefault
public final class JarParser {
    /// The parser with the default options.
    public static final JarParser DEFAULT = new JarParser(JarParserOptions.defaults());

    /// The walker applying the options.
    private final JarTreeResolver resolver;

    /// Creates a parser with the given options.
    public JarParser(JarParserOptions options) {
        this.resolver = new JarTreeResolver(options);
    }

    /// Reads one mod file.
    ///
    /// @throws IOException if the file itself cannot be opened or read; problems with embedded jars
    ///         are reported on the tree instead
    public JarNode parse(Path file) throws IOException {
        return resolver.resolve(file);
    }

    /// Reads several mod files in sequence, isolating each failure.
    public @Unmodifiable List<JarParseResult> parseAll(Collection<Path> files) {
        List<JarParseResult> results = new ArrayList<>(files.size());
        for (Path file : files) {
            results.add(parseQuietly(file));
        }
        return List.copyOf(results);
    }

    /// Reads one file, reporting a failure instead of throwing it.
    private JarParseResult parseQuietly(Path file) {
        try {
            return new JarParseResult(file, resolver.resolve(file), null);
        } catch (IOException | RuntimeException e) {
            return new JarParseResult(file, null, e);
        }
    }
}
