// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Unmodifiable;

import java.util.List;
import java.util.Objects;

/// Identifies a stage of work shared by tasks and progress hints.
///
/// Independently created stages for the same work must compare equal and have
/// stable hash codes so that tasks reuse the progress rows declared by their hints.
@NotNullByDefault
public interface TaskStage {
    /// A stage identified by the localization key of its title.
    @NotNullByDefault
    record Simple(String key) implements TaskStage {
        /// Creates a stage with the supplied key.
        public Simple {
            Objects.requireNonNull(key);
        }
    }

    /// Declares one row in the stage progress display. Each stage keeps its first
    /// assigned row for the entire execution. To group stages across children, declare the
    /// hint on their common parent before it dispatches them.
    ///
    /// @param stage the stage used to find or create the row
    /// @param groupedStages additional stages to display in the same row
    @NotNullByDefault
    record Hint(TaskStage stage, @Unmodifiable List<TaskStage> groupedStages) {
        /// Creates a hint with an immutable snapshot of the grouped stages.
        public Hint {
            Objects.requireNonNull(stage);
            groupedStages = List.copyOf(groupedStages);
        }

        /// Creates a hint for a single stage.
        public Hint(TaskStage stage) {
            this(stage, List.of());
        }
    }
}
