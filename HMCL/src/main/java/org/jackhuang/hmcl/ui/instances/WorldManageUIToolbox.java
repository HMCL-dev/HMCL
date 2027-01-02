// SPDX-FileCopyrightText: Copyright (C) 2025 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.instances;

import javafx.stage.FileChooser;
import org.jackhuang.hmcl.game.World;
import org.jackhuang.hmcl.game.WorldLockedException;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.ui.Controllers;
import org.jackhuang.hmcl.ui.construct.MessageDialogPane;
import org.jackhuang.hmcl.ui.construct.RequiredValidator;
import org.jackhuang.hmcl.ui.construct.Validator;
import org.jackhuang.hmcl.ui.wizard.SinglePageWizardProvider;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

@NotNullByDefault
public record WorldManageUIToolbox(World world) {
    /// Asks for confirmation and runs callbacks according to the deletion result.
    public void delete(Runnable onSuccess, @Nullable Runnable onFailure) {
        Controllers.confirm(
                i18n("button.remove.confirm"),
                i18n("world.delete"),
                () -> Task.runAsync(world::delete).whenCompleteAsync(Schedulers.javafx(), (@Nullable Void ignored, @Nullable Throwable exception) -> {
                    if (exception == null) {
                        onSuccess.run();
                        return;
                    }
                    if (onFailure != null)
                        onFailure.run();
                    if (exception instanceof WorldLockedException) {
                        Controllers.dialog(i18n("world.locked.failed"), null, MessageDialogPane.MessageType.WARNING);
                    } else {
                        Controllers.dialog(i18n("world.delete.failed", StringUtils.getStackTrace(exception)), null, MessageDialogPane.MessageType.WARNING);
                    }
                }).start(),
                null
        );
    }

    public void export() {
        FileChooser fileChooser = new FileChooser();
        fileChooser.setTitle(i18n("world.export.title"));
        fileChooser.getExtensionFilters().add(new FileChooser.ExtensionFilter(i18n("world"), "*.zip"));
        fileChooser.setInitialFileName(world.getWorldName() + ".zip");
        @Nullable Path file = Controllers.showSaveDialog(fileChooser);
        if (file == null) {
            return;
        }

        Controllers.getDecorator().startWizard(new SinglePageWizardProvider(controller -> new WorldExportPage(world, file, controller::onFinish)));
    }

    /// Prompts for a copy name and invokes the matching callback when the copy task finishes.
    public void copyWorld(@Nullable Runnable onSuccess, @Nullable Runnable onFailure) {
        Path worldPath = world.getFile();
        Controllers.prompt(i18n("world.duplicate.prompt"), (result, handler) -> {
            Path targetDir = worldPath.resolveSibling(result);
            if (Files.exists(targetDir)) {
                handler.reject(i18n("world.duplicate.failed.already_exists"));
                return;
            }

            Task.runAsync(Schedulers.io(), () -> world.copy(result)).whenCompleteAsync(Schedulers.javafx(), (@Nullable Void ignored, @Nullable Throwable throwable) -> {
                if (throwable == null) {
                    if (onSuccess != null)
                        onSuccess.run();
                    Controllers.showToast(i18n("world.duplicate.success.toast"));
                    handler.resolve();
                } else {
                    if (onFailure != null)
                        onFailure.run();
                    handler.reject(i18n(throwable instanceof WorldLockedException ? "world.locked.failed" : "world.duplicate.failed"));
                    LOG.warning("Failed to duplicate world " + world.getFile(), throwable);
                }
            }).start();
        }, "", new RequiredValidator(), new Validator(i18n("world.duplicate.failed.invalid_name"), FileUtils::isNameValid));
    }
}
