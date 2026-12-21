// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.task;

import org.jetbrains.annotations.NotNullByDefault;

import java.util.concurrent.Executor;

/// An executor bound to one thread. The task scheduler may run work inline on that
/// thread, including callbacks needed to complete a task it is waiting for.
@NotNullByDefault
public interface SingleThreadExecutor extends Executor {
    /// Returns whether the caller is this executor's thread, even outside a task.
    /// The scheduler may query this under a lock. Implementations must not block,
    /// throw, or invoke application callbacks.
    boolean isCurrentThread();
}
