// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download;

import org.jackhuang.hmcl.game.GameComponentType;
import org.jackhuang.hmcl.task.Task;
import org.jetbrains.annotations.Contract;
import org.jetbrains.annotations.NotNullByDefault;

import java.util.EnumMap;

/// Configures the components used to install or update a game instance.
///
/// Builders are single-use and are not thread-safe. Neither configuration nor task creation
/// reserves the instance or opens a repository draft.
///
/// @author huangyuhui
@NotNullByDefault
public abstract class GameBuilder {

    /// Components to install, keyed by their manifest patch type.
    protected final EnumMap<GameComponentType, Object /* String | RemoteVersion */> components = new EnumMap<>(GameComponentType.class);

    /// Enables instance isolation for the built instance.
    ///
    /// Component-provided run-directory files, such as loader-provided mods, are installed under
    /// the instance root. The concrete builder must also ensure subsequent launches use that same
    /// directory.
    ///
    /// @return this builder
    /// @throws IllegalStateException if this builder has already created its build task
    @Contract("-> this")
    public abstract GameBuilder enableIsolation();

    /// Configures a component by its remote version id.
    ///
    /// Reconfiguring the same component type replaces its previous value.
    ///
    /// @param componentType the component type
    /// @param version       the remote version id
    /// @return this builder
    /// @throws IllegalStateException if this builder has already created its build task
    @Contract("_, _ -> this")
    public GameBuilder component(GameComponentType componentType, String version) {
        checkOpen();
        components.put(componentType, version);
        return this;
    }

    /// Configures a component using an already resolved remote version.
    ///
    /// Reconfiguring the same component type replaces its previous value.
    ///
    /// @param remoteVersion the remote component version
    /// @return this builder
    /// @throws IllegalStateException if this builder has already created its build task
    @Contract("_ -> this")
    public GameBuilder component(ComponentRemoteVersion remoteVersion) {
        checkOpen();
        components.put(remoteVersion.getComponentType(), remoteVersion);
        return this;
    }

    /// Creates the task that installs the configured components and publishes the target instance.
    ///
    /// The returned task owns its draft for the duration of execution. An unsubmitted task
    /// can be discarded without cleanup.
    ///
    /// @throws IllegalStateException if no game version was configured or a task was already created
    public abstract Task<?> buildAsync();

    /// Ensures this builder still accepts configuration or task creation.
    ///
    /// @throws IllegalStateException if this builder has already created its build task
    protected abstract void checkOpen();
}
