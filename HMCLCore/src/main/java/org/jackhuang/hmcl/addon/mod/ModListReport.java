// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod;

import org.jackhuang.hmcl.addon.mod.parse.JarNode;
import org.jackhuang.hmcl.addon.mod.parse.JarParser;
import org.jackhuang.hmcl.addon.mod.parse.JarProblem;
import org.jackhuang.hmcl.addon.mod.parse.JiJSource;
import org.jackhuang.hmcl.addon.mod.parse.ModInfo;
import org.jackhuang.hmcl.addon.mod.relation.DependencyIssue;
import org.jackhuang.hmcl.addon.mod.relation.ModConflict;
import org.jackhuang.hmcl.addon.mod.relation.ModRelationIndex;
import org.jackhuang.hmcl.addon.mod.relation.MultiVersionBundle;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.StringJoiner;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Renders the mods installed in an instance as a readable tree.
///
/// The report is written to the crash archive, and exported on request from the instance menu. It
/// lists every file with the jars it embeds, then the requirements nothing satisfies and the
/// conflicts between installed mods, so a reader can tell a broken instance from a broken file
/// without opening the jars.
@NotNullByDefault
public final class ModListReport {
    private ModListReport() {
    }

    /// Renders the mods of the given manager.
    ///
    /// Files are read again rather than taken from a running scan, so the report describes the
    /// directory as it is now. A file that cannot be read is reported as unreadable and does not
    /// fail the rest of the report.
    ///
    /// @param modManager the manager of the instance to describe
    /// @return the report, terminated by a line break
    /// @throws IOException if the mod directory cannot be listed
    public static String describe(ModManager modManager) throws IOException {
        List<LocalModFile> files = new ArrayList<>(modManager.getLocalFiles());
        files.sort(Comparator.comparing(ModListReport::displayName, String.CASE_INSENSITIVE_ORDER));

        ModRelationIndex.Builder index = ModRelationIndex.builder(modManager.getGameVersion());
        StringBuilder report = new StringBuilder();

        report.append("Mods: ").append(modManager.getDirectory()).append('\n');
        report.append("Game version: ").append(Objects.toString(modManager.getGameVersion(), "unknown")).append('\n');
        report.append('\n').append("|-> mods").append('\n');

        List<LocalModFile> disabled = new ArrayList<>(0);
        for (LocalModFile file : files) {
            JarNode jar = null;
            try {
                jar = JarParser.DEFAULT.parse(file.getFile());
            } catch (IOException e) {
                LOG.warning("Failed to read mod file " + file.getFile(), e);
            }
            index.file(file.getFile(), file.isActive(), jar);

            if (file.isActive()) {
                appendFile(report, file, jar);
            } else {
                disabled.add(file);
            }
        }

        if (!disabled.isEmpty()) {
            report.append('\n').append("|-> disabled").append('\n');
            for (LocalModFile file : disabled)
                report.append("|  |-> ").append(file.getFileName()).append('\n');
        }

        appendFindings(report, index.build());
        return report.toString();
    }

    /// Appends one installed file and the jars it embeds.
    private static void appendFile(StringBuilder report, LocalModFile file, @Nullable JarNode jar) {
        report.append("|  |-> ").append(displayName(file));

        String version = cleanVersion(file.getVersion());
        if (version != null)
            report.append(" (").append(version).append(')');
        if (!displayName(file).equals(file.getFileName()))
            report.append(" [").append(file.getFileName()).append(']');
        report.append('\n');

        if (jar == null) {
            report.append("|    |-> unreadable").append('\n');
            return;
        }

        for (JarNode node : jar.descendants())
            appendNode(report, node);

        for (JarProblem problem : jar.getProblems())
            report.append("|    |-> problem: ").append(problem).append('\n');
    }

    /// Appends one embedded jar, indented by its depth.
    private static void appendNode(StringBuilder report, JarNode node) {
        report.append("|  ").append("  ".repeat(node.getDepth())).append("|-> ").append(nodeName(node));

        String version = cleanVersion(nodeVersion(node));
        if (version != null)
            report.append(" (").append(version).append(')');

        if (!node.getSources().isEmpty()) {
            StringJoiner sources = new StringJoiner("+", " [JiJ:", "]");
            for (JiJSource source : node.getSources())
                sources.add(source.name());
            report.append(sources);
        }

        report.append('\n');
    }

    /// Appends what the installed mods require and refuse.
    private static void appendFindings(StringBuilder report, ModRelationIndex index) {
        report.append('\n').append("|-> requirements nothing satisfies").append('\n');
        if (index.getProblems().isEmpty()) {
            report.append("|  |-> none").append('\n');
        } else {
            for (DependencyIssue problem : index.getProblems()) {
                report.append("|  |-> ").append(problem.declaringMod())
                        .append(" [").append(problem.file().getFileName()).append("] requires ")
                        .append(problem.dependency().modId()).append(' ')
                        .append(Objects.toString(problem.dependency().versionRange(), "any"))
                        .append(": ").append(problem.status())
                        .append('\n');
            }
        }

        report.append('\n').append("|-> conflicts between installed mods").append('\n');
        if (index.getConflicts().isEmpty()) {
            report.append("|  |-> none").append('\n');
        } else {
            for (ModConflict conflict : index.getConflicts()) {
                report.append("|  |-> ").append(conflict.declaringMod())
                        .append(" [").append(conflict.declaringFile().getFileName()).append("] ")
                        .append(conflict.kind()).append(' ')
                        .append(conflict.targetMod())
                        .append(" [").append(conflict.targetFile().getFileName()).append(']')
                        .append('\n');
            }
        }

        report.append('\n').append("|-> mods embedded several times").append('\n');
        if (index.getBundles().isEmpty()) {
            report.append("|  |-> none").append('\n');
            return;
        }
        for (MultiVersionBundle bundle : index.getBundles()) {
            @Nullable JarNode selected = bundle.selected();
            report.append("|  |-> ").append(bundle.modId())
                    .append(" in [").append(bundle.file().getFileName()).append("] x").append(bundle.copies().size())
                    .append(selected == null ? ", selection undecided" : ", selected " + selected.getPath())
                    .append('\n');
        }
    }

    /// Returns the name to list the mod under.
    private static String displayName(LocalModFile file) {
        String name = file.getName();
        return name == null || name.isBlank() ? file.getFileName() : name;
    }

    /// Returns the name of an embedded jar, preferring the mods it declares.
    private static String nodeName(JarNode node) {
        if (!node.getMods().isEmpty()) {
            StringJoiner names = new StringJoiner(", ");
            for (ModInfo mod : node.getMods()) {
                String name = mod.getName();
                names.add(name == null || name.isBlank() ? mod.getId() : name + " (" + mod.getId() + ")");
            }
            return names.toString();
        }
        return node.getArtifact() != null ? node.getArtifact().toString() : entryName(node);
    }

    /// Returns the version of an embedded jar, preferring the mods it declares.
    private static @Nullable String nodeVersion(JarNode node) {
        for (ModInfo mod : node.getMods()) {
            if (mod.getVersion() != null)
                return mod.getVersion();
        }
        return node.getArtifact() != null ? node.getArtifact().version() : null;
    }

    /// Returns the file name of an entry path.
    private static String entryName(JarNode node) {
        String path = node.getPath();
        int separator = path.lastIndexOf('/');
        return separator < 0 ? path : path.substring(separator + 1);
    }

    /// Returns the version, or `null` when it is absent or still a placeholder.
    private static @Nullable String cleanVersion(@Nullable String version) {
        if (version == null || version.isBlank() || version.contains("${"))
            return null;
        return version.trim();
    }
}
