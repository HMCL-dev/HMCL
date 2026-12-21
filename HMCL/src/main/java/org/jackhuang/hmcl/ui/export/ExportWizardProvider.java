// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.export;

import javafx.scene.Node;
import org.jackhuang.hmcl.Metadata;
import org.jackhuang.hmcl.game.HMCLGameInstance;
import org.jackhuang.hmcl.modpack.ModAdviser;
import org.jackhuang.hmcl.modpack.ModpackArchive;
import org.jackhuang.hmcl.modpack.ModpackExportInfo;
import org.jackhuang.hmcl.modpack.mcbbs.McbbsModpackExportTask;
import org.jackhuang.hmcl.modpack.modrinth.ModrinthModpackExportTask;
import org.jackhuang.hmcl.modpack.server.ServerModpackExportTask;
import org.jackhuang.hmcl.setting.AuthlibInjectorServerList;
import org.jackhuang.hmcl.setting.FontManager;
import org.jackhuang.hmcl.setting.LauncherSettings;
import org.jackhuang.hmcl.setting.SettingsManager;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.ui.wizard.WizardController;
import org.jackhuang.hmcl.ui.wizard.WizardProvider;
import org.jackhuang.hmcl.util.SettingsMap;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.io.JarUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

import static org.jackhuang.hmcl.setting.SettingsManager.settings;
import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Collects export settings and creates a modpack, optionally bundled with the launcher.
@NotNullByDefault
public final class ExportWizardProvider implements WizardProvider {
    /// The instance selected when the wizard opened.
    private final HMCLGameInstance gameInstance;

    /// Creates an export wizard for the selected instance.
    public ExportWizardProvider(HMCLGameInstance gameInstance) {
        this.gameInstance = gameInstance;
    }

    /// {@inheritDoc}
    @Override
    public void start(SettingsMap settings) {
    }

    /// {@inheritDoc}
    @Override
    public Object finish(SettingsMap settings) {
        List<String> whitelist = Objects.requireNonNull(settings.get(ModpackFileSelectionPage.MODPACK_FILE_SELECTION));
        Path modpackFile = Objects.requireNonNull(settings.get(ModpackFileSelectionPage.MODPACK_FILE));
        ModpackExportInfo exportInfo = Objects.requireNonNull(settings.get(ModpackInfoPage.MODPACK_INFO));
        exportInfo.setWhitelist(whitelist);
        String modpackType = Objects.requireNonNull(settings.get(ModpackTypeSelectionPage.MODPACK_TYPE));

        settings.put("title", i18n("install.modpack.export", exportInfo.getName()));
        return exportWithLauncher(modpackType, exportInfo, modpackFile);
    }

    /// Writes a standalone pack or wraps the completed pack in a launcher archive.
    private Task<?> exportWithLauncher(String modpackType, ModpackExportInfo exportInfo, Path modpackFile) {
        @Nullable Path launcherJar = JarUtils.thisJarPath();
        if (!exportInfo.isPackWithLauncher() || launcherJar == null)
            return Task.composeAsync(() -> createExportTask(resolveCurrentGameInstance(), modpackType, exportInfo, modpackFile));

        Task<Path> tempModpack = Task.supplyAsync(() -> Files.createTempFile("hmcl", ".zip"));
        Task<?> export = tempModpack.thenComposeAsync(path -> {
            HMCLGameInstance instance = resolveCurrentGameInstance();
            excludeBundle(instance.getRunDirectory(), modpackFile, exportInfo.getWhitelist());
            return createExportTask(instance, modpackType, exportInfo, path);
        });
        return new Task<@Nullable Void>() {
            {
                setSignificance(Task.Significance.MODERATE);
            }

            /// Exports the inner pack before opening the launcher archive.
            @Override
            public @Unmodifiable List<Task<?>> getDependents() {
                return List.of(export);
            }

            /// Bundles the exported pack with the launcher, selected settings, and fonts.
            @Override
            public void execute() throws Exception {
                ModpackArchive.write(this::isExecutionCancelled, modpackFile, (zip, ignored) -> {
                    LauncherSettings exported = new LauncherSettings();
                    LauncherSettings current = settings();

                    exported.versionListSourceProperty().set(current.versionListSourceProperty().get());
                    exported.fileDownloadSourceProperty().set(current.fileDownloadSourceProperty().get());
                    exported.preferredLoginTypeProperty().set(current.preferredLoginTypeProperty().get());

                    zip.putTextFile(exported.toJson(), ".hmcl/config/launcher-settings.json");
                    AuthlibInjectorServerList exportedServers = new AuthlibInjectorServerList();
                    exportedServers.getServers().setAll(SettingsManager.getAuthlibInjectorServers());
                    zip.putTextFile(
                            JsonUtils.GSON.toJson(exportedServers, AuthlibInjectorServerList.class),
                            ".hmcl/config/authlib-injector-servers.json");

                    // Bundled package under .hmcl/modpack/ (not the process workdir).
                    String packageName = ModpackTypeSelectionPage.MODPACK_TYPE_MODRINTH.equals(modpackType)
                            ? "modpack.mrpack"
                            : "modpack.zip";
                    zip.putFile(tempModpack.getResult(), ".hmcl/" + Metadata.BUNDLED_MODPACK_DIRECTORY_NAME + "/" + packageName);

                    for (String extension : FontManager.FONT_EXTENSIONS) {
                        String fileName = "font." + extension;
                        Path font = Metadata.HMCL_LOCAL_HOME.resolve(fileName);
                        if (!Files.isRegularFile(font))
                            font = Metadata.CURRENT_DIRECTORY.resolve(fileName);
                        if (Files.isRegularFile(font))
                            zip.putFile(font, ".hmcl/" + fileName);
                    }

                    zip.putFile(launcherJar, launcherJar.getFileName().toString());
                });
            }
        }.whenComplete((ignored, failure) -> {
            @Nullable Path path = tempModpack.getResult();
            if (path != null) {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    LOG.warning("Failed to delete temporary modpack " + path, e);
                }
            }
        });
    }

    /// Removes the outer archive from the inner pack's selection if it lies in the input tree.
    private static void excludeBundle(Path runDirectory, Path bundle, List<String> selection) {
        Path root = runDirectory.toAbsolutePath().normalize();
        Path output = bundle.toAbsolutePath().normalize();
        if (output.startsWith(root)) {
            selection.removeIf(name -> root.resolve(name).equals(output));
            // An empty whitelist accepts all files. Keep only the root if no entries remain.
            if (selection.isEmpty())
                selection.add("");
        }
    }

    /// Selects the exporter for the instance snapshot resolved at execution time.
    private static Task<@Nullable Void> createExportTask(HMCLGameInstance instance, String modpackType,
                                                        ModpackExportInfo exportInfo, Path destination) {
        return switch (modpackType) {
            case ModpackTypeSelectionPage.MODPACK_TYPE_MCBBS -> new McbbsModpackExportTask(instance, exportInfo, destination);
            case ModpackTypeSelectionPage.MODPACK_TYPE_SERVER -> new ServerModpackExportTask(instance, exportInfo, destination);
            case ModpackTypeSelectionPage.MODPACK_TYPE_MODRINTH -> new ModrinthModpackExportTask(instance, exportInfo, destination);
            default -> throw new IllegalStateException("Unrecognized modpack type " + modpackType);
        };
    }

    /// Returns the current registered snapshot for the instance selected by this wizard.
    ///
    /// @return the current registered instance
    private HMCLGameInstance resolveCurrentGameInstance() {
        return gameInstance.getRepository().getInstance(gameInstance.getId());
    }

    /// {@inheritDoc}
    @Override
    public Node createPage(WizardController controller, int step, SettingsMap settings) {
        return switch (step) {
            case 0 -> new ModpackTypeSelectionPage(controller);
            case 1 -> new ModpackInfoPage(controller, gameInstance);
            case 2 -> new ModpackFileSelectionPage(controller, gameInstance, ModAdviser::suggestMod);
            default -> throw new IllegalArgumentException("step");
        };
    }

    /// {@inheritDoc}
    @Override
    public boolean cancel() {
        return true;
    }
}
