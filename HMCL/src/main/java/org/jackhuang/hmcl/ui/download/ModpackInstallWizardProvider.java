// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.download;

import javafx.scene.Node;
import org.jackhuang.hmcl.game.*;
import org.jackhuang.hmcl.modpack.MismatchedModpackTypeException;
import org.jackhuang.hmcl.modpack.Modpack;
import org.jackhuang.hmcl.modpack.ModpackCompletionException;
import org.jackhuang.hmcl.modpack.UnsupportedModpackException;
import org.jackhuang.hmcl.modpack.server.ServerModpackManifest;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskStage;
import org.jackhuang.hmcl.ui.Controllers;
import org.jackhuang.hmcl.ui.construct.MessageDialogPane.MessageType;
import org.jackhuang.hmcl.ui.wizard.WizardController;
import org.jackhuang.hmcl.ui.wizard.WizardProvider;
import org.jackhuang.hmcl.util.SettingsMap;
import org.jackhuang.hmcl.util.StringUtils;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

import static org.jackhuang.hmcl.util.i18n.I18n.i18n;

public final class ModpackInstallWizardProvider implements WizardProvider {
    private final HMCLGameRepository repository;
    private final Path file;
    private final @Nullable GameInstanceID updateInstanceId;
    private @Nullable Consumer<GameInstanceID> onInstanceRenamed;
    private String iconUrl;
    private boolean hasSource;

    public ModpackInstallWizardProvider(HMCLGameRepository repository) {
        this(repository, null, null);
    }

    public ModpackInstallWizardProvider(HMCLGameRepository repository, Path modpackFile) {
        this(repository, modpackFile, null);
    }

    public ModpackInstallWizardProvider(HMCLGameRepository repository, GameInstanceID updateInstanceId) {
        this(repository, null, updateInstanceId);
    }

    public ModpackInstallWizardProvider(HMCLGameRepository repository, @Nullable Path modpackFile, @Nullable GameInstanceID updateInstanceId) {
        this.repository = repository;
        this.file = modpackFile;
        this.updateInstanceId = updateInstanceId;
    }

    public void setIconUrl(String iconUrl) {
        this.iconUrl = iconUrl;
    }

    public void setOnInstanceRenamed(@Nullable Consumer<GameInstanceID> onInstanceRenamed) {
        this.onInstanceRenamed = onInstanceRenamed;
    }

    @Override
    public void start(SettingsMap settings) {
        if (file != null)
            settings.put(LocalModpackPage.MODPACK_FILE, file);
        if (updateInstanceId != null)
            settings.put(LocalModpackPage.MODPACK_NAME, updateInstanceId.toString());
        if (StringUtils.isNotBlank(iconUrl))
            settings.put(LocalModpackPage.MODPACK_ICON_URL, iconUrl);
        settings.put(ModpackPage.GAME_DIRECTORY, repository.getGameDirectory());
        settings.put(ModpackPage.REPOSITORY, repository);
        hasSource = settings.containsKey(LocalModpackPage.MODPACK_FILE) || settings.containsKey(RemoteModpackPage.MODPACK_SERVER_MANIFEST);
    }

    private Task<?> selectInstanceAfterInstall(Task<?> installTask, GameInstanceID instanceId) {
        return installTask.whenCompleteAsync(Schedulers.javafx(), (ignored, failure) -> {
            if (failure == null || (failure instanceof ModpackCompletionException && !(failure.getCause() instanceof FileNotFoundException)))
                repository.setSelectedInstance(repository.getInstance(instanceId));
        });
    }

    private Task<?> finishModpackInstallingAsync(SettingsMap settings) {
        Path selected = settings.get(LocalModpackPage.MODPACK_FILE);
        ServerModpackManifest serverModpackManifest = settings.get(RemoteModpackPage.MODPACK_SERVER_MANIFEST);
        Modpack modpack = settings.get(LocalModpackPage.MODPACK_MANIFEST);
        String name = settings.get(LocalModpackPage.MODPACK_NAME);
        String iconUrl = settings.get(LocalModpackPage.MODPACK_ICON_URL);
        boolean isManuallyCreated = settings.getOrDefault(LocalModpackPage.MODPACK_MANUALLY_CREATED, false);
        var excludedFiles = settings.get(LocalModpackPage.MODPACK_EXCLUDED_FILES);

        if (isManuallyCreated) {
            return ModpackHelper.getInstallManuallyCreatedModpackTask(selected, name);
        }

        if ((selected == null && serverModpackManifest == null) || modpack == null || name == null) return null;

        if (updateInstanceId != null) {
            try {
                Task<?> updateTask;
                if (serverModpackManifest != null) {
                    updateTask = ModpackHelper.getUpdateTask(repository, serverModpackManifest, updateInstanceId,
                            ModpackHelper.readModpackConfiguration(repository.getLayout().getModpackConfigurationFile(updateInstanceId)));
                } else {
                    updateTask = ModpackHelper.getUpdateTask(repository, selected, updateInstanceId,
                            ModpackHelper.readModpackConfiguration(repository.getLayout().getModpackConfigurationFile(updateInstanceId)), excludedFiles);
                }
                return renameInstanceAfterUpdate(updateTask, new GameInstanceID(name));
            } catch (UnsupportedModpackException | ManuallyCreatedModpackException e) {
                Controllers.dialog(i18n("modpack.unsupported"), i18n("message.error"), MessageType.ERROR);
            } catch (MismatchedModpackTypeException e) {
                Controllers.dialog(i18n("modpack.mismatched_type", e.getRequired(), e.getFound()), i18n("message.error"), MessageType.ERROR);
            } catch (IOException e) {
                Controllers.dialog(i18n("modpack.invalid"), i18n("message.error"), MessageType.ERROR);
            }
            return null;
        } else {
            GameInstanceID instanceId = new GameInstanceID(name);
            if (serverModpackManifest != null) {
                return selectInstanceAfterInstall(ModpackHelper.getInstallTask(repository, serverModpackManifest, instanceId, modpack), instanceId);
            } else {
                return selectInstanceAfterInstall(ModpackHelper.getInstallTask(repository, selected, instanceId, modpack, iconUrl, excludedFiles), instanceId);
            }
        }
    }

    /// Renames the updated instance after the update succeeds.
    ///
    /// The stage rows of the update task are carried over to the wrapper, which would otherwise
    /// lose them.
    ///
    /// @param updateTask the update task to run before the rename
    /// @param targetId the name chosen in the wizard
    /// @return the update task followed by the rename, or the bare update task when the name is unchanged
    private Task<?> renameInstanceAfterUpdate(Task<?> updateTask, GameInstanceID targetId) {
        @Nullable GameInstanceID updatingId = updateInstanceId;
        if (updatingId == null || updatingId.equals(targetId))
            return updateTask;

        @Unmodifiable List<TaskStage.Hint> hints = updateTask.getStageHints();

        Task<@Nullable Void> renameTask = Task.runAsync(Schedulers.io(), () -> {
            if (!repository.renameInstance(updatingId, targetId))
                throw new IOException("Failed to rename instance " + updatingId + " to " + targetId);
        }).thenCompose(repository.refreshAsync())
                .thenRunAsync(Schedulers.javafx(), () -> {
                    @Nullable Consumer<GameInstanceID> callback = onInstanceRenamed;
                    if (callback != null)
                        callback.accept(targetId);

                    @Nullable HMCLGameInstance renamed = repository.findInstance(targetId);
                    if (renamed != null)
                        repository.setSelectedInstance(renamed);
                });

        Task<?> result = updateTask.thenCompose(renameTask);
        return hints.isEmpty() ? result : result.withStageHints(hints);
    }

    @Override
    public Object finish(SettingsMap settings) {
        String name = settings.get(LocalModpackPage.MODPACK_NAME);
        String successMessage = i18n(updateInstanceId != null ? "instance.update.success" : "install.success");
        settings.put("title", updateInstanceId != null
                ? i18n("instance.update.installation", name)
                : i18n("install.modpack.installation", name));
        settings.put("success_message", successMessage);
        settings.put(FailureCallback.KEY, (ignored, exception, next) -> {
            if (exception instanceof ModpackCompletionException) {
                if (exception.getCause() instanceof FileNotFoundException) {
                    Controllers.dialog(i18n("modpack.type.curse.not_found"), i18n("install.failed"), MessageType.ERROR, next);
                } else {
                    Controllers.dialog(successMessage, successMessage, MessageType.SUCCESS, next);
                }
            } else {
                UpdateInstallerWizardProvider.alertFailureMessage(exception, next);
            }
        });

        return finishModpackInstallingAsync(settings);
    }

    private static Node createModpackInstallPage(WizardController controller) {
        if (controller.getSettings().containsKey(LocalModpackPage.MODPACK_FILE))
            return new LocalModpackPage(controller);
        else if (controller.getSettings().containsKey(RemoteModpackPage.MODPACK_SERVER_MANIFEST))
            return new RemoteModpackPage(controller);
        else
            throw new IllegalArgumentException();
    }

    @Override
    public Node createPage(WizardController controller, int step, SettingsMap settings) {
        if (hasSource) {
            return switch (step) {
                case 0 -> createModpackInstallPage(controller);
                default -> throw new IllegalStateException(
                        "error step " + step + ", settings: " + settings + ", pages: " + controller.getPages());
            };
        } else {
            return switch (step) {
                case 0 -> new ModpackSelectionPage(controller);
                case 1 -> createModpackInstallPage(controller);
                default -> throw new IllegalStateException(
                        "error step " + step + ", settings: " + settings + ", pages: " + controller.getPages());
            };
        }
    }

    @Override
    public boolean cancel() {
        return true;
    }
}
