// SPDX-FileCopyrightText: Copyright (C) 2021-2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.construct;

import com.jfoenix.controls.JFXListView;
import com.jfoenix.controls.JFXProgressBar;
import javafx.animation.Interpolator;
import javafx.animation.KeyFrame;
import javafx.animation.KeyValue;
import javafx.animation.RotateTransition;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.beans.WeakListener;
import javafx.beans.binding.Bindings;
import javafx.beans.binding.DoubleBinding;
import javafx.beans.property.*;
import javafx.beans.value.ChangeListener;
import javafx.beans.value.ObservableValue;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Cursor;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.input.MouseButton;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.StackPane;
import javafx.util.Duration;
import org.jackhuang.hmcl.download.InstallStage;
import org.jackhuang.hmcl.download.game.GameInstallTask;
import org.jackhuang.hmcl.game.GameComponentType;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskListener;
import org.jackhuang.hmcl.task.TaskStage;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.SVG;
import org.jackhuang.hmcl.ui.animation.AnimationUtils;
import org.jackhuang.hmcl.ui.animation.Motion;
import org.jackhuang.hmcl.util.FXThread;
import org.jackhuang.hmcl.util.InvocationDispatcher;
import org.jackhuang.hmcl.util.ProgressThrottle;
import org.jackhuang.hmcl.util.i18n.I18n;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;

/// Displays running tasks, retained failures, and the stages reported by a root task.
///
/// Stages can be expanded to show their individual task rows. High-volume download stages start
/// collapsed and materialize their rows only when the user expands them.
@NotNullByDefault
public final class TaskListPane extends StackPane {
    private static final Insets DEFAULT_PROGRESS_NODE_PADDING = new Insets(0, 0, 4, 0);
    private static final Insets STAGED_PROGRESS_NODE_PADDING = new Insets(0, 0, 4, 26);

    /// Duration of the detail row fade-in when a stage expands.
    private static final Duration DETAIL_EXPAND_DURATION = Motion.SHORT4;
    /// Duration of the detail row fade-out that precedes their removal when a stage collapses.
    private static final Duration DETAIL_COLLAPSE_DURATION = Motion.SHORT3;
    /// Duration of the disclosure arrow rotation, matched to the detail row fades.
    private static final Duration ARROW_ROTATION_DURATION = Motion.SHORT3;
    /// Vertical distance, in pixels, that detail rows travel out of the stage header while fading in.
    private static final double DETAIL_REVEAL_OFFSET = 8.0;

    /// The root task whose queued notifications may update the list.
    private @Nullable Task<?> rootTask;
    /// The list rendering stage and task rows.
    private final JFXListView<Node> listView = new JFXListView<>();
    /// The listener receiving updates for the current execution.
    private @Nullable TaskListListener listener;
    /// Maps each stage to its row for the current execution.
    private final Map<TaskStage, StageNode> stageNodes = new HashMap<>();
    /// Tracks the outermost active stage scopes contributing to each display row.
    private final Map<TaskStage.Scope, StageNode> activeScopes = new HashMap<>();
    private final ObjectProperty<Insets> progressNodePadding = new SimpleObjectProperty<>(Insets.EMPTY);
    private final DoubleProperty cellWidth = new SimpleDoubleProperty();

    public TaskListPane() {
        listView.setPadding(new Insets(12, 0, 0, 0));
        listView.setCellFactory(l -> new Cell());
        listView.setSelectionModel(null);
        FXUtils.onChangeAndOperate(listView.widthProperty(), width -> {
            double w = width.doubleValue();
            cellWidth.set(w <= 12.0 ? w : w - 12.0);
        });

        getChildren().setAll(listView);
    }

    /// Returns whether a stage should start with its individual task rows collapsed.
    ///
    /// High-volume download stages can contain thousands of resources. Keeping them collapsed by
    /// default avoids creating a scene-graph node and binding a progress property for every file.
    private static boolean isCollapsedByDefault(TaskStage stage) {
        return stage == InstallStage.MODPACK_DOWNLOAD
                || stage == InstallStage.ASSETS
                || stage == InstallStage.LIBRARIES;
    }

    /// Appends a row the first time a stage is declared or started.
    @FXThread
    private StageNode stageNode(TaskStage stage) {
        return stageNodes.computeIfAbsent(stage, key -> {
            StageNode node = new StageNode(key);
            listView.getItems().add(node);
            progressNodePadding.set(STAGED_PROGRESS_NODE_PADDING);
            return node;
        });
    }

    /// Applies hints in order without reassigning stages already grouped by a parent.
    @FXThread
    private void declareStages(@Unmodifiable List<TaskStage.Hint> hints) {
        for (TaskStage.Hint hint : hints) {
            StageNode node = stageNode(hint.stage());
            for (TaskStage groupedStage : hint.groupedStages())
                stageNodes.putIfAbsent(groupedStage, node);
        }
    }

    /// Returns whether the task should appear as a separate progress row.
    private static boolean shouldShowTaskRow(Task<?> task, TaskStage.@Nullable Scope scope) {
        return task.getSignificance().shouldShow()
                && !(task instanceof GameInstallTask && scope != null
                && scope.stage() instanceof InstallStage.Component component && component.type() == GameComponentType.GAME);
    }

    /// Appends a detail row after the last row that belongs to the same stage.
    @FXThread
    private void insertDetailRow(StageNode stageNode, ProgressListNode node) {
        int stageIndex = listView.getItems().indexOf(stageNode);
        int index = stageIndex < 0 ? listView.getItems().size() : stageIndex + 1;

        while (index < listView.getItems().size()) {
            Node item = listView.getItems().get(index);
            if (!(item instanceof ProgressListNode progressListNode) || progressListNode.stageNode != stageNode)
                break;
            index++;
        }

        listView.getItems().add(index, node);
    }

    /// Expands or collapses a stage and lazily materializes only the rows needed by the new state.
    ///
    /// Expanding slides the detail rows down out of the stage header, where the disclosure arrow
    /// sits, while fading them in. Collapsing slides them back up into that header before they are
    /// removed. Disabled animations leave no pending work behind and perform the same transition
    /// synchronously.
    @FXThread
    private void toggleStage(StageNode stageNode) {
        boolean expanded = !stageNode.isExpanded();
        stageNode.setExpanded(expanded);

        if (expanded) {
            stageNode.stopCollapseAnimation();
            boolean rowsPresent = hasDetailRows(stageNode);

            if (!rowsPresent) {
                stageNode.detailOpacity.set(0);
                materializeStageRows(stageNode);
            }

            if (hasDetailRows(stageNode) && AnimationUtils.isAnimationEnabled())
                playDetailFade(stageNode, 1, DETAIL_EXPAND_DURATION, Motion.STANDARD_DECELERATE, null);
            else
                stageNode.detailOpacity.set(1);
        } else if (AnimationUtils.isAnimationEnabled() && hasDetailRows(stageNode)) {
            stageNode.stopCollapseAnimation();
            stageNode.collapseAnimation = playDetailFade(stageNode, 0, DETAIL_COLLAPSE_DURATION,
                    Motion.STANDARD_ACCELERATE, () -> {
                        stageNode.collapseAnimation = null;
                        if (stageNode.isExpanded())
                            return;

                        removeDetailRows(stageNode);
                        stageNode.detailOpacity.set(1);
                    });
        } else {
            removeDetailRows(stageNode);
        }
    }

    /// Creates and inserts the rows of the tasks currently owned by an expanded stage.
    @FXThread
    private void materializeStageRows(StageNode stageNode) {
        int stageIndex = listView.getItems().indexOf(stageNode);
        int insertionIndex = stageIndex < 0 ? listView.getItems().size() : stageIndex + 1;
        for (TaskRowUpdate update : stageNode.taskRows) {
            if (update.materialize(stageNode, insertionIndex))
                insertionIndex++;
        }
    }

    /// Returns whether any detail row of the given stage is currently attached to the list.
    @FXThread
    private boolean hasDetailRows(StageNode stageNode) {
        for (Node item : listView.getItems()) {
            if (item instanceof ProgressListNode progressListNode && progressListNode.stageNode == stageNode)
                return true;
        }
        return false;
    }

    /// Detaches every detail row that belongs to the given stage while keeping its task state.
    @FXThread
    private void removeDetailRows(StageNode stageNode) {
        listView.getItems().removeIf(item -> {
            if (item instanceof ProgressListNode progressListNode
                    && progressListNode.stageNode == stageNode) {
                progressListNode.owner.detachRow();
                return true;
            }
            return false;
        });
    }

    /// Animates the opacity shared by a stage's detail rows, optionally running an action afterwards.
    @FXThread
    private @NotNull Timeline playDetailFade(StageNode stageNode, double target,
                                             @NotNull Duration duration, @NotNull Interpolator interpolator,
                                             @Nullable Runnable onFinished) {
        Timeline timeline = new Timeline(new KeyFrame(duration,
                new KeyValue(stageNode.detailOpacity, target, interpolator)));
        if (onFinished != null)
            timeline.setOnFinished(event -> onFinished.run());
        timeline.play();
        return timeline;
    }

    /// Clears the display and observes subsequent events from the supplied root task, or detaches on null.
    @FXThread
    public void setTask(@Nullable Task<?> rootTask) {
        if (this.rootTask == rootTask)
            return;
        @Nullable TaskListListener nextListener = rootTask == null ? null : new TaskListListener();
        if (rootTask != null)
            rootTask.addTaskListener(nextListener);
        if (this.rootTask != null && listener != null)
            this.rootTask.removeTaskListener(listener);
        this.rootTask = rootTask;
        listener = nextListener;
        stageNodes.clear();
        activeScopes.clear();
        listView.getItems().clear();
        progressNodePadding.set(DEFAULT_PROGRESS_NODE_PADDING);
    }

    /// Observes events for the currently attached root task.
    private final class TaskListListener extends TaskListener {
        /// Displayable tasks that can still receive progress from workers.
        private final Map<Task<?>, TaskRowUpdate> running = new ConcurrentHashMap<>();

        /// Queues a change on the JavaFX thread while this root task is attached.
        private void update(Runnable action) {
            Platform.runLater(() -> {
                if (listener == this)
                    action.run();
            });
        }

        /// Applies the declared row order and stage groupings.
        @Override
        public void onStagesDeclared(@Unmodifiable List<TaskStage.Hint> hints) {
            update(() -> declareStages(hints));
        }

        /// Counts the scope unless an enclosing scope already uses the same row.
        @Override
        public void onStageStarted(TaskStage.Scope scope) {
            update(() -> {
                StageNode node = stageNode(scope.stage());
                // An enclosing stage on this row owns the outcome, including any failures it handles.
                for (TaskStage.@Nullable Scope parent = scope.parent(); parent != null; parent = parent.parent()) {
                    if (activeScopes.get(parent) == node)
                        return;
                }
                activeScopes.put(scope, node);
                node.begin();
            });
        }

        /// Updates the row only for scopes counted when they started.
        @Override
        public void onStageFinished(TaskStage.Scope scope, @Nullable Throwable failure) {
            update(() -> {
                @Nullable StageNode node = activeScopes.remove(scope);
                if (node != null)
                    node.finish(failure == null);
            });
        }

        /// Adds visible running tasks to their stage.
        @Override
        public void onTaskStarted(Task<?> task, TaskStage.@Nullable Scope scope) {
            if (shouldShowTaskRow(task, scope)) {
                TaskRowUpdate pending = new TaskRowUpdate(this, task, scope);
                // Showing the indeterminate row must not delay the first progress report.
                pending.updates.accept(pending::start);
                running.put(task, pending);
            }
        }

        /// Submits the latest progress for a visible row to the JavaFX thread.
        @Override
        public void onTaskProgress(Task<?> task, double fraction) {
            @Nullable TaskRowUpdate pending = running.get(task);
            if (pending != null)
                pending.report(fraction);
        }

        /// Removes successful or cancelled tasks and retains failures.
        @Override
        public void onTaskFinished(Task<?> task, TaskStage.@Nullable Scope scope, @Nullable Throwable failure) {
            @Nullable TaskRowUpdate pending = running.remove(task);
            if (failure instanceof CancellationException)
                failure = null;
            if (pending == null) {
                if (failure == null || !shouldShowTaskRow(task, scope))
                    return;
                pending = new TaskRowUpdate(this, task, scope);
            }
            pending.finish(failure);
        }

        /// Applies both increments to the display row for this stage.
        @Override
        public void onStageProgress(TaskStage.Scope scope, int completedDelta, int totalDelta) {
            update(() -> stageNode(scope.stage()).addProgress(completedDelta, totalDelta));
        }
    }

    /// Tracks the display state and coalesced updates of one task row.
    ///
    /// Task rows are only materialized while their stage is expanded (or when they have no stage).
    /// While a stage is collapsed, this object retains the latest progress and any failure so the
    /// row can be created with up-to-date content when the stage expands.
    private final class TaskRowUpdate {
        /// Listener that owns this row update.
        private final TaskListListener owner;
        /// Title captured when the task is first reported.
        private final String title;
        /// Stage under which the row belongs.
        private final TaskStage.@Nullable Scope scope;
        /// Limits progress submissions independently of other rows.
        private final ProgressThrottle throttle = new ProgressThrottle();
        /// Applies only the latest pending row change on the JavaFX thread.
        private final InvocationDispatcher<Runnable> updates = InvocationDispatcher.runOn(this::update, Runnable::run);
        /// Whether the task reached a terminal state; read from worker and JavaFX threads.
        private volatile boolean finished;
        /// Failure retained on the row, or `null` on success or while the task is running.
        private @Nullable Throwable failure;
        /// Latest progress fraction, modified only on the JavaFX thread.
        private double fraction = ProgressIndicator.INDETERMINATE_PROGRESS;
        /// Displayed row, accessed only on the JavaFX thread, or `null` while hidden.
        private @Nullable ProgressListNode row;
        /// Stage row this task belongs to, resolved only on the JavaFX thread.
        private @Nullable StageNode stageNode;

        /// Captures the display details before the task body runs or its rejection is reported.
        TaskRowUpdate(TaskListListener owner, Task<?> task, TaskStage.@Nullable Scope scope) {
            this.owner = owner;
            this.title = I18n.translateTaskName(task);
            this.scope = scope;
        }

        /// Queues a change on the JavaFX thread while the owning listener is still attached.
        private void update(Runnable action) {
            Platform.runLater(() -> {
                if (listener == owner)
                    action.run();
            });
        }

        /// Registers this update with the stage row derived from its scope.
        @FXThread
        private void attach() {
            if (scope != null && stageNode == null) {
                StageNode node = stageNode(scope.stage());
                stageNode = node;
                node.taskRows.add(this);
            }
        }

        /// Creates the display row if the task is visible in the current expansion state.
        @FXThread
        private void showRow() {
            if (row != null)
                return;
            if (stageNode != null && !stageNode.isExpanded())
                return;

            ProgressListNode node = new ProgressListNode(this, title, stageNode);
            node.progress.set(failure != null ? 0.0 : fraction);
            if (failure != null)
                node.setThrowable(failure);
            row = node;

            if (stageNode != null)
                insertDetailRow(stageNode, node);
            else
                listView.getItems().add(0, node);
        }

        /// Creates this task's row while materializing an expanded stage.
        ///
        /// @return whether a row was inserted at the supplied index
        @FXThread
        private boolean materialize(StageNode node, int index) {
            if (row != null || (finished && failure == null))
                return false;

            ProgressListNode listNode = new ProgressListNode(this, title, node);
            listNode.progress.set(failure != null ? 0.0 : fraction);
            if (failure != null)
                listNode.setThrowable(failure);
            row = listNode;
            listView.getItems().add(index, listNode);
            return true;
        }

        /// Displays the initial row for a running task without disturbing a collapsed stage.
        @FXThread
        private void start() {
            if (finished)
                return;
            attach();
            showRow();
        }

        /// Clears the row reference after the owning stage removed it during a collapse.
        @FXThread
        private void detachRow() {
            row = null;
        }

        /// Removes the attached row, if any.
        @FXThread
        private void removeRow() {
            if (row != null) {
                ProgressListNode removed = row;
                row = null;
                listView.getItems().remove(removed);
            }
        }

        /// Coalesces accepted progress reports until the JavaFX thread consumes them.
        synchronized void report(double fraction) {
            if (!finished && throttle.shouldReport(fraction))
                updates.accept(() -> applyProgress(fraction));
        }

        /// Stores the latest fraction and updates the attached row when visible.
        @FXThread
        private void applyProgress(double fraction) {
            this.fraction = fraction;
            if (row != null && failure == null)
                row.progress.set(fraction);
        }

        /// Replaces any pending progress with the final display change.
        synchronized void finish(@Nullable Throwable failure) {
            this.failure = failure;
            finished = true;
            updates.accept(this::complete);
        }

        /// Retains a failure row or removes a successful task row.
        @FXThread
        private void complete() {
            @Nullable Throwable failure = this.failure;
            if (failure == null) {
                removeRow();
                if (stageNode != null)
                    stageNode.taskRows.remove(this);
                return;
            }
            attach();
            showRow();
            if (row != null)
                row.setThrowable(failure);
        }
    }

    private final class Cell extends ListCell<Node> {
        private static final double STATUS_ICON_SIZE = 14;
        private static final Insets PROGRESS_BAR_MARGIN = new Insets(2, 0, 0, 0);

        /// Root layout of this cell.
        private final BorderPane pane = new BorderPane();
        /// Leading status icon area of a stage row.
        private final StackPane left = new StackPane();
        /// Disclosure arrow shown only for stage rows.
        private final javafx.scene.Node expandArrow = SVG.KEYBOARD_ARROW_DOWN.createIcon(16);
        /// Leading icons for a stage row: disclosure arrow plus stage status.
        private final HBox stageLeading = new HBox(4, expandArrow, left);
        /// Row title label.
        private final Label title = new Label();
        /// Row message label, bound to a task row's message.
        private final Label message = new Label();
        /// Progress bar shown only for task rows.
        private final JFXProgressBar bar = new JFXProgressBar();

        /// Running disclosure arrow rotation, stopped when the cell is rebound to another row.
        private @Nullable RotateTransition arrowAnimation;
        /// Stage row this cell is currently bound to, cleared weakly.
        private @Nullable WeakReference<StageNode> prevStageNodeRef;
        /// Listener updating the leading status icon of a bound stage row.
        private @Nullable StatusChangeListener statusChangeListener;

        private Cell() {
            setPadding(new Insets(0, 0, 4, 0));

            prefWidthProperty().bind(cellWidth);

            FXUtils.setLimitHeight(left, STATUS_ICON_SIZE);
            FXUtils.setLimitWidth(left, STATUS_ICON_SIZE);

            stageLeading.setAlignment(Pos.CENTER_LEFT);
            BorderPane.setMargin(stageLeading, new Insets(0, 12, 0, 0));
            BorderPane.setAlignment(title, Pos.CENTER_LEFT);
            pane.setCenter(title);

            setOnMouseClicked(event -> {
                if (event.getButton() == MouseButton.PRIMARY && getItem() instanceof StageNode stageNode) {
                    toggleStage(stageNode);
                    animateExpandArrow(stageNode);
                    event.consume();
                }
            });

            DoubleBinding barWidth = Bindings.createDoubleBinding(() -> {
                Insets padding = pane.getPadding();
                Insets insets = pane.getInsets();
                return pane.getWidth() - padding.getLeft() - padding.getRight() - insets.getLeft() - insets.getRight();
            }, pane.paddingProperty(), pane.widthProperty());
            bar.minWidthProperty().bind(barWidth);
            bar.prefWidthProperty().bind(barWidth);
            bar.maxWidthProperty().bind(barWidth);
            BorderPane.setMargin(bar, PROGRESS_BAR_MARGIN);

            setGraphic(pane);
        }

        /// Replaces the leading status icon with the localized stage state.
        private void updateLeftIcon(StageNode.Status status) {
            left.getChildren().setAll(status.svg.createIcon(STATUS_ICON_SIZE));
        }

        /// Rotates the disclosure arrow immediately: down when expanded, right when collapsed.
        private void updateExpandArrow(StageNode stageNode) {
            expandArrow.setRotate(stageNode.isExpanded() ? 0 : -90);
        }

        /// Rotates the disclosure arrow with the stage transition instead of snapping it.
        private void animateExpandArrow(StageNode stageNode) {
            double targetAngle = stageNode.isExpanded() ? 0 : -90;
            if (!AnimationUtils.isAnimationEnabled()) {
                expandArrow.setRotate(targetAngle);
                return;
            }

            if (arrowAnimation != null)
                arrowAnimation.stop();
            arrowAnimation = new RotateTransition(ARROW_ROTATION_DURATION, expandArrow);
            arrowAnimation.setToAngle(targetAngle);
            arrowAnimation.setInterpolator(Motion.STANDARD);
            arrowAnimation.play();
        }

        @Override
        protected void updateItem(@Nullable Node item, boolean empty) {
            super.updateItem(item, empty);

            pane.paddingProperty().unbind();
            title.textProperty().unbind();
            message.textProperty().unbind();
            opacityProperty().unbind();
            translateYProperty().unbind();
            setOpacity(1);
            setTranslateY(0);
            if (arrowAnimation != null) {
                arrowAnimation.stop();
                arrowAnimation = null;
            }

            bar.setSmoothProgress(false);
            bar.progressProperty().unbind();
            if (prevStageNodeRef != null && statusChangeListener != null) {
                @Nullable StageNode prevStageNode = prevStageNodeRef.get();
                if (prevStageNode != null)
                    prevStageNode.status.removeListener(statusChangeListener);
            }

            if (item instanceof ProgressListNode progressListNode) {
                title.setText(progressListNode.title);
                message.textProperty().bind(progressListNode.message);
                bar.progressProperty().bind(progressListNode.progress);

                @Nullable StageNode stageNode = progressListNode.stageNode;
                if (stageNode != null) {
                    opacityProperty().bind(stageNode.detailOpacity);
                    translateYProperty().bind(
                            stageNode.detailOpacity.subtract(1).multiply(DETAIL_REVEAL_OFFSET));
                }

                pane.paddingProperty().bind(progressNodePadding);
                pane.setLeft(null);
                pane.setRight(message);
                pane.setBottom(bar);
                setCursor(Cursor.DEFAULT);
            } else if (item instanceof StageNode stageNode) {
                title.textProperty().bind(stageNode.title);
                message.setText("");
                bar.setProgress(ProgressIndicator.INDETERMINATE_PROGRESS);

                pane.setPadding(Insets.EMPTY);
                pane.setLeft(stageLeading);
                pane.setRight(message);
                pane.setBottom(null);
                setCursor(Cursor.HAND);

                updateLeftIcon(stageNode.status.get());
                updateExpandArrow(stageNode);
                if (statusChangeListener == null)
                    statusChangeListener = new StatusChangeListener(this);
                stageNode.status.addListener(statusChangeListener);
                prevStageNodeRef = new WeakReference<>(stageNode);
            } else { // item == null
                title.setText("");
                message.setText("");
                bar.setProgress(ProgressIndicator.INDETERMINATE_PROGRESS);
                pane.setPadding(Insets.EMPTY);
                pane.setLeft(null);
                pane.setRight(null);
                pane.setBottom(null);
                setCursor(Cursor.DEFAULT);
            }

            bar.setSmoothProgress(true);
        }
    }

    /// Updates a cell's status icon weakly as the bound stage changes state.
    private static final class StatusChangeListener implements ChangeListener<StageNode.Status>, WeakListener {

        /// Cell to update, held weakly so listeners do not prevent cell collection.
        private final WeakReference<Cell> cellRef;

        /// Creates a listener for the supplied cell.
        private StatusChangeListener(Cell cell) {
            this.cellRef = new WeakReference<>(cell);
        }

        @Override
        public boolean wasGarbageCollected() {
            return cellRef.get() == null;
        }

        @Override
        public void changed(ObservableValue<? extends StageNode.Status> observable,
                            StageNode.Status oldValue,
                            StageNode.Status newValue) {
            Cell cell = cellRef.get();
            if (cell == null) {
                if (observable != null)
                    observable.removeListener(this);
                return;
            }
            cell.updateLeftIcon(newValue);
        }
    }

    /// Marker type for rows displayed by the list.
    private static abstract class Node {

    }

    /// The visible state of a stage row.
    private static final class StageNode extends Node {
        /// Number of independent stages that have started on this row and have yet to finish.
        private int activeStageCount;

        /// Icon representing the aggregate state of this stage row.
        private enum Status {
            WAITING(SVG.MORE_HORIZ),
            RUNNING(SVG.ARROW_FORWARD),
            SUCCESS(SVG.CHECK),
            FAILED(SVG.CLOSE);

            /// Icon rendered for this status.
            private final SVG svg;

            /// Creates a status backed by the supplied icon.
            Status(SVG svg) {
                this.svg = svg;
            }
        }

        /// Current aggregate status of the stage row.
        private final ObjectProperty<Status> status = new SimpleObjectProperty<>(Status.WAITING);
        /// Localized title, including accumulated progress counts.
        private final StringProperty title = new SimpleStringProperty();
        /// Localized stage title without progress counts.
        private final String message;
        /// Whether this stage currently shows its individual task rows.
        private boolean expanded;
        /// Tasks whose rows belong to this stage, retained while the stage is collapsed.
        private final Set<TaskRowUpdate> taskRows = new LinkedHashSet<>();
        /// Opacity shared by this stage's detail rows while it animates between expanded and collapsed.
        private final DoubleProperty detailOpacity = new SimpleDoubleProperty(1);
        /// Running collapse animation that defers removing the detail rows, or `null` when idle.
        private @Nullable Timeline collapseAnimation;
        /// Number of completed items reported by stages sharing this row.
        private int count = 0;
        /// Number of total items reported by stages sharing this row.
        private int total = 0;

        /// Labels a progress row with the localized stage title.
        private StageNode(TaskStage stage) {
            message = I18n.translateTaskStage(stage);
            title.set(message);
            expanded = !isCollapsedByDefault(stage);
        }

        /// Returns whether this stage currently shows its detail rows.
        private boolean isExpanded() {
            return expanded;
        }

        /// Changes whether this stage shows its detail rows.
        private void setExpanded(boolean expanded) {
            this.expanded = expanded;
        }

        /// Stops a pending collapse so the still-attached detail rows stay visible.
        private void stopCollapseAnimation() {
            if (collapseAnimation != null) {
                collapseAnimation.stop();
                collapseAnimation = null;
            }
        }

        /// Marks an independent stage running, retaining any failure already reported on this row.
        private void begin() {
            activeStageCount++;
            if (status.get() != Status.FAILED)
                status.set(Status.RUNNING);
        }

        /// Records a failure immediately or marks the row successful after all its stages succeed.
        private void finish(boolean success) {
            activeStageCount--;
            if (!success)
                status.set(Status.FAILED);
            else if (activeStageCount == 0 && status.get() != Status.FAILED)
                status.set(Status.SUCCESS);
        }

        /// Accumulates progress from all stages sharing this row.
        private void addProgress(int completedDelta, int totalDelta) {
            count += completedDelta;
            total += totalDelta;
            title.setValue(total > 0
                    ? message + " - " + count + "/" + total
                    : message
            );
        }
    }

    /// The visible state of a running or retained failed task.
    private static final class ProgressListNode extends Node {
        /// Update that owns this row and retains its state while the row is hidden.
        private final TaskRowUpdate owner;
        /// The stage that owns this row, or `null` for a top-level row.
        private final @Nullable StageNode stageNode;
        /// The translated task name.
        private final String title;
        /// The failure message, initially empty.
        private final StringProperty message = new SimpleStringProperty("");
        /// The progress shown on this row, initially indeterminate.
        private final DoubleProperty progress = new SimpleDoubleProperty(ProgressIndicator.INDETERMINATE_PROGRESS);

        /// Creates a row with the task's display title.
        private ProgressListNode(TaskRowUpdate owner, String title, @Nullable StageNode stageNode) {
            this.owner = owner;
            this.title = title;
            this.stageNode = stageNode;
        }

        /// Retains the failure message on the row and resets its progress.
        public void setThrowable(Throwable throwable) {
            message.set(throwable.getLocalizedMessage());
            progress.set(0.);
        }
    }
}
