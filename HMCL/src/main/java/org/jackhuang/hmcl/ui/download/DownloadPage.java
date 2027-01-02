// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.download;

import com.jfoenix.controls.JFXButton;
import javafx.beans.property.ReadOnlyObjectProperty;
import javafx.beans.property.ReadOnlyObjectWrapper;
import javafx.scene.Node;
import org.jackhuang.hmcl.addon.RemoteAddon;
import org.jackhuang.hmcl.addon.repository.CurseForgeRemoteAddonRepository;
import org.jackhuang.hmcl.download.*;
import org.jackhuang.hmcl.download.game.GameRemoteVersion;
import org.jackhuang.hmcl.game.GameComponentType;
import org.jackhuang.hmcl.game.GameInstanceID;
import org.jackhuang.hmcl.game.HMCLDependencyManager;
import org.jackhuang.hmcl.game.HMCLGameBuilder;
import org.jackhuang.hmcl.game.HMCLGameInstance;
import org.jackhuang.hmcl.game.HMCLGameRepository;
import org.jackhuang.hmcl.setting.DownloadProviders;
import org.jackhuang.hmcl.setting.GameDirectoryManager;
import org.jackhuang.hmcl.task.FileDownloadTask;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskStage;
import org.jackhuang.hmcl.ui.Controllers;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.SVG;
import org.jackhuang.hmcl.ui.WeakListenerHolder;
import org.jackhuang.hmcl.ui.animation.TransitionPane;
import org.jackhuang.hmcl.ui.construct.MessageDialogPane;
import org.jackhuang.hmcl.ui.construct.TabController;
import org.jackhuang.hmcl.ui.construct.TabItem;
import org.jackhuang.hmcl.ui.construct.Validator;
import org.jackhuang.hmcl.ui.decorator.DecoratorAnimatedPage;
import org.jackhuang.hmcl.ui.decorator.DecoratorPage;
import org.jackhuang.hmcl.ui.instances.DownloadListPage;
import org.jackhuang.hmcl.ui.instances.HMCLLocalizedDownloadListPage;
import org.jackhuang.hmcl.ui.instances.Instances;
import org.jackhuang.hmcl.ui.wizard.Navigation;
import org.jackhuang.hmcl.ui.wizard.WizardController;
import org.jackhuang.hmcl.ui.wizard.WizardProvider;
import org.jackhuang.hmcl.util.FileNameSet;
import org.jackhuang.hmcl.util.SettingsMap;
import org.jackhuang.hmcl.util.TaskCancellationAction;
import org.jackhuang.hmcl.util.i18n.I18n;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.versioning.GameVersionNumber;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.jackhuang.hmcl.ui.FXUtils.runInFX;
import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Provides game installation and addon downloads for the selected game directory.
public class DownloadPage extends DecoratorAnimatedPage implements DecoratorPage {

    /// Installs addons by project type and starts a new installation for modpacks.
    public static final DownloadCallback DEFAULT_CALLBACK = (downloadProvider, repository, instanceId, addon, file) ->
            download(null, downloadProvider, repository, instanceId, addon, file);

    private final ReadOnlyObjectWrapper<DecoratorPage.State> state = new ReadOnlyObjectWrapper<>(DecoratorPage.State.fromTitle(i18n("download"), -1));
    /// Manages tab selection and content transitions independently of the sidebar.
    private final TabController tabController;
    /// The tab for choosing a game version to install.
    private final TabItem<VersionsPage> newGameTab;
    /// The tab for browsing and importing modpacks.
    private final TabItem<DownloadListPage> modpackTab;
    /// The tab for browsing downloadable mods.
    private final TabItem<DownloadListPage> modTab;
    /// The tab for browsing downloadable resource packs.
    private final TabItem<DownloadListPage> resourcePackTab;
    /// The tab for browsing downloadable shader packs.
    private final TabItem<DownloadListPage> shaderTab;
    /// The tab for browsing downloadable worlds.
    private final TabItem<DownloadListPage> worldTab;
    private final TransitionPane transitionPane = new TransitionPane();
    private final DownloadNavigator versionPageNavigator = new DownloadNavigator();

    private WeakListenerHolder listenerHolder;

    /// Creates the download tabs and fills the shared navigation sidebar.
    public DownloadPage() {
        this(DEFAULT_CALLBACK);
    }

    /// Creates download tabs that share the given installation callback, including for dependencies.
    public DownloadPage(DownloadCallback callback) {
        this.newGameTab = new TabItem<>(() -> new VersionsPage(
                versionPageNavigator,
                i18n("install.installer.choose", i18n("install.installer.game")),
                GameVersionNumber.unknown(),
                DownloadProviders.getDownloadProvider(),
                GameComponentType.GAME, versionPageNavigator::onGameSelected));
        this.modpackTab = newDownloadListTab(() -> {
            DownloadListPage page = HMCLLocalizedDownloadListPage.ofModPack(callback, false);

            JFXButton installLocalModpackButton = FXUtils.newRaisedButton(i18n("install.modpack"));
            installLocalModpackButton.setOnAction(e -> Instances.importModpack());

            page.getActions().add(installLocalModpackButton);
            return page;
        });
        this.modTab = newDownloadListTab(() -> HMCLLocalizedDownloadListPage.ofMod(callback, true));
        this.resourcePackTab = newDownloadListTab(() -> HMCLLocalizedDownloadListPage.ofResourcePack(callback, true));
        this.shaderTab = newDownloadListTab(() -> HMCLLocalizedDownloadListPage.ofShaderPack(callback, true));
        this.worldTab = newDownloadListTab(() -> new DownloadListPage(RemoteAddon.Type.WORLD, CurseForgeRemoteAddonRepository.getInstance(), callback, false));

        this.tabController = new TabController(transitionPane,
                newGameTab,
                modpackTab,
                modTab,
                resourcePackTab,
                shaderTab,
                worldTab
        );

        GameDirectoryManager.registerVersionsListener(this::loadVersions);

        tabController.selectTab(newGameTab);

        getSidebar()
                .startCategory(i18n("download.game").toUpperCase(Locale.ROOT))
                .addNavigationDrawerTab(tabController, newGameTab, i18n("game"), SVG.STADIA_CONTROLLER, SVG.STADIA_CONTROLLER_FILL)
                .addNavigationDrawerTab(tabController, modpackTab, i18n("modpack"), SVG.PACKAGE2, SVG.PACKAGE2_FILL)
                .startCategory(i18n("download.content").toUpperCase(Locale.ROOT))
                .addNavigationDrawerTab(tabController, modTab, i18n("mods"), SVG.EXTENSION, SVG.EXTENSION_FILL)
                .addNavigationDrawerTab(tabController, resourcePackTab, i18n("resourcepack"), SVG.TEXTURE)
                .addNavigationDrawerTab(tabController, shaderTab, i18n("download.shader"), SVG.WB_SUNNY, SVG.WB_SUNNY_FILL)
                .addNavigationDrawerTab(tabController, worldTab, i18n("world"), SVG.PUBLIC);

        setContent(transitionPane);
    }

    private static TabItem<DownloadListPage> newDownloadListTab(Supplier<DownloadListPage> pageSupplier) {
        return new TabItem<>(() -> {
            DownloadListPage page = pageSupplier.get();
            page.loadInstance(HMCLGameInstance.Optional.empty(GameDirectoryManager.getSelectedRepository()));
            return page;
        });
    }

    /// Returns the subdirectory of the run directory for this project, or `null` if it
    /// requires the modpack installer or can only be saved to a user-selected location.
    static @Nullable String getDownloadDirectory(RemoteAddon addon) {
        RemoteAddon.@Nullable Type type = addon.type();
        if (type == null) return null;
        return switch (type) {
            case MOD -> "mods";
            case RESOURCE_PACK -> "resourcepacks";
            case SHADER_PACK -> "shaderpacks";
            case MODPACK, WORLD, CUSTOMIZATION -> null;
        };
    }

    /// Returns whether the project can be installed directly from its download page.
    public static boolean canDownload(RemoteAddon addon) {
        return addon.type() == RemoteAddon.Type.MODPACK || getDownloadDirectory(addon) != null;
    }

    /// Prompts for a file name and downloads the file into the chosen instance's subdirectory.
    /// A null instance ID selects the repository's current instance. If the instance cannot be
    /// resolved, the subdirectory is relative to the repository's base directory.
    private static void download(DownloadProvider downloadProvider, HMCLGameRepository repository, @Nullable GameInstanceID instanceId, RemoteAddon.Version file, String subdirectoryName) {
        @Nullable HMCLGameInstance instance = instanceId != null
                ? repository.findInstance(instanceId)
                : repository.getSelectedInstance();
        Path runDirectory = instance != null ? instance.getRunDirectory() : repository.getBaseDirectory();

        var targetPath = runDirectory.resolve(subdirectoryName);

        FileNameSet existingPaths;
        try {
            existingPaths = FileNameSet.list(targetPath, null);
        } catch (Exception e) {
            LOG.warning("Failed to list folders in " + targetPath, e);
            existingPaths = new FileNameSet(false);
        }

        Controllers.prompt(i18n("archive.file.name"), (result, handler) -> {
            Path dest = targetPath.resolve(result);

            Controllers.taskDialog(Task.composeAsync(() -> {
                var task = new FileDownloadTask(downloadProvider.getDownloadCandidates(file.file().url()),
                        dest, file.file().getIntegrityCheck());
                task.setName(file.name());
                return task;
            }).whenCompleteAsync(Schedulers.javafx(), (ignored, exception) -> {
                if (exception != null) {
                    if (!(exception instanceof CancellationException)) {
                        Controllers.dialog(I18n.localizeErrorMessage(exception), i18n("install.failed.downloading"), MessageDialogPane.MessageType.ERROR);
                    }
                } else {
                    Controllers.showToast(i18n("install.success"));
                }
            }), i18n("message.downloading.file", result), TaskCancellationAction.NORMAL);
            handler.resolve();
        }, file.file().filename(), new Validator(i18n("install.new_game.malformed"), FileUtils::isNameValid), new Validator(i18n("game_directory.already_exists"), existingPaths::notContains));

    }

    /// Starts installation according to the project's own type, independent of the search tab.
    /// Does nothing for projects that can only be saved to a user-selected location.
    ///
    /// @param updateInstance the instance to update for a modpack, or `null` for a new installation
    /// @param instanceId the target for other addons, or `null` to use the repository's selection
    static void download(@Nullable GameInstanceID updateInstance, DownloadProvider downloadProvider,
                         HMCLGameRepository repository, @Nullable GameInstanceID instanceId,
                         RemoteAddon addon, RemoteAddon.Version file) {
        if (addon.type() == RemoteAddon.Type.MODPACK) {
            Instances.downloadModpackImpl(downloadProvider, repository, updateInstance, addon, file);
        } else {
            @Nullable String directory = getDownloadDirectory(addon);
            if (directory != null)
                download(downloadProvider, repository, instanceId, file, directory);
        }
    }

    private void loadVersions(HMCLGameRepository repository) {
        listenerHolder = new WeakListenerHolder();
        runInFX(() -> {
            if (repository.getGameDirectory() == GameDirectoryManager.getSelectedGameDirectory()) {
                listenerHolder.add(FXUtils.onWeakChangeAndOperate(GameDirectoryManager.selectedInstanceProperty(), version -> {
                    if (modTab.isInitialized()) {
                        modTab.getNode().loadInstance(HMCLGameInstance.Optional.empty(repository));
                    }
                    if (modpackTab.isInitialized()) {
                        modpackTab.getNode().loadInstance(HMCLGameInstance.Optional.empty(repository));
                    }
                    if (resourcePackTab.isInitialized()) {
                        resourcePackTab.getNode().loadInstance(HMCLGameInstance.Optional.empty(repository));
                    }
                    if (shaderTab.isInitialized()) {
                        shaderTab.getNode().loadInstance(HMCLGameInstance.Optional.empty(repository));
                    }
                    if (worldTab.isInitialized()) {
                        worldTab.getNode().loadInstance(HMCLGameInstance.Optional.empty(repository));
                    }
                }));
            }
        });
    }

    @Override
    public ReadOnlyObjectProperty<State> stateProperty() {
        return state.getReadOnlyProperty();
    }

    public void showGameDownloads() {
        tabController.selectTab(newGameTab, false);
    }

    public void showModpackDownloads() {
        tabController.selectTab(modpackTab, false);
    }

    public DownloadListPage showResourcePackDownloads() {
        tabController.selectTab(resourcePackTab, false);
        return resourcePackTab.getNode();
    }

    public DownloadListPage showModDownloads() {
        tabController.selectTab(modTab, false);
        return modTab.getNode();
    }

    /// Selects the shader pack tab without animation and returns its download list.
    public DownloadListPage showShaderDownloads() {
        tabController.selectTab(shaderTab, false);
        return shaderTab.getNode();
    }

    public void showWorldDownloads() {
        tabController.selectTab(worldTab, false);
    }

    private static final class DownloadNavigator implements Navigation {
        private final SettingsMap settings = new SettingsMap();

        @Override
        public void onStart() {

        }

        @Override
        public void onNext() {

        }

        @Override
        public void onPrev(boolean cleanUp) {
        }

        @Override
        public boolean canPrev() {
            return false;
        }

        @Override
        public void onFinish() {

        }

        @Override
        public void onEnd() {

        }

        @Override
        public void onCancel() {

        }

        @Override
        public SettingsMap getSettings() {
            return settings;
        }

        public void onGameSelected() {
            HMCLGameRepository repository = GameDirectoryManager.getSelectedRepository();
            if (repository.isLoaded()) {
                Controllers.getDecorator().startWizard(new VanillaInstallWizardProvider(repository, (GameRemoteVersion) settings.get("game")), i18n("install.new_game"));
            }
        }

    }

    private static class VanillaInstallWizardProvider implements WizardProvider {
        private final HMCLGameRepository repository;
        private final HMCLDependencyManager dependencyManager;
        private final DownloadProvider downloadProvider;
        private final GameRemoteVersion gameVersion;

        public VanillaInstallWizardProvider(HMCLGameRepository repository, GameRemoteVersion gameVersion) {
            this.repository = repository;
            this.gameVersion = gameVersion;
            this.downloadProvider = DownloadProviders.getDownloadProvider();
            this.dependencyManager = repository.getDependency(downloadProvider);
        }

        @Override
        public void start(SettingsMap settings) {
            settings.put(ModpackPage.GAME_DIRECTORY, repository.getGameDirectory());
            settings.put(ModpackPage.REPOSITORY, repository);
            settings.put(GameComponentType.GAME.getPatchId(), gameVersion);
        }

        /// Captures the installation selections and defers reserving the instance until execution.
        /// Successful completion selects the installed instance in the original repository.
        ///
        /// @param settings the installer selections and target instance id
        /// @param builderReference a reference to the builder, used by the installation cleanup
        /// @return a deferred build task retaining the builder task's stage hints
        private Task<?> finishVersionDownloadingAsync(SettingsMap settings, AtomicReference<@Nullable HMCLGameBuilder> builderReference) {
            @Nullable GameInstanceID instanceId = settings.get(AbstractInstallersPage.INSTANCE_ID);
            if (instanceId == null) {
                throw new IllegalStateException("Instance ID is not set");
            }

            String selectedGameVersion = ((ComponentRemoteVersion) settings.get(GameComponentType.GAME.getPatchId()))
                    .getGameVersion().toString();
            @Unmodifiable List<ComponentRemoteVersion> components = settings.asStringMap().entrySet().stream()
                    .filter(entry -> !GameComponentType.GAME.getPatchId().equals(entry.getKey()))
                    .map(Map.Entry::getValue)
                    .filter(ComponentRemoteVersion.class::isInstance)
                    .map(ComponentRemoteVersion.class::cast)
                    .toList();
            boolean modded = GameComponentType.MOD_LOADERS.stream()
                    .anyMatch(componentType -> settings.get(componentType.getPatchId()) instanceof ComponentRemoteVersion);
            boolean isolated = repository.shouldIsolateNewInstance(modded);

            return Task.composeAsync(() -> {
                try (HMCLGameBuilder builder = dependencyManager.newGameBuilder(instanceId)) {
                    builderReference.set(builder);
                    builder.component(GameComponentType.GAME, selectedGameVersion);
                    components.forEach(builder::component);
                    if (isolated) {
                        builder.enableIsolation();
                    }

                    return builder.buildAsync().thenRunAsync(Schedulers.javafx(),
                            () -> repository.setSelectedInstance(repository.getInstance(instanceId)));
                }
            });
        }

        @Override
        public Object finish(SettingsMap settings) {
            settings.put("title", i18n("install.new_game.installation", settings.get(AbstractInstallersPage.INSTANCE_ID)));
            settings.put("success_message", i18n("install.success"));
            settings.put(FailureCallback.KEY, (settings1, exception, next) -> UpdateInstallerWizardProvider.alertFailureMessage(exception, next));

            AtomicReference<@Nullable HMCLGameBuilder> builderReference = new AtomicReference<>();

            settings.put(TaskCleanup.KEY, () -> {
                @Nullable HMCLGameBuilder builder = builderReference.get();
                if (builder != null) {
                    builder.abort();
                }
            });

            boolean autoInstallFabricApi = Boolean.TRUE.equals(settings.get(AbstractInstallersPage.INSTALL_FABRIC_API_KEY));
            boolean hasFabric = settings.get(GameComponentType.FABRIC.getPatchId()) instanceof ComponentRemoteVersion;
            boolean hasFabricApi = settings.get(GameComponentType.FABRIC_API.getPatchId()) instanceof ComponentRemoteVersion;

            if (autoInstallFabricApi && hasFabric && !hasFabricApi) {
                TaskStage fetchStage = new TaskStage.Simple("install.installer.fabric-api.fetch");
                TaskStage skipStage = new TaskStage.Simple("install.installer.fabric-api.skip");
                TaskStage autoChooseStage = new TaskStage.Simple("install.installer.fabric-api.auto_choose");

                return downloadProvider.getVersionsAsync(
                    GameComponentType.FABRIC_API,
                    gameVersion.getGameVersion(),
                    false
                ).withStage(fetchStage)
                    .thenComposeAsync(versions -> {
                        if (versions.isEmpty()) {
                            return Task.<ComponentRemoteVersionList<?>>completed(versions)
                                .withStage(skipStage)
                                .withStageHints(skipStage);
                        }

                        return Task.<ComponentRemoteVersionList<?>>supplyAsync(() -> {
                            ComponentRemoteVersion selectedVersion = versions.stream()
                                .filter(version -> version.getVersionType() == ComponentRemoteVersion.Type.RELEASE)
                                .map(version -> (ComponentRemoteVersion)version)
                                .findFirst()
                                .orElseGet(() -> versions.get(0));

                            settings.put(GameComponentType.FABRIC_API.getPatchId(), selectedVersion);
                            return versions;
                        }).withStage(autoChooseStage)
                            .withStageHints(autoChooseStage);
                    })
                    .thenComposeAsync(versions -> finishVersionDownloadingAsync(settings, builderReference))
                    .withStageHints(fetchStage);
            }

            return finishVersionDownloadingAsync(settings, builderReference);
        }

        @Override
        public Node createPage(WizardController controller, int step, SettingsMap settings) {
            switch (step) {
                case 0:
                    return new InstallersPage(controller, repository, ((ComponentRemoteVersion) controller.getSettings().get("game")).getGameVersion(), downloadProvider);
                default:
                    throw new IllegalStateException("error step " + step + ", settings: " + settings + ", pages: " + controller.getPages());
            }
        }

        @Override
        public boolean cancel() {
            return true;
        }
    }

    /// Handles installation requests for projects and their dependencies.
    @NotNullByDefault
    @FunctionalInterface
    public interface DownloadCallback {
        /// Requests installation of the selected version in the supplied repository.
        ///
        /// @param instanceId the selected instance ID, or `null` if none was specified
        /// @param addon the project owning the version, which may differ in type from the search tab
        /// @param file the selected version of the project
        void download(DownloadProvider downloadProvider, HMCLGameRepository repository, @Nullable GameInstanceID instanceId, RemoteAddon addon, RemoteAddon.Version file);
    }
}
