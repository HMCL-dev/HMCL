// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.construct;

import com.jfoenix.controls.JFXListView;
import com.jfoenix.controls.JFXProgressBar;
import javafx.application.Platform;
import javafx.beans.WeakListener;
import javafx.beans.binding.Bindings;
import javafx.beans.binding.DoubleBinding;
import javafx.beans.property.*;
import javafx.beans.value.ChangeListener;
import javafx.beans.value.ObservableValue;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.StackPane;
import org.jackhuang.hmcl.download.InstallStage;
import org.jackhuang.hmcl.download.game.GameInstallTask;
import org.jackhuang.hmcl.game.GameComponentType;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutor;
import org.jackhuang.hmcl.task.TaskListener;
import org.jackhuang.hmcl.task.TaskStage;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.SVG;
import org.jackhuang.hmcl.util.FXThread;
import org.jackhuang.hmcl.util.InvocationDispatcher;
import org.jackhuang.hmcl.util.ProgressThrottle;
import org.jackhuang.hmcl.util.i18n.I18n;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/// Displays running tasks, retained failures, and stages reported by a task executor.
public final class TaskListPane extends StackPane {
    private static final Insets DEFAULT_PROGRESS_NODE_PADDING = new Insets(0, 0, 4, 0);
    private static final Insets STAGED_PROGRESS_NODE_PADDING = new Insets(0, 0, 4, 26);

    private final JFXListView<Node> listView = new JFXListView<>();
    /// Only updates from the most recently attached executor may change the display.
    private @Nullable TaskListener listener;

    /// Maps each stage to the first row assigned to it in this execution.
    private final Map<TaskStage, StageNode> stageNodes = new HashMap<>();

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

    /// Displays stages, tasks and counters reported by the supplied executor.
    @FXThread
    public void setExecutor(TaskExecutor executor) {
        listener = new TaskListener() {
            /// Displayable tasks that can still receive progress from workers.
            private final Map<Task<?>, TaskRowUpdate> running = new ConcurrentHashMap<>();

            /// Creates the display row only when the JavaFX thread needs it.
            private final class TaskRowUpdate {
                /// Title captured when the task is first reported.
                private final String title;
                /// Stage under which the row belongs.
                private final @Nullable TaskStage stage;
                /// Limits progress submissions independently of other rows.
                private final ProgressThrottle throttle = new ProgressThrottle();
                /// Applies only the latest pending row change on the JavaFX thread.
                private final InvocationDispatcher<Runnable> updates = InvocationDispatcher.runOn(action -> update(action), Runnable::run);
                /// Displayed row, accessed only on the JavaFX thread.
                private @Nullable ProgressListNode row;
                /// Prevents a worker holding this row from replacing its final update.
                private boolean finished;

                /// Captures the display details before the task body runs.
                TaskRowUpdate(Task<?> task, @Nullable TaskStage stage) {
                    this.title = I18n.translateTaskName(task);
                    this.stage = stage;
                }

                /// Returns the displayed row, adding it on first use.
                @FXThread
                private ProgressListNode show() {
                    if (row == null) {
                        row = new ProgressListNode(title);
                        int index = stage == null ? 0 : listView.getItems().indexOf(stageNode(stage)) + 1;
                        listView.getItems().add(index, row);
                    }
                    return row;
                }

                /// Coalesces accepted progress reports until the JavaFX thread consumes them.
                synchronized void report(double fraction) {
                    if (!finished && throttle.shouldReport(fraction))
                        updates.accept(() -> show().progress.set(fraction));
                }

                /// Replaces any pending progress with the final display change.
                synchronized void finish(@Nullable Throwable failure) {
                    finished = true;
                    updates.accept(() -> {
                        if (failure != null)
                            show().setThrowable(failure);
                        else if (row != null)
                            listView.getItems().remove(row);
                    });
                }
            }

            /// Queues a change on the JavaFX thread while this executor is attached.
            private void update(Runnable action) {
                Platform.runLater(() -> {
                    if (listener == this)
                        action.run();
                });
            }

            /// {@inheritDoc}
            @Override
            public void onStart() {
                update(() -> {
                    stageNodes.clear();
                    listView.getItems().clear();
                    progressNodePadding.set(DEFAULT_PROGRESS_NODE_PADDING);
                });
            }

            /// {@inheritDoc}
            @Override
            public void onReady(Task<?> task) {
                @Unmodifiable List<TaskStage.Hint> hints = task.getStageHints();
                @Nullable TaskStage stage = task.getStage();
                if (!hints.isEmpty() || stage != null) {
                    update(() -> {
                        declareStages(hints);
                        if (stage != null)
                            stageNode(stage).begin();
                    });
                }
            }

            /// {@inheritDoc}
            @Override
            public void onRunning(Task<?> task) {
                if (!task.getSignificance().shouldShow())
                    return;

                @Nullable TaskStage stage = task.getInheritedStage();
                if (task instanceof GameInstallTask && stage instanceof InstallStage.Component component
                        && component.type() == GameComponentType.GAME)
                    return;

                TaskRowUpdate pending = new TaskRowUpdate(task, stage);
                // Showing the indeterminate row must not delay the first progress report.
                pending.updates.accept(pending::show);
                running.put(task, pending);
            }

            /// Routes progress to the corresponding row's throttle.
            @Override
            public void onTaskProgress(Task<?> task, double fraction) {
                @Nullable TaskRowUpdate pending = running.get(task);
                if (pending != null)
                    pending.report(fraction);
            }

            /// {@inheritDoc}
            @Override
            public void onFinished(Task<?> task) {
                finish(task, null);
            }

            /// {@inheritDoc}
            @Override
            public void onFailed(Task<?> task, Throwable throwable) {
                finish(task, throwable);
            }

            /// Removes successful rows, retains failures and updates the task's declared stage.
            private void finish(Task<?> task, @Nullable Throwable failure) {
                @Nullable TaskRowUpdate pending = running.remove(task);
                if (pending != null)
                    pending.finish(failure);

                @Nullable TaskStage stage = task.getStage();
                if (stage != null) {
                    update(() -> {
                        @Nullable StageNode node = stageNodes.get(stage);
                        if (node != null) {
                            if (failure == null)
                                node.succeed();
                            else
                                node.fail();
                        }
                    });
                }
            }

            /// Applies both increments to the display row for this stage.
            @Override
            public void onStageProgress(TaskStage stage, int completedDelta, int totalDelta) {
                update(() -> stageNode(stage).addProgress(completedDelta, totalDelta));
            }
        };
        executor.addTaskListener(listener);
    }

    private final class Cell extends ListCell<Node> {
        private static final double STATUS_ICON_SIZE = 14;
        private static final Insets PROGRESS_BAR_MARGIN = new Insets(2, 0, 0, 0);

        private final BorderPane pane = new BorderPane();
        private final StackPane left = new StackPane();
        private final Label title = new Label();
        private final Label message = new Label();
        private final JFXProgressBar bar = new JFXProgressBar();

        private WeakReference<StageNode> prevStageNodeRef;
        private StatusChangeListener statusChangeListener;

        private Cell() {
            setPadding(new Insets(0, 0, 4, 0));

            prefWidthProperty().bind(cellWidth);

            FXUtils.setLimitHeight(left, STATUS_ICON_SIZE);
            FXUtils.setLimitWidth(left, STATUS_ICON_SIZE);

            BorderPane.setAlignment(left, Pos.CENTER_LEFT);
            BorderPane.setMargin(left, new Insets(0, 12, 0, 0));
            BorderPane.setAlignment(title, Pos.CENTER_LEFT);
            pane.setCenter(title);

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

        private void updateLeftIcon(StageNode.Status status) {
            left.getChildren().setAll(status.svg.createIcon(STATUS_ICON_SIZE));
        }

        @Override
        protected void updateItem(Node item, boolean empty) {
            super.updateItem(item, empty);

            pane.paddingProperty().unbind();
            title.textProperty().unbind();
            message.textProperty().unbind();

            bar.setSmoothProgress(false);
            bar.progressProperty().unbind();
            StageNode prevStageNode;
            if (prevStageNodeRef != null && (prevStageNode = prevStageNodeRef.get()) != null)
                prevStageNode.status.removeListener(statusChangeListener);

            if (item instanceof ProgressListNode progressListNode) {
                title.setText(progressListNode.title);
                message.textProperty().bind(progressListNode.message);
                bar.progressProperty().bind(progressListNode.progress);

                pane.paddingProperty().bind(progressNodePadding);
                pane.setLeft(null);
                pane.setRight(message);
                pane.setBottom(bar);
            } else if (item instanceof StageNode stageNode) {
                title.textProperty().bind(stageNode.title);
                message.setText("");
                bar.setProgress(ProgressIndicator.INDETERMINATE_PROGRESS);

                pane.setPadding(Insets.EMPTY);
                pane.setLeft(left);
                pane.setRight(message);
                pane.setBottom(null);

                updateLeftIcon(stageNode.status.get());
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
            }

            bar.setSmoothProgress(true);
        }
    }

    private static final class StatusChangeListener implements ChangeListener<StageNode.Status>, WeakListener {

        private final WeakReference<Cell> cellRef;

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

    private static abstract class Node {

    }

    private static final class StageNode extends Node {
        private int runningTasksCount = 0;

        private enum Status {
            WAITING(SVG.MORE_HORIZ),
            RUNNING(SVG.ARROW_FORWARD),
            SUCCESS(SVG.CHECK),
            FAILED(SVG.CLOSE);

            private final SVG svg;

            Status(SVG svg) {
                this.svg = svg;
            }
        }

        private final ObjectProperty<Status> status = new SimpleObjectProperty<>(Status.WAITING);
        private final StringProperty title = new SimpleStringProperty();
        private final String message;
        private int count = 0;
        private int total = 0;

        /// Labels a progress row with the localized stage title.
        private StageNode(TaskStage stage) {
            message = I18n.translateTaskStage(stage);
            title.set(message);
        }

        private void begin() {
            runningTasksCount++;
            if (status.get() == Status.WAITING || status.get() == Status.SUCCESS) {
                status.set(Status.RUNNING);
            }
        }

        /// Completes a row once all its tasks succeed, retaining any earlier failure.
        public void succeed() {
            runningTasksCount = Math.max(0, runningTasksCount - 1);

            if (runningTasksCount == 0 && status.get() != Status.FAILED) {
                status.set(Status.SUCCESS);
            }
        }

        public void fail() {
            runningTasksCount = Math.max(0, runningTasksCount - 1);
            status.set(Status.FAILED);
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

    /// The visible state of a running or failed task.
    private static final class ProgressListNode extends Node {
        /// The translated task name.
        private final String title;
        /// The failure message, initially empty.
        private final StringProperty message = new SimpleStringProperty("");
        /// The progress shown on this row, initially indeterminate.
        private final DoubleProperty progress = new SimpleDoubleProperty(ProgressIndicator.INDETERMINATE_PROGRESS);

        /// Creates a row with the task's display title.
        private ProgressListNode(String title) {
            this.title = title;
        }

        /// Retains the failure message on the row and resets its progress.
        public void setThrowable(Throwable throwable) {
            message.set(throwable.getLocalizedMessage());
            progress.set(0.);
        }
    }
}
