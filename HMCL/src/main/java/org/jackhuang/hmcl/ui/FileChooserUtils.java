// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui;

import javafx.application.Platform;
import javafx.event.Event;
import javafx.event.EventHandler;
import javafx.scene.input.InputEvent;
import javafx.stage.DirectoryChooser;
import javafx.stage.FileChooser;
import javafx.stage.PopupWindow;
import javafx.stage.Stage;
import javafx.stage.Window;
import javafx.stage.WindowEvent;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.platform.OperatingSystem;
import org.jackhuang.hmcl.util.platform.SystemInfo;
import org.jackhuang.hmcl.util.platform.linux.portal.XdgPortalFileChooser;
import org.jackhuang.hmcl.util.platform.linux.portal.XdgPortalFileChooser.*;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Shows modal choosers on the JavaFX application thread. On Linux, the desktop
/// portal is tried first for both `auto` (the default) and `portal`. Setting
/// `hmcl.linux.file_chooser` to `javafx` bypasses the portal. A null owner
/// leaves the dialog unparented. Cancellation never triggers a second chooser.
@NotNullByDefault
public final class FileChooserUtils {
    /// Prevents instantiation.
    private FileChooserUtils() {
    }

    /// Returns the selected directory, or null on cancellation.
    public static @Nullable Path showDialog(@Nullable Window owner, DirectoryChooser chooser) {
        FXUtils.checkFxUserThread();
        @Nullable Window resolvedOwner = resolveOwner(owner);
        if (usePortal()) {
            Request request = new Request(NativeWindowUtils.portalParent(resolvedOwner), chooser.getTitle(),
                    FileUtils.toPath(chooser.getInitialDirectory()), null, false, false, true, List.of(), null);
            @Nullable Result result = new PortalDialog().show(resolvedOwner, request);
            if (result != null)
                return result instanceof Selected selected ? selected.paths().get(0) : null;
        }
        return FileUtils.toPath(chooser.showDialog(resolvedOwner));
    }

    /// Returns the file selected for opening, or null on cancellation.
    public static @Nullable Path showOpenDialog(@Nullable Window owner, FileChooser chooser) {
        @Nullable Window resolvedOwner = resolveOwner(owner);
        @Nullable Result result = showFiles(resolvedOwner, chooser, false, false);
        if (result == null)
            return FileUtils.toPath(chooser.showOpenDialog(resolvedOwner));
        return result instanceof Selected selected ? selected.paths().get(0) : null;
    }

    /// Returns the selected save destination, or null on cancellation.
    public static @Nullable Path showSaveDialog(@Nullable Window owner, FileChooser chooser) {
        @Nullable Window resolvedOwner = resolveOwner(owner);
        @Nullable Result result = showFiles(resolvedOwner, chooser, true, false);
        if (result == null)
            return FileUtils.toPath(chooser.showSaveDialog(resolvedOwner));
        return result instanceof Selected selected ? selected.paths().get(0) : null;
    }

    /// Returns the files selected for opening in dialog order, or null on cancellation.
    public static @Nullable @Unmodifiable List<Path> showOpenMultipleDialog(@Nullable Window owner, FileChooser chooser) {
        @Nullable Window resolvedOwner = resolveOwner(owner);
        @Nullable Result result = showFiles(resolvedOwner, chooser, false, true);
        if (result == null)
            return FileUtils.toPaths(chooser.showOpenMultipleDialog(resolvedOwner));
        return result instanceof Selected selected ? selected.paths() : null;
    }

    /// Returns whether the platform and backend preference permit a portal attempt.
    private static boolean usePortal() {
        return SystemInfo.CURRENT_OS == OperatingSystem.LINUX
                && !"javafx".equalsIgnoreCase(System.getProperty("hmcl.linux.file_chooser", "auto"));
    }

    /// Snapshots JavaFX properties before scheduling I/O and applies a reported filter on success.
    /// A null result requests JavaFX fallback.
    private static @Nullable Result showFiles(@Nullable Window resolvedOwner, FileChooser chooser, boolean save, boolean multiple) {
        FXUtils.checkFxUserThread();
        if (!usePortal())
            return null;

        @Unmodifiable List<Filter> filters = chooser.getExtensionFilters().stream()
                .map(filter -> new Filter(filter.getDescription(), filter.getExtensions())).toList();
        FileChooser.@Nullable ExtensionFilter selected = chooser.getSelectedExtensionFilter();
        int index = selected == null ? -1 : chooser.getExtensionFilters().indexOf(selected);
        Request request = new Request(NativeWindowUtils.portalParent(resolvedOwner), chooser.getTitle(),
                FileUtils.toPath(chooser.getInitialDirectory()), chooser.getInitialFileName(), save, multiple, false,
                filters, index < 0 ? null : filters.get(index));
        @Nullable Result result = new PortalDialog().show(resolvedOwner, request);
        if (result instanceof Selected selection && selection.selectedFilter() != null)
            applySelectedFilter(chooser, selection.selectedFilter());
        return result;
    }

    /// Unwraps popup windows to their owning window so portal dialogs stay parented and open.
    static @Nullable Window resolveOwner(@Nullable Window owner) {
        @Nullable Window current = owner;
        while (current instanceof PopupWindow popup)
            current = popup.getOwnerWindow();
        return current;
    }

    /// Collects `owner` and its ancestor owner windows in nearest-first order, unwrapping popups.
    static @Unmodifiable List<Window> collectOwnerChain(@Nullable Window owner) {
        List<Window> chain = new ArrayList<>();
        @Nullable Window current = resolveOwner(owner);
        while (current != null && !chain.contains(current)) {
            chain.add(current);
            current = current instanceof Stage stage ? resolveOwner(stage.getOwner()) : null;
        }
        return List.copyOf(chain);
    }

    /// Selects the first matching JavaFX filter, or clears the selection if it is no longer available.
    static void applySelectedFilter(FileChooser chooser, Filter selected) {
        // The nested event loop may have changed the list since the request was created.
        for (FileChooser.ExtensionFilter filter : chooser.getExtensionFilters()) {
            if (filter.getDescription().equals(selected.label()) && filter.getExtensions().equals(selected.globPatterns())) {
                chooser.setSelectedExtensionFilter(filter);
                return;
            }
        }
        chooser.setSelectedExtensionFilter(null);
    }

    /// Coordinates one worker and nested FX event loop. Only the FX thread changes loop state.
    @NotNullByDefault
    private static final class PortalDialog {
        /// Cancellable worker operation.
        private final XdgPortalFileChooser portal = new XdgPortalFileChooser();
        /// Whether the nested loop can still accept a result.
        private boolean running;

        /// Waits while dispatching FX events and suppressing owner input. Returns null on failure.
        @Nullable Result show(@Nullable Window owner, Request request) {
            @Unmodifiable List<Window> ownerChain = collectOwnerChain(owner);
            EventHandler<InputEvent> input = Event::consume;
            EventHandler<WindowEvent> close = Event::consume;
            EventHandler<WindowEvent> hidden = event -> {
                portal.close();
                finish(new Cancelled(), null);
            };
            for (Window window : ownerChain) {
                window.addEventFilter(InputEvent.ANY, input);
                window.addEventFilter(WindowEvent.WINDOW_CLOSE_REQUEST, close);
            }
            if (owner != null)
                owner.addEventFilter(WindowEvent.WINDOW_HIDDEN, hidden);
            try {
                // Defer worker submission until the nested loop actually starts so an
                // IllegalStateException from enterNestedEventLoop never launches a stray portal dialog.
                Platform.runLater(() -> {
                    if (!running)
                        return;
                    try {
                        CompletableFuture.supplyAsync(() -> {
                            try {
                                return portal.show(request);
                            } catch (IOException ex) {
                                throw new CompletionException(ex);
                            }
                        }, Schedulers.io()).whenCompleteAsync(this::finish, Platform::runLater);
                    } catch (RejectedExecutionException ex) {
                        LOG.warning("Cannot schedule portal file chooser, using JavaFX", ex);
                        finish(null, null);
                    }
                });
                running = true;
                @Nullable Result result = (Result) Platform.enterNestedEventLoop(this);
                // If running is still true, the toolkit terminated all nested loops during shutdown.
                return running ? new Cancelled() : result;
            } catch (IllegalStateException ex) {
                LOG.warning("Cannot start nested event loop for portal file chooser, using JavaFX", ex);
                return null;
            } finally {
                running = false;
                for (Window window : ownerChain) {
                    window.removeEventFilter(InputEvent.ANY, input);
                    window.removeEventFilter(WindowEvent.WINDOW_CLOSE_REQUEST, close);
                }
                if (owner != null)
                    owner.removeEventFilter(WindowEvent.WINDOW_HIDDEN, hidden);
                portal.close();
            }
        }

        /// Exits once, ignoring late worker completion after the owner has been hidden.
        private void finish(@Nullable Result result, @Nullable Throwable error) {
            if (!running || !Platform.isNestedLoopRunning())
                return;
            if (error != null)
                LOG.warning("Portal file chooser unavailable, using JavaFX", error);
            try {
                Platform.exitNestedEventLoop(this, result);
                running = false;
            } catch (IllegalArgumentException ignore) {
                // Toolkit shutdown already terminated this loop; keep running true so show() returns Cancelled.
            }
        }
    }
}
