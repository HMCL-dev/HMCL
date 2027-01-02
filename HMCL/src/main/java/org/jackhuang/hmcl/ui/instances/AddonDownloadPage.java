// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.instances;

import com.jfoenix.controls.JFXButton;
import com.jfoenix.controls.JFXDialogLayout;
import javafx.beans.binding.Bindings;
import javafx.beans.property.BooleanProperty;
import javafx.beans.property.ReadOnlyObjectProperty;
import javafx.beans.property.ReadOnlyObjectWrapper;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.stage.FileChooser;
import org.jackhuang.hmcl.addon.AddonLoader;
import org.jackhuang.hmcl.addon.AddonProjectInfo;
import org.jackhuang.hmcl.addon.AddonProjectInfoRegistry;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.game.*;
import org.jackhuang.hmcl.modpack.ModpackConfiguration;
import org.jackhuang.hmcl.addon.mod.ModLoaderType;
import org.jackhuang.hmcl.addon.RemoteAddon;
import org.jackhuang.hmcl.addon.RemoteAddonRepository;
import org.jackhuang.hmcl.task.FileDownloadTask;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.ui.*;
import org.jackhuang.hmcl.ui.construct.*;
import org.jackhuang.hmcl.ui.decorator.DecoratorPage;
import org.jackhuang.hmcl.ui.download.DownloadPage;
import org.jackhuang.hmcl.util.*;
import org.jackhuang.hmcl.util.i18n.I18n;
import org.jackhuang.hmcl.util.versioning.GameVersionNumber;
import org.jackhuang.hmcl.util.versioning.VersionNumber;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.jackhuang.hmcl.ui.FXUtils.onEscPressed;
import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Lists a project's versions and lets the user inspect dependencies, install, or save a file.
@NotNullByDefault
public class AddonDownloadPage extends Control implements DecoratorPage {

    /// Page state titled with the remote project name.
    private final ReadOnlyObjectWrapper<State> state = new ReadOnlyObjectWrapper<>();
    /// Set on the first successful version lookup.
    private final BooleanProperty loaded = new SimpleBooleanProperty(false);
    /// Controls the progress indicator for version lookup.
    private final BooleanProperty loading = new SimpleBooleanProperty(false);
    /// Controls the retry prompt for a failed version lookup.
    private final BooleanProperty failed = new SimpleBooleanProperty(false);
    /// Repository used for version and changelog queries.
    private final RemoteAddonRepository repository;
    /// Project whose versions are displayed.
    private final RemoteAddon addon;
    /// Localized project metadata, or null when no registry or matching project is available.
    private final @Nullable AddonProjectInfo mod;
    /// Instance selection captured when this page was opened.
    private final HMCLGameInstance.Optional instanceReference;
    /// Installation handler, or null when only saving to a local file is available.
    private final DownloadPage.@Nullable DownloadCallback callback;
    /// Catalog supplying the repository, download provider, and localized categories.
    private final DownloadListPage page;
    /// Project type used for display, falling back to the catalog type if unknown.
    private final RemoteAddon.Type type;

    /// Versions grouped by game version, or null until the first successful lookup.
    private @Nullable SimpleMultimap<String, RemoteAddon.Version, List<RemoteAddon.Version>> versions;
    /// Version recorded in the modpack configuration of the instance, or null when unknown.
    private @Nullable String currentModpackVersion;

    /// Starts loading the project's versions for the captured instance selection.
    ///
    /// @param callback installation handler, or `null` to offer only saving to a local file
    public AddonDownloadPage(DownloadListPage page, RemoteAddon addon, HMCLGameInstance.Optional instanceReference,
                             DownloadPage.@Nullable DownloadCallback callback) {
        this.page = page;
        this.repository = page.repository;
        this.addon = addon;
        this.type = Objects.requireNonNullElse(addon.type(), page.type);
        @Nullable AddonProjectInfoRegistry<?> registry = AddonProjectInfoRegistry.getByAddonType(this.type);
        this.mod = registry != null ? registry.getInfoByCurseForgeId(addon.slug()) : null;
        this.instanceReference = instanceReference;
        this.callback = DownloadPage.canDownload(addon) ? callback : null;
        loadAddonVersions();

        this.state.set(State.fromTitle(addon.title()));
    }

    /// Fetches versions asynchronously and publishes the result or retry state on the JavaFX thread.
    private void loadAddonVersions() {
        setLoading(true);
        setFailed(false);

        Task.supplyAsync(() -> {
            currentModpackVersion = null;
            @Nullable HMCLGameInstance instance = instanceReference.instance();
            if (type == RemoteAddon.Type.MODPACK && instance != null) {
                try {
                    @Nullable ModpackConfiguration<?> configuration = instance.readModpackConfiguration();
                    if (configuration != null && StringUtils.isNotBlank(configuration.getVersion())) {
                        currentModpackVersion = configuration.getVersion();
                    }
                } catch (IOException e) {
                    LOG.warning("Failed to read modpack configuration for " + instance.getId(), e);
                }
            }

            Stream<RemoteAddon.Version> versions = addon.data().loadVersions(repository, page.getDownloadProvider());
            return sortVersions(versions);
        }).whenCompleteAsync(Schedulers.javafx(), (result, exception) -> {
            if (exception == null) {
                this.versions = result;

                loaded.set(true);
                setFailed(false);
            } else {
                setFailed(true);
            }
            setLoading(false);
        }).start();
    }

    /// Groups versions under every supported game version, newest publication first in each group.
    private SimpleMultimap<String, RemoteAddon.Version, List<RemoteAddon.Version>> sortVersions(Stream<RemoteAddon.Version> versions) {
        SimpleMultimap<String, RemoteAddon.Version, List<RemoteAddon.Version>> classifiedVersions
                = new SimpleMultimap<>(HashMap::new, ArrayList::new);
        versions.forEach(version -> {
            for (String gameVersion : version.gameVersions()) {
                classifiedVersions.put(gameVersion, version);
            }
        });

        for (String gameVersion : classifiedVersions.keys()) {
            List<RemoteAddon.Version> versionList = classifiedVersions.get(gameVersion);
            versionList.sort(Comparator.comparing(RemoteAddon.Version::datePublished).reversed());
        }
        return classifiedVersions;
    }

    /// Selects the version to recommend for updating an existing modpack instance.
    ///
    /// Releases are preferred; a release is only skipped when it is not newer than the installed
    /// version. Prereleases are used as a fallback when there is no usable release.
    ///
    /// Only sources which put a real version number into [#RemoteAddon.Version.version()] can be
    /// compared with the version recorded in the modpack configuration. For other sources, such as
    /// CurseForge, that field is the archive file name, so the newest release is recommended without
    /// comparing anything.
    ///
    /// @param candidates versions of the modpack compatible with the instance, ordered by publication
    ///                   date descending
    /// @param currentVersion the version recorded in the modpack configuration of the instance
    /// @return the version to recommend, or `null` if no suitable version is available
    static @Nullable RemoteAddon.Version findRecommendedModpackVersion(List<RemoteAddon.Version> candidates, String currentVersion) {
        @Nullable RemoteAddon.Version latestNonRelease = null;
        for (RemoteAddon.Version candidate : candidates) {
            if (candidate.versionType() != RemoteAddon.VersionType.Release) {
                if (latestNonRelease == null) {
                    latestNonRelease = candidate;
                }
                continue;
            }

            if (candidate.source() != RemoteAddon.Source.MODRINTH
                    || VersionNumber.compare(candidate.version(), currentVersion) > 0) {
                return candidate;
            }
            return latestNonRelease;
        }
        return latestNonRelease;
    }

    /// Returns the project whose versions are displayed.
    public RemoteAddon getAddon() {
        return addon;
    }

    /// Returns the instance selection shared with dependency pages.
    public HMCLGameInstance.Optional getInstanceOptional() {
        return instanceReference;
    }

    /// Returns whether the loading indicator is active.
    public boolean isLoading() {
        return loading.get();
    }

    /// Returns the writable property controlling the loading indicator.
    public BooleanProperty loadingProperty() {
        return loading;
    }

    /// Shows or hides the loading indicator without starting or cancelling a lookup.
    public void setLoading(boolean loading) {
        this.loading.set(loading);
    }

    /// Returns whether the version list is in the failure state.
    public boolean isFailed() {
        return failed.get();
    }

    /// Returns the writable property controlling the retry prompt.
    public BooleanProperty failedProperty() {
        return failed;
    }

    /// Changes the retry state without starting another lookup.
    public void setFailed(boolean failed) {
        this.failed.set(failed);
    }

    /// Requests installation for this project, or opens the save dialog if installation is unavailable.
    public void download(RemoteAddon.Version file) {
        if (callback == null) {
            saveAs(file);
        } else {
            callback.download(page.getDownloadProvider(), instanceReference.repository(), instanceReference.instanceId(), addon, file);
        }
    }

    /// Prompts for a destination and starts a download only if the user selects one.
    public void saveAs(RemoteAddon.Version file) {
        String extension = StringUtils.substringAfterLast(file.file().filename(), '.');

        FileChooser fileChooser = new FileChooser();
        fileChooser.setTitle(i18n("button.save_as"));
        fileChooser.getExtensionFilters().add(new FileChooser.ExtensionFilter(i18n("file"), "*." + extension));
        fileChooser.setInitialFileName(file.file().filename());
        @Nullable Path dest = Controllers.showSaveDialog(fileChooser);
        if (dest == null) {
            return;
        }

        Controllers.taskDialog(
                Task.composeAsync(() -> {
                    var task = new FileDownloadTask(file.file().url(), dest, file.file().getIntegrityCheck());
                    task.setName(file.name());
                    return task;
                }),
                i18n("message.downloading.file", file.file().filename()),
                TaskCancellationAction.NORMAL);
    }

    @Override
    public ReadOnlyObjectProperty<State> stateProperty() {
        return state.getReadOnlyProperty();
    }

    @Override
    protected Skin<?> createDefaultSkin() {
        return new DownloadPageSkin(this);
    }

    /// Presents project metadata, a recommended version when available, and grouped version lists.
    @NotNullByDefault
    private static class DownloadPageSkin extends SkinBase<AddonDownloadPage> {

        /// Binds the loading state and populates the lists when versions become available.
        protected DownloadPageSkin(AddonDownloadPage control) {
            super(control);

            VBox pane = new VBox(8);
            pane.getStyleClass().add("gray-background");
            pane.setPadding(new Insets(10));

            HBox descriptionPane = new HBox(8);
            descriptionPane.setMinHeight(Region.USE_PREF_SIZE);
            descriptionPane.setAlignment(Pos.CENTER);
            pane.getChildren().add(descriptionPane);
            descriptionPane.getStyleClass().add("card-non-transparent");
            {
                var imageContainer = new ImageContainer(40);
                if (StringUtils.isNotBlank(getSkinnable().addon.iconUrl())) {
                    imageContainer.imageProperty().bind(FXUtils.newRemoteImage(getSkinnable().addon.iconUrl(), 80, 80, true, true));
                }
                descriptionPane.getChildren().add(imageContainer);

                TwoLineListItem content = new TwoLineListItem();
                HBox.setHgrow(content, Priority.ALWAYS);
                @Nullable AddonProjectInfo mod = getSkinnable().mod;
                content.setTitle(mod != null && I18n.isUseChinese() ? mod.displayName() : getSkinnable().addon.title());
                content.setSubtitle(getSkinnable().addon.description());
                content.getSubtitleLabel().setWrapText(true);
                getSkinnable().addon.categories().stream()
                        .filter(category -> getSkinnable().page.shouldDisplayCategory(category))
                        .map(category -> getSkinnable().page.getLocalizedCategory(category, null))
                        .forEach(content::addTag);
                descriptionPane.getChildren().add(content);

                @Nullable String mcmodUrl = mod != null ? mod.mcmodUrl() : null;
                if (mcmodUrl != null) {
                    JFXHyperlink openMcmodButton = new JFXHyperlink(i18n("mods.mcmod"));
                    openMcmodButton.setExternalLink(mcmodUrl);
                    descriptionPane.getChildren().add(openMcmodButton);
                    openMcmodButton.setMinWidth(Region.USE_PREF_SIZE);
                }

                JFXHyperlink openUrlButton = new JFXHyperlink(control.page.getLocalizedOfficialPage());
                openUrlButton.setExternalLink(getSkinnable().addon.pageUrl());
                descriptionPane.getChildren().add(openUrlButton);
                openUrlButton.setMinWidth(Region.USE_PREF_SIZE);
            }

            SpinnerPane spinnerPane = new SpinnerPane();
            VBox.setVgrow(spinnerPane, Priority.ALWAYS);
            pane.getChildren().add(spinnerPane);
            {
                spinnerPane.loadingProperty().bind(getSkinnable().loadingProperty());
                spinnerPane.failedReasonProperty().bind(Bindings.createStringBinding(() -> {
                    if (getSkinnable().isFailed()) {
                        return i18n("download.failed.refresh");
                    } else {
                        return null;
                    }
                }, getSkinnable().failedProperty()));
                spinnerPane.setOnFailedAction(e -> getSkinnable().loadAddonVersions());

                ComponentList list = new ComponentList();
                ScrollPane scrollPane = new ScrollPane(list);
                ScrollUtils.installSmoothScrolling(scrollPane);
                scrollPane.setFitToWidth(true);
                scrollPane.setFitToHeight(true);
                FXUtils.setOverflowHidden(scrollPane, 8);
                StackPane.setAlignment(scrollPane, Pos.TOP_CENTER);
                spinnerPane.setContent(scrollPane);

                FXUtils.onChangeAndOperate(control.loaded, loaded -> {
                    if (control.versions == null) return;

                    @Nullable HMCLGameInstance instance = control.instanceReference.instance();
                    if (instance != null) {
                        String gameVersion = instance.getVersion().toString();
                        if (!GameVersionNumber.unknown().equals(instance.getVersion())
                                && control.versions.containsKey(gameVersion)) {
                            List<RemoteAddon.Version> addonVersions = control.versions.get(gameVersion);
                            if (addonVersions != null && !addonVersions.isEmpty()) {
                                Set<ModLoaderType> targetLoaders = instance.getModLoaders();

                                if (getSkinnable().type == RemoteAddon.Type.MODPACK && control.currentModpackVersion != null) {
                                    @Nullable RemoteAddon.Version recommendedVersion = findRecommendedModpackVersion(addonVersions, control.currentModpackVersion);
                                    if (recommendedVersion != null) {
                                        list.getContent().addAll(
                                                ComponentList.createComponentListTitle(i18n("addon.download.recommend", gameVersion)),
                                                new AddonItem(control.addon, recommendedVersion, control)
                                        );
                                    }
                                } else {
                                    // Prefer releases, but keep the newest compatible prerelease as a fallback so that
                                    // addons which only ship Alpha/Beta builds for this game version are still recommended.
                                    @Nullable RemoteAddon.Version recommendedVersion = null;
                                    @Nullable RemoteAddon.Version fallbackVersion = null;
                                    for (RemoteAddon.Version addonVersion : addonVersions) {
                                        if (getSkinnable().type == RemoteAddon.Type.MOD) {
                                            boolean loaderCompatible = false;
                                            for (AddonLoader loader : addonVersion.loaders()) {
                                                if (loader.type() instanceof ModLoaderType modLoaderType && targetLoaders.contains(modLoaderType)) {
                                                    loaderCompatible = true;
                                                    break;
                                                }
                                            }
                                            if (!loaderCompatible) {
                                                continue;
                                            }
                                        }

                                        if (addonVersion.versionType() == RemoteAddon.VersionType.Release) {
                                            recommendedVersion = addonVersion;
                                            break;
                                        }
                                        if (fallbackVersion == null) {
                                            fallbackVersion = addonVersion;
                                        }
                                    }

                                    if (recommendedVersion == null) {
                                        recommendedVersion = fallbackVersion;
                                    }
                                    if (recommendedVersion != null) {
                                        list.getContent().addAll(
                                                ComponentList.createComponentListTitle(i18n("addon.download.recommend", gameVersion)),
                                                new AddonItem(control.addon, recommendedVersion, control)
                                        );
                                    }
                                }
                            }
                        }
                    } else if (getSkinnable().type == RemoteAddon.Type.MODPACK) {
                        control.versions
                                .keys()
                                .stream()
                                .sorted((a, b) -> GameVersionNumber.compare(b, a))
                                .map(gameVersion ->
                                        control.versions.get(gameVersion)
                                                .stream()
                                                .filter(v -> v.versionType() == RemoteAddon.VersionType.Release)
                                                .max(Comparator.comparing(RemoteAddon.Version::datePublished))
                                                .map(v -> Pair.pair(gameVersion, v))
                                )
                                .flatMap(Optional::stream)
                                .findFirst()
                                .or(() -> control.versions
                                        .keys()
                                        .stream()
                                        .max(Comparator.comparing(GameVersionNumber::asGameVersion))
                                        .flatMap(gameVersion ->
                                                control.versions.get(gameVersion)
                                                        .stream()
                                                        .max(Comparator.comparing(RemoteAddon.Version::datePublished))
                                                        .map(v -> Pair.pair(gameVersion, v))
                                        ))
                                .ifPresent(pair ->
                                    list.getContent().addAll(
                                            ComponentList.createComponentListTitle(i18n("addon.download.recommend", pair.key())),
                                            new AddonItem(control.addon, pair.value(), control)
                                    )
                                );
                    }

                    /// Groups release and snapshot game versions under a common release heading.
                    @NotNullByDefault
                    final class Versions {
                        /// Maximum number of addon versions appended at a time.
                        static final int PAGE_SIZE = 50;

                        /// Creates a lazily populated sublist for the specified game versions.
                        static ComponentSublist createSublist(AddonDownloadPage control, String title, List<String> target) {
                            ArrayList<RemoteAddon.Version> versions = new ArrayList<>();
                            for (String gv : target) {
                                List<RemoteAddon.Version> list = control.versions.get(gv);
                                if (list != null) {
                                    versions.addAll(list);
                                }
                            }

                            var sublistRef = new @Nullable ComponentSublist[1];
                            var sublist = new ComponentSublist(() -> createPage(control, sublistRef[0], versions, 0));
                            sublistRef[0] = sublist;
                            sublist.setTitle(title);
                            sublist.getStyleClass().add("no-padding");

                            return sublist;
                        }

                        /// Creates the items of one page, followed by a button that loads the next page if there is one.
                        static List<Node> createPage(AddonDownloadPage control, ComponentSublist sublist, List<RemoteAddon.Version> versions, int from) {
                            int to = Math.min(from + PAGE_SIZE, versions.size());
                            ArrayList<Node> items = new ArrayList<>(to - from + 1);
                            for (int i = from; i < to; i++) {
                                items.add(new AddonItem(control.addon, versions.get(i), control, true, true));
                            }

                            if (to < versions.size()) {
                                LineButton showMore = new LineButton();
                                showMore.setTitle(i18n("addon.download.show_more", versions.size() - to));
                                showMore.setOnAction(e -> {
                                    sublist.getContent().remove(showMore);
                                    sublist.getContent().addAll(createPage(control, sublist, versions, to));
                                });
                                items.add(showMore);
                            }
                            return items;
                        }

                        /// Game versions displayed in the release sublist.
                        final List<String> releases = new ArrayList<>();
                        /// Game versions displayed in the snapshot sublist.
                        final List<String> snapshots = new ArrayList<>();
                    }

                    TreeMap<GameVersionNumber, Versions> map = new TreeMap<>(Collections.reverseOrder());
                    for (String version : control.versions.keys()) {
                        GameVersionNumber gameVersion = GameVersionNumber.asGameVersion(version);
                        @Nullable GameVersionNumber releaseOfSnapshot = GameVersionNumber.getReleaseOfSnapshot(gameVersion);
                        GameVersionNumber releaseVersion = Objects.requireNonNullElse(releaseOfSnapshot, gameVersion);

                        Versions lists = map.computeIfAbsent(releaseVersion, v -> new Versions());

                        if (releaseOfSnapshot == null) {
                            lists.releases.add(version);
                        } else {
                            lists.snapshots.add(version);
                        }
                    }

                    for (Map.Entry<GameVersionNumber, Versions> entry : map.entrySet()) {
                        GameVersionNumber gameVersion = entry.getKey();
                        Versions versions = entry.getValue();

                        if (!versions.releases.isEmpty())
                            list.getContent().add(Versions.createSublist(control, i18n("addon.download.title.release", gameVersion), versions.releases));

                        if (!versions.snapshots.isEmpty())
                            list.getContent().add(Versions.createSublist(control, i18n("addon.download.title.snapshot", gameVersion), versions.snapshots));
                    }
                });
            }

            getChildren().setAll(pane);
        }
    }

    /// Displays an addon dependency and opens its download page when activated.
    @NotNullByDefault
    private static final class DependencyAddonItem extends LineButton {
        /// Returns the localized dependency type, or its lowercase enum name for other types.
        public static String translateDependencyType(RemoteAddon.DependencyType dependencyType) {
            return switch (dependencyType) {
                case EMBEDDED -> i18n("addon.dependency.embedded");
                case OPTIONAL -> i18n("addon.dependency.optional");
                case REQUIRED -> i18n("addon.dependency.required");
                default -> dependencyType.name().toLowerCase(Locale.ROOT);
            };
        }

        /// The dependency represented by this row.
        public final RemoteAddon addon;

        /// Creates a dependency row that opens the addon's download page.
        DependencyAddonItem(DownloadListPage page, RemoteAddon addon, HMCLGameInstance.Optional instanceReference) {
            this.addon = addon;

            container.setPadding(new Insets(10, 24, 10, 24));
            container.getTitleLabel().setMinWidth(0);
            setLargeTitle(true);
            var imageView = new ImageContainer(40);
            imageView.setMouseTransparent(true);
            setMargin(imageView, new Insets(0, 8, 0, 0));
            setLeading(imageView);
            FXUtils.setLimitHeight(this, 60);

            setOnAction(e -> {
                fireEvent(new DialogCloseEvent());
                // A dependency must not start or replace a modpack installation.
                Controllers.navigate(new AddonDownloadPage(page, addon, instanceReference,
                        addon.type() == RemoteAddon.Type.MODPACK ? null : page.getCallback()));
            });
            @Nullable AddonProjectInfoRegistry<?> registry = AddonProjectInfoRegistry.getByAddonType(addon.type());
            @Nullable AddonProjectInfo mod = registry != null ? registry.getInfoByCurseForgeId(addon.slug()) : null;
            setTitle(mod != null && I18n.isUseChinese() ? mod.displayName() : addon.title());
            setSubtitle(addon.description() != null ? addon.description().replaceAll("\\R", " ") : "");
            container.getSubtitleLabel().setWrapText(false);
            for (String category : addon.categories()) {
                if (page.shouldDisplayCategory(category))
                    getTags().add(new Tag(page.getLocalizedCategory(category, null), Tag.Type.NORMAL));
            }
            if (StringUtils.isNotBlank(addon.iconUrl())) {
                imageView.imageProperty().bind(FXUtils.newRemoteImage(addon.iconUrl(), 80, 80, true, true));
            }
        }
    }

    /// Displays the publication date, channel, and loaders of an addon version.
    @NotNullByDefault
    private static final class AddonItem extends StackPane {

        /// Creates a version summary that opens its details when clicked.
        AddonItem(RemoteAddon mod, RemoteAddon.Version dataItem, AddonDownloadPage selfPage) {
            this(mod, dataItem, selfPage, true, false);
        }

        /// Creates a top-level version summary with optional navigation to its details.
        AddonItem(RemoteAddon mod, RemoteAddon.Version dataItem, AddonDownloadPage selfPage, boolean interactive) {
            this(mod, dataItem, selfPage, interactive, false);
        }

        /// Creates a version summary, optionally enabling navigation to its details.
        AddonItem(RemoteAddon mod, RemoteAddon.Version dataItem, AddonDownloadPage selfPage, boolean interactive, boolean subItem) {
            VBox pane = new VBox(8);
            pane.setPadding(new Insets(8, 0, 8, 0));

            {
                HBox descPane = new HBox(8);
                descPane.setPadding(new Insets(0, 8, 0, 8));
                if (subItem) VBox.setMargin(descPane, new Insets(0, 16, 0, 16));
                descPane.setAlignment(Pos.CENTER_LEFT);
                descPane.setPickOnBounds(false);

                {
                    StackPane graphicPane = new StackPane();
                    graphicPane.setMouseTransparent(true);
                    TwoLineListItem content = new TwoLineListItem();
                    HBox.setHgrow(content, Priority.ALWAYS);
                    content.setTitle(dataItem.name());
                    content.setSubtitle(I18n.formatDateTime(dataItem.datePublished()));

                    @Nullable SVG svg = null;
                    @Nullable String styleClass = null;
                    if (dataItem.versionType() != null) {
                        switch (dataItem.versionType()) {
                            case Alpha:
                                content.addTag(i18n("addon.channel.alpha"));
                                svg = SVG.ALPHA_CIRCLE;
                                styleClass = "alpha";
                                break;
                            case Beta:
                                content.addTag(i18n("addon.channel.beta"));
                                svg = SVG.BETA_CIRCLE;
                                styleClass = "beta";
                                break;
                            case Release:
                                content.addTag(i18n("addon.channel.release"));
                                svg = SVG.RELEASE_CIRCLE;
                                styleClass = "release";
                                break;
                            default:
                                styleClass = "";
                                break;
                        }
                    }
                    if (svg != null) {
                        SVGContainer icon = svg.createIcon(24);
                        icon.getStyleClass().addAll("addon-channel-icon", styleClass);
                        graphicPane.getChildren().setAll(icon);
                    }

                    Set<String> tags = new LinkedHashSet<>();
                    for (AddonLoader loader : dataItem.loaders()) {
                        tags.add(I18n.translateLoaderName(loader));
                    }
                    content.addTags(tags);

                    descPane.getChildren().setAll(graphicPane, content);
                }

                pane.getChildren().add(descPane);
            }

            RipplerContainer container = new RipplerContainer(pane);
            container.setPressFeedbackEnabled(interactive);
            if (interactive)
                container.setOnAction(event -> Controllers.dialog(new AddonVersion(mod, dataItem, selfPage)));
            getChildren().setAll(container);

            // Workaround for https://github.com/HMCL-dev/HMCL/issues/2129
            this.setMinHeight(50);
        }
    }

    /// Shows a version's dependencies and available download actions.
    @NotNullByDefault
    private static final class AddonVersion extends JFXDialogLayout {
        /// Creates version details with dependency downloads and a non-navigating summary.
        public AddonVersion(RemoteAddon addon, RemoteAddon.Version version, AddonDownloadPage selfPage) {
            prefWidthProperty().bind(Controllers.getDecorator().contentWidthProperty().multiply(0.7));
            prefHeightProperty().bind(Controllers.getDecorator().contentHeightProperty().multiply(0.7));
            RemoteAddon.Type type = selfPage.type;

            String title = switch (type) {
                case WORLD -> "world.download.title";
                case MODPACK -> "modpack.download.title";
                case RESOURCE_PACK -> "resourcepack.download.title";
                case SHADER_PACK -> "shaderpack.download.title";
                default -> "mods.download.title";
            };
            this.setHeading(new HBox(new Label(i18n(title, version.name()))));

            VBox box = new VBox(8);
            box.setPadding(new Insets(8));
            var addonItem = new AddonItem(addon, version, selfPage, false);
            box.getChildren().setAll(addonItem);

            JFXHyperlink changelogButton = new JFXHyperlink(i18n("addon.changelog"));
            changelogButton.setOnAction(__ -> Controllers.dialog(new AddonChangelog(version, selfPage.repository, selfPage.page.getDownloadProvider())));

            JFXHyperlink versionPageBtn = new JFXHyperlink(i18n("mods.url"));
            versionPageBtn.setDisable(true);
            loadVersionPageUrl(version, selfPage.repository, versionPageBtn);

            HBox additionalBox = new HBox(changelogButton, versionPageBtn);
            box.getChildren().add(additionalBox);

            SpinnerPane spinnerPane = new SpinnerPane();
            ScrollPane scrollPane = new ScrollPane();
            ComponentList dependenciesList = new ComponentList();
            loadDependencies(version, selfPage, spinnerPane, dependenciesList);
            spinnerPane.setOnFailedAction(e -> loadDependencies(version, selfPage, spinnerPane, dependenciesList));

            scrollPane.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
            scrollPane.setContent(dependenciesList);
            scrollPane.setFitToWidth(true);
            scrollPane.setFitToHeight(true);
            FXUtils.onChangeAndOperate(scrollPane.widthProperty(), d -> FXUtils.setLimitWidth(dependenciesList, d.doubleValue()));
            ScrollUtils.installSmoothScrolling(scrollPane);
            FXUtils.setOverflowHidden(scrollPane, 8);
            spinnerPane.setContent(scrollPane);
            box.getChildren().add(spinnerPane);
            VBox.setVgrow(spinnerPane, Priority.SOMETIMES);

            this.setBody(box);

            @Nullable JFXButton downloadButton = null;
            if (selfPage.callback != null) {
                downloadButton = new JFXButton(type == RemoteAddon.Type.MODPACK ? i18n("install.modpack") : i18n("addon.install"));
                downloadButton.getStyleClass().add("dialog-accept");
                downloadButton.setOnAction(e -> {
                    if (type == RemoteAddon.Type.MODPACK || !spinnerPane.isLoading() && spinnerPane.getFailedReason() == null) {
                        fireEvent(new DialogCloseEvent());
                    }
                    selfPage.download(version);
                });
            }

            JFXButton saveAsButton = new JFXButton(i18n("mods.save_as"));
            saveAsButton.getStyleClass().add("dialog-accept");
            saveAsButton.setOnAction(e -> {
                if (!spinnerPane.isLoading() && spinnerPane.getFailedReason() == null) {
                    fireEvent(new DialogCloseEvent());
                }
                selfPage.saveAs(version);
            });

            JFXButton cancelButton = new JFXButton(i18n("button.cancel"));
            cancelButton.getStyleClass().add("dialog-cancel");
            cancelButton.setOnAction(e -> fireEvent(new DialogCloseEvent()));

            if (downloadButton == null) {
                this.setActions(saveAsButton, cancelButton);
            } else {
                this.setActions(downloadButton, saveAsButton, cancelButton);
            }

            onEscPressed(this, cancelButton::fire);
        }

        /// Resolves dependencies asynchronously and groups the available projects by dependency type.
        private void loadDependencies(RemoteAddon.Version version, AddonDownloadPage selfPage, SpinnerPane spinnerPane, ComponentList dependenciesList) {
            spinnerPane.setLoading(true);
            Task.composeAsync(() -> {
                // TODO: Massive tasks may cause OOM.
                EnumMap<RemoteAddon.DependencyType, Pair<Label, List<DependencyAddonItem>>> dependencies = new EnumMap<>(RemoteAddon.DependencyType.class);
                AtomicBoolean hasBroken = new AtomicBoolean(false);
                List<Task<?>> queue = new ArrayList<>(version.dependencies().size());
                for (RemoteAddon.Dependency dependency : version.dependencies()) {
                    if (dependency.getType() == RemoteAddon.DependencyType.INCOMPATIBLE) continue;
                    if (dependency.getType() == RemoteAddon.DependencyType.BROKEN) {
                        hasBroken.set(true);
                        continue;
                    }

                    if (!dependencies.containsKey(dependency.getType())) {
                        Label title = new Label(DependencyAddonItem.translateDependencyType(dependency.getType()));
                        title.setPadding(new Insets(0, 8, 0, 8));
                        List<DependencyAddonItem> list = new ArrayList<>();
                        dependencies.put(dependency.getType(), Pair.pair(title, list));
                    }

                    queue.add(Task.supplyAsync(Schedulers.io(), () -> dependency.load(selfPage.page.getDownloadProvider()))
                            .setSignificance(Task.Significance.MINOR)
                            .thenAcceptAsync(Schedulers.javafx(), dep -> {
                                if (dep == RemoteAddon.BROKEN) {
                                    hasBroken.set(true);
                                    return;
                                }
                                DependencyAddonItem dependencyAddonItem = new DependencyAddonItem(selfPage.page, dep, selfPage.instanceReference);
                                var listener = FXUtils.onWeakChangeAndOperate(dependenciesList.widthProperty(), d -> FXUtils.setLimitWidth(dependencyAddonItem, d.doubleValue()));
                                dependencyAddonItem.getProperties().put("DependencyAddonItem.width", listener);
                                dependencies.get(dependency.getType()).value().add(dependencyAddonItem);
                            })
                            .setSignificance(Task.Significance.MINOR));
                }

                return Task.allOf(queue).thenSupplyAsync(() -> {
                    var dependenciesStream = dependencies.values().stream().flatMap(types -> {
                        if (types.value().isEmpty()) return Stream.empty();
                        return Stream.concat(
                                Stream.of(types.key()),
                                types.value().stream().sorted(Comparator.comparing(item -> item.addon.slug(), String.CASE_INSENSITIVE_ORDER)));
                    });
                    if (!hasBroken.get()) {
                        return dependenciesStream;
                    } else {
                        Label warning = new Label(i18n("addon.dependencies.has_broken"));
                        warning.setWrapText(true);
                        warning.setPadding(new Insets(0, 8, 0, 8));
                        return Stream.concat(
                                Stream.of(warning),
                                dependenciesStream
                        );
                    }
                });
            }).whenCompleteAsync(Schedulers.javafx(), (result, exception) -> {
                if (exception == null) {
                    dependenciesList.getContent().setAll(result.toList());
                    spinnerPane.setFailedReason(null);
                } else {
                    dependenciesList.getContent().setAll();
                    spinnerPane.setFailedReason(i18n("download.failed.refresh"));
                }
                spinnerPane.setLoading(false);
            }).start();
        }

        /// Enables the external link if the repository supplies a nonblank version URL.
        private void loadVersionPageUrl(RemoteAddon.Version version, RemoteAddonRepository repo, JFXHyperlink button) {
            Task.supplyAsync(() -> repo.getVersionPageUrl(version))
                    .whenCompleteAsync(Schedulers.javafx(), (result, exception) -> {
                        if (exception == null && StringUtils.isNotBlank(result)) {
                            button.setExternalLink(result);
                            button.setDisable(false);
                        } else {
                            LOG.warning("Failed to load addon version page url", exception);
                        }
                    })
                    .start();
        }
    }

    /// Displays an add-on version's changelog in a scrollable dialog.
    @NotNullByDefault
    private static final class AddonChangelog extends JFXDialogLayout {

        /// Creates a changelog dialog with a preferred height that follows the window height.
        public AddonChangelog(RemoteAddon.Version version, RemoteAddonRepository repo, DownloadProvider provider) {
            prefHeightProperty().bind(Controllers.getDecorator().contentHeightProperty().multiply(0.7));

            setHeading(new HBox(new Label(i18n("addon.changelog") + " - " + version.name())));

            VBox box = new VBox(8);
            box.setPadding(new Insets(8));

            SpinnerPane spinnerPane = new SpinnerPane();
            ScrollPane scrollPane = new ScrollPane();
            scrollPane.setFitToWidth(true);
            scrollPane.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
            FXUtils.setOverflowHidden(scrollPane, 8);

            loadChangelog(version, repo, provider, spinnerPane, scrollPane);
            spinnerPane.setOnFailedAction(e -> loadChangelog(version, repo, provider, spinnerPane, scrollPane));

            spinnerPane.setContent(scrollPane);
            box.getChildren().add(spinnerPane);
            VBox.setVgrow(spinnerPane, Priority.SOMETIMES);

            this.setBody(box);

            JFXButton closeButton = new JFXButton(i18n("button.ok"));
            closeButton.getStyleClass().add("dialog-accept");
            closeButton.setOnAction(e -> fireEvent(new DialogCloseEvent()));

            setActions(closeButton);

            onEscPressed(this, closeButton::fire);
        }

        /// Loads and renders the changelog asynchronously, offering a retry on failure.
        private void loadChangelog(RemoteAddon.Version version, RemoteAddonRepository repo, DownloadProvider provider, SpinnerPane spinnerPane, ScrollPane scrollPane) {
            spinnerPane.setLoading(true);
            Task.supplyAsync(() -> {
                @Nullable String raw = repo.getAddonChangelog(provider, version.projectId(), version.versionId());
                if ("238222".equals(version.projectId())) // https://github.com/HMCL-dev/HMCL/pull/4828#issuecomment-3791068569 FUCK YOU JEI, FUCK YOU CURSEFORGE
                    return raw;
                return StringUtils.convertToHtml(raw);
            }).whenCompleteAsync(Schedulers.javafx(), (result, exception) -> {
                if (exception == null) {
                    String changelog = StringUtils.isNotBlank(result) ? result : i18n("addon.changelog.empty");
                    scrollPane.setContent(FXUtils.renderAddonChangelog(changelog, repo.getBaseUrl()));
                    ScrollUtils.installSmoothScrolling(scrollPane);
                    spinnerPane.setFailedReason(null);
                } else {
                    spinnerPane.setFailedReason(i18n("download.failed.refresh"));
                }
                spinnerPane.setLoading(false);
            }).start();
        }
    }

}
