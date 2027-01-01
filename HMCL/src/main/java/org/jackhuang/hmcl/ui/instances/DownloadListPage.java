// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.instances;

import com.jfoenix.controls.JFXButton;
import com.jfoenix.controls.JFXDialogLayout;
import com.jfoenix.controls.JFXListView;
import javafx.animation.PauseTransition;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.beans.InvalidationListener;
import javafx.beans.value.ChangeListener;
import javafx.beans.binding.Bindings;
import javafx.beans.binding.BooleanBinding;
import javafx.beans.property.*;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.collections.transformation.FilteredList;
import javafx.css.PseudoClass;
import javafx.event.EventHandler;
import javafx.geometry.Bounds;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Cursor;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.*;
import javafx.scene.transform.Scale;
import javafx.util.Duration;
import org.jackhuang.hmcl.addon.RemoteAddon;
import org.jackhuang.hmcl.addon.AddonProjectInfo;
import org.jackhuang.hmcl.addon.AddonProjectInfoRegistry;
import org.jackhuang.hmcl.addon.RemoteAddonRepository;
import org.jackhuang.hmcl.addon.mod.ModLoaderType;
import org.jackhuang.hmcl.addon.repository.CurseForgeRemoteAddonRepository;
import org.jackhuang.hmcl.addon.repository.ModrinthRemoteAddonRepository;
import org.jackhuang.hmcl.download.DownloadCandidates;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.game.*;
import org.jackhuang.hmcl.setting.DownloadProviders;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.ui.*;
import org.jackhuang.hmcl.ui.animation.AnimationUtils;
import org.jackhuang.hmcl.ui.construct.*;
import org.jackhuang.hmcl.ui.decorator.DecoratorPage;
import org.jackhuang.hmcl.ui.download.DownloadPage;
import org.jackhuang.hmcl.util.*;
import org.jackhuang.hmcl.util.i18n.I18n;
import org.jackhuang.hmcl.util.versioning.GameVersionNumber;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntPredicate;
import java.util.function.IntSupplier;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static org.jackhuang.hmcl.ui.FXUtils.ignoreEvent;
import static org.jackhuang.hmcl.util.i18n.I18n.i18n;

public class DownloadListPage extends Control implements DecoratorPage {
    protected final ReadOnlyObjectWrapper<State> state = new ReadOnlyObjectWrapper<>();
    private final BooleanProperty loading = new SimpleBooleanProperty(false);
    private final BooleanProperty failed = new SimpleBooleanProperty(false);
    private final boolean instanceSelection;
    private HMCLGameInstance.Optional instanceReference;
    private final IntegerProperty pageOffset = new SimpleIntegerProperty(0);
    private final IntegerProperty pageCount = new SimpleIntegerProperty(-1);
    private final ObservableList<RemoteAddon> items = FXCollections.observableArrayList();
    private GameInstanceID selectedInstance;
    /// Handles installations opened from this list, including dependencies of a different type.
    private final DownloadPage.DownloadCallback callback;
    private boolean targetChosen;
    protected final BooleanProperty supportChinese = new SimpleBooleanProperty();
    private final ObservableList<Node> actions = FXCollections.observableArrayList();
    protected final ListProperty<String> downloadSources = new SimpleListProperty<>(this, "downloadSources", FXCollections.observableArrayList());
    protected final StringProperty downloadSource = new SimpleStringProperty();
    private int searchID = 0;
    protected final RemoteAddonRepository repository;
    protected final @NotNull RemoteAddon.Type type;
    private final DownloadProvider downloadProvider;

    private Runnable retrySearch;

    /// Creates a catalog for the given search type, optionally showing an instance selector.
    /// The callback receives the project selected for installation, including its actual type.
    public DownloadListPage(@NotNull RemoteAddon.Type type, RemoteAddonRepository repository, DownloadPage.DownloadCallback callback, boolean instanceSelection) {
        this.type = Objects.requireNonNull(type);
        this.repository = repository;
        this.callback = Objects.requireNonNull(callback);
        this.instanceSelection = instanceSelection;
        this.downloadProvider = DownloadProviders.getDownloadProvider();
    }

    public DownloadProvider getDownloadProvider() {
        return downloadProvider;
    }

    public ObservableList<Node> getActions() {
        return actions;
    }

    public void loadInstance(HMCLGameInstance.Optional instance) {
        HMCLGameInstance.Optional previous = instanceReference;
        instanceReference = instance;

        if (instanceSelection) {
            HMCLGameRepository repository = instance.repository();
            if (previous == null || previous.repository() != repository) {
                targetChosen = false;
            }
            if (!targetChosen) {
                var repositorySelection = repository.getSelectedInstance();
                selectedInstance = repositorySelection != null ? repositorySelection.getId() : null;
            } else if (selectedInstance != null && repository.findInstance(selectedInstance) == null) {
                selectedInstance = null;
            }
        }
        refreshTarget();
    }

    public boolean isFailed() {
        return failed.get();
    }

    public BooleanProperty failedProperty() {
        return failed;
    }

    public void setFailed(boolean failed) {
        this.failed.set(failed);
    }

    public boolean isLoading() {
        return loading.get();
    }

    public BooleanProperty loadingProperty() {
        return loading;
    }

    public void setLoading(boolean loading) {
        this.loading.set(loading);
    }

    public void selectInstance(GameInstanceID instanceId) {
        FXUtils.runInFX(() -> {
            targetChosen = true;
            selectedInstance = instanceId;
            refreshTarget();
        });
    }

    private void refreshTarget() {
        if (getSkin() instanceof DownloadListPageSkin skin) {
            skin.filters.refreshTarget();
        }
    }

    /// Returns the installation callback shared by this catalog and its project pages.
    public DownloadPage.DownloadCallback getCallback() {
        return callback;
    }

    private void search(String gameVersion, Set<ModLoaderType> loaders, List<RemoteAddonRepository.Category> categories, int pageOffset,
                        String searchFilter, RemoteAddonRepository.SortType sort) {
        retrySearch = null;
        setLoading(true);
        setFailed(false);

        int currentSearchID = ++searchID;
        Task.supplyAsync(
                () -> repository.search(downloadProvider, type, gameVersion, loaders, categories, pageOffset, 50, searchFilter, sort, RemoteAddonRepository.SortOrder.DESC)
        ).whenCompleteAsync(Schedulers.javafx(), (result, exception) -> {
            if (searchID != currentSearchID) {
                return;
            }

            setLoading(false);
            if (exception == null) {
                items.setAll(result.results().toList());
                int totalPages = result.totalPages();
                if (totalPages >= 0 && pageOffset >= totalPages) {
                    this.pageOffset.set(Math.max(0, totalPages - 1));
                }
                pageCount.set(totalPages);
                failed.set(false);
            } else {
                failed.set(true);
                pageCount.set(-1);
                retrySearch = () -> search(gameVersion, loaders, categories, pageOffset, searchFilter, sort);
            }
        }).start();
    }

    protected String getLocalizedCategory(String category, Object self) {
        return repository instanceof ModrinthRemoteAddonRepository
                ? i18n("modrinth.category." + category)
                : i18n("curse.category." + category);
    }

    protected boolean shouldDisplayCategory(String category) {
        return !"minecraft".equals(category);
    }

    private String getLocalizedCategoryIndent(CategoryIndented category) {
        return StringUtils.repeats(' ', category.indent * 4) +
                (category.category() == null
                        ? i18n("curse.category.0")
                        : getLocalizedCategory(category.category().id(), category.category().self()));
    }

    protected String getLocalizedOfficialPage() {
        if (repository instanceof ModrinthRemoteAddonRepository) {
            return i18n("addon.modrinth");
        } else {
            return i18n("addon.curseforge");
        }
    }

    protected HMCLGameInstance.Optional getInstanceOptional() {
        if (instanceSelection) {
            return HMCLGameInstance.Optional.of(instanceReference.repository(), selectedInstance);
        } else {
            return instanceReference;
        }
    }

    @Override
    public ReadOnlyObjectProperty<State> stateProperty() {
        return state.getReadOnlyProperty();
    }

    @Override
    protected Skin<?> createDefaultSkin() {
        return new DownloadListPageSkin(this);
    }

    private static class DownloadListPageSkin extends SkinBase<DownloadListPage> {
        private final JFXListView<RemoteAddon> listView = new JFXListView<>();
        private final RemoteImageLoader iconLoader;
        private final CatalogFilters filters;
        private final Pane filterOverlay = new Pane();

        protected DownloadListPageSkin(DownloadListPage control) {
            super(control);

            listView.getStyleClass().add("no-horizontal-scrollbar");

            iconLoader = new RemoteImageLoader(control.downloadProvider) {
                @Override
                protected @NotNull Task<Image> createLoadTask(@NotNull DownloadCandidates urls) {
                    return FXUtils.getRemoteImageTask(urls, 80, 80, true, true);
                }
            };

            BorderPane pane = new BorderPane();

            filters = new CatalogFilters(this);
            pane.setTop(filters);
            BorderPane.setMargin(filters, new Insets(10, 10, 0, 10));
            HBox pagination = createPagination(filters::search);
            pagination.setAlignment(Pos.CENTER);
            BorderPane.setMargin(pagination, new Insets(0, 10, 8, 10));
            pane.setBottom(pagination);
            filters.refreshTarget();

            SpinnerPane spinnerPane = new SpinnerPane();
            pane.setCenter(spinnerPane);
            {
                spinnerPane.loadingProperty().bind(getSkinnable().loadingProperty());
                spinnerPane.failedReasonProperty().bind(
                        Bindings.createStringBinding(() -> {
                                    if (getSkinnable().isFailed()) {
                                        return i18n("download.failed.refresh");
                                    } else if (!getSkinnable().isLoading() && getSkinnable().pageCount.get() >= 0 && getSkinnable().items.isEmpty()) {
                                        return i18n("search.no_results_found");
                                    } else {
                                        return null;
                                    }
                                },
                                getSkinnable().failedProperty(),
                                getSkinnable().loadingProperty(),
                                getSkinnable().pageCount,
                                getSkinnable().items)
                );
                spinnerPane.setOnFailedAction(e -> {
                    if (getSkinnable().isFailed() && getSkinnable().retrySearch != null) {
                        getSkinnable().retrySearch.run();
                    }
                });

                spinnerPane.setContent(listView);
                Bindings.bindContent(listView.getItems(), getSkinnable().items);
                listView.setSelectionModel(new NoneMultipleSelectionModel<>());
                // ListViewBehavior would consume ESC pressed event, preventing us from handling it, so we ignore it here
                ignoreEvent(listView, KeyEvent.KEY_PRESSED, e -> e.getCode() == KeyCode.ESCAPE);
                listView.setCellFactory(x -> new DownloadListCell(getSkinnable(), listView, iconLoader));
            }

            filterOverlay.setPickOnBounds(false);
            this.getChildren().setAll(new StackPane(pane, filterOverlay));
        }

        @Override
        public void dispose() {
            filters.dispose();
            super.dispose();
        }

        private HBox createPagination(Runnable searchAction) {
            DownloadListPage page = getSkinnable();
            BooleanBinding unavailable = page.loading.or(page.pageCount.lessThanOrEqualTo(1));
            BooleanBinding atStart = unavailable.or(page.pageOffset.lessThanOrEqualTo(0));
            BooleanBinding atEnd = unavailable.or(page.pageOffset.greaterThanOrEqualTo(page.pageCount.subtract(1)));

            Label pageDescription = new Label();
            pageDescription.textProperty().bind(Bindings.createStringBinding(() -> {
                int pageCount = page.pageCount.get();
                return i18n("search.page_n", page.pageOffset.get() + 1, pageCount == -1 ? "-" : String.valueOf(pageCount));
            }, page.pageOffset, page.pageCount));

            return new HBox(8,
                    pageButton("search.first_page", atStart, () -> 0, searchAction),
                    pageButton("search.previous_page", atStart, () -> page.pageOffset.get() - 1, searchAction),
                    pageDescription,
                    pageButton("search.next_page", atEnd, () -> page.pageOffset.get() + 1, searchAction),
                    pageButton("search.last_page", atEnd, () -> page.pageCount.get() - 1, searchAction));
        }

        private JFXButton pageButton(String key, BooleanBinding disabled, IntSupplier offset, Runnable searchAction) {
            JFXButton button = FXUtils.newBorderButton(i18n(key));
            button.disableProperty().bind(disabled);
            button.setOnAction(event -> {
                getSkinnable().pageOffset.set(offset.getAsInt());
                searchAction.run();
            });
            return button;
        }
    }

    private record CategoryIndented(int indent, RemoteAddonRepository.Category category) {
        private static final CategoryIndented ALL = new CategoryIndented(0, null);
    }

    private static void resolveCategory(RemoteAddonRepository.Category category, int indent, List<CategoryIndented> result) {
        result.add(new CategoryIndented(indent, category));
        for (RemoteAddonRepository.Category subcategory : category.subcategories()) {
            resolveCategory(subcategory, indent + 1, result);
        }
    }

    private static final class CatalogFilters extends VBox {
        private static final @Unmodifiable List<ModLoaderType> LOADERS = List.of(
                ModLoaderType.FORGE, ModLoaderType.NEO_FORGE, ModLoaderType.FABRIC,
                ModLoaderType.QUILT, ModLoaderType.LITE_LOADER
        );

        private final DownloadListPageSkin skin;
        private final DownloadListPage page;
        private final FilterPopup popup;
        private final TextField query = new TextField();
        private final PauseTransition searchDelay = new PauseTransition(Duration.millis(350));
        private final FilterChip targetChip;
        private final FilterChip versionChip;
        private final FilterChip loaderChip;
        private final FilterChip categoryChip;
        private final FilterChip sourceChip;
        private final FilterChip sortChip;
        private final ObservableList<CategoryIndented> categories = FXCollections.observableArrayList();
        private final ObservableList<ModLoaderType> loaderChoices = FXCollections.observableArrayList(ModLoaderType.UNKNOWN);
        private HMCLGameInstance target;
        private boolean targetInitialized;
        private String gameVersion = "";
        private String searchTerm = "";
        private final Set<ModLoaderType> selectedLoaders = new LinkedHashSet<>();
        private final Set<CategoryIndented> selectedCategories = new LinkedHashSet<>();
        private final ChangeListener<String> sourceListener;
        private RemoteAddonRepository.SortType sort = RemoteAddonRepository.SortType.RELEVANCY;
        private int categoryRequest;

        private CatalogFilters(DownloadListPageSkin skin) {
            super(10);
            this.skin = skin;
            this.page = skin.getSkinnable();
            popup = new FilterPopup(skin.filterOverlay);
            sourceListener = (observable, previous, source) -> {
                popup.close();
                updateLoaderChoices();
                loadCategories();
                applyFilters();
            };
            getStyleClass().add("addon-search-panel");

            String resource = i18n(switch (page.type) {
                case MOD -> "mods";
                case MODPACK -> "modpack";
                case RESOURCE_PACK -> "resourcepack";
                case SHADER_PACK -> "download.shader";
                case WORLD -> "world";
                case CUSTOMIZATION -> "download.content";
            });
            String prompt = i18n("addon.search.query", resource);
            query.setPromptText(prompt);
            query.setAccessibleText(prompt);
            query.setAccessibleHelp(i18n(page.supportChinese.get() ? "search.hint.chinese" : "search.hint.english"));
            searchDelay.setOnFinished(event -> {
                if (!searchTerm.equals(query.getText().strip())) {
                    applyFilters();
                }
            });
            query.textProperty().addListener((observable, previous, value) -> searchDelay.playFromStart());
            query.setOnAction(event -> applyFilters());
            HBox.setHgrow(query, Priority.ALWAYS);
            Button clearQuery = new Button("", SVG.CLOSE.createIcon(16));
            clearQuery.getStyleClass().add("addon-search-clear");
            clearQuery.setAccessibleText(i18n("button.clear") + " " + i18n("search"));
            clearQuery.visibleProperty().bind(query.textProperty().isNotEmpty());
            clearQuery.managedProperty().bind(clearQuery.visibleProperty());
            clearQuery.setOnAction(event -> {
                query.clear();
                applyFilters();
            });
            HBox searchField = new HBox(4, SVG.SEARCH.createIcon(20), query, clearQuery);
            searchField.getStyleClass().add("addon-search-field");
            searchField.setAlignment(Pos.CENTER_LEFT);

            targetChip = new FilterChip("addon.search.target", i18n("addon.search.target_prompt"));
            targetChip.button.setOnAction(event -> chooseTarget());
            targetChip.button.setDisable(!page.instanceSelection);
            targetChip.setClearAction(() -> page.selectInstance(null));

            versionChip = new FilterChip("world.game_version", i18n("addon.search.version_prompt"));
            versionChip.button.setOnAction(event -> popup.showSearchable(versionChip,
                    FXCollections.observableArrayList(GameVersionNumber.getDefaultGameVersions()), gameVersion,
                    i18n("addon.search.version_hint"), this::setVersion));
            versionChip.setClearAction(() -> setVersion(""));

            loaderChip = new FilterChip("addon.search.loader");
            loaderChoices.addAll(LOADERS);
            bindMultipleChoice(loaderChip, loaderChoices, ModLoaderType.UNKNOWN, ModLoaderType::displayName,
                    selectedLoaders, count -> true);

            categoryChip = new FilterChip("addon.category", i18n("addon.search.category_prompt"));
            categoryChip.button.setMaxWidth(172);
            bindMultipleChoice(categoryChip, categories, CategoryIndented.ALL, page::getLocalizedCategoryIndent,
                    selectedCategories, this::canAddCategory);

            sourceChip = new FilterChip("settings.launcher.download_source");
            sourceChip.button.setDisable(page.downloadSources.size() <= 1);
            sourceChip.button.setOnAction(event -> popup.showSingle(sourceChip, page.downloadSources,
                    I18n::i18n, page.downloadSource.get(), page.downloadSource::set));

            sortChip = new FilterChip("search.sort");
            sortChip.button.setOnAction(event -> popup.showSingle(sortChip,
                    FXCollections.observableArrayList(RemoteAddonRepository.SortType.values()),
                    CatalogFilters::sortName, sort, this::setSort));
            sortChip.setClearAction(() -> setSort(RemoteAddonRepository.SortType.RELEVANCY));

            HBox targetGroup = labelledFilter("addon.search.group.target", targetChip);
            targetGroup.visibleProperty().bind(targetChip.visibleProperty());
            targetGroup.managedProperty().bind(targetGroup.visibleProperty());
            FlowPane.setMargin(targetGroup, new Insets(0, 10, 0, 0));
            HBox filterStart = labelledFilter("addon.search.group.filters", versionChip);
            FlowPane filters = new FlowPane(8, 6, targetGroup, filterStart, categoryChip, sourceChip, sortChip);
            if (page.type == RemoteAddon.Type.MOD || page.type == RemoteAddon.Type.MODPACK) {
                filters.getChildren().add(2, loaderChip);
            }
            filters.setAlignment(Pos.CENTER_LEFT);
            HBox actions = new HBox(8);
            actions.setAlignment(Pos.CENTER_RIGHT);
            actions.setMinWidth(Region.USE_PREF_SIZE);
            Bindings.bindContent(actions.getChildren(), page.actions);
            actions.visibleProperty().bind(Bindings.isNotEmpty(page.actions));
            actions.managedProperty().bind(actions.visibleProperty());

            searchField.setMinWidth(0);
            HBox.setHgrow(searchField, Priority.ALWAYS);
            HBox searchRow = new HBox(8, searchField, actions);
            searchRow.setAlignment(Pos.CENTER_LEFT);
            getChildren().setAll(searchRow, filters);

            page.downloadSource.addListener(sourceListener);
            updateTargetChip();
            versionChip.setValue(gameVersion, false);
            updateLoaderChoices();
            sortChip.setValue(sortName(sort), false);
            loadCategories();
        }

        private void dispose() {
            page.downloadSource.removeListener(sourceListener);
            categoryRequest++;
            searchDelay.stop();
            popup.close();
            popup.finishClosing();
        }

        private <T> void bindMultipleChoice(FilterChip chip, ObservableList<T> choices, T all, Function<T, String> label,
                                            Set<T> selected, IntPredicate canAdd) {
            Consumer<T> toggle = choice -> {
                if (all.equals(choice)) {
                    selected.clear();
                } else if (!selected.remove(choice)) {
                    if (!canAdd.test(selected.size())) {
                        return;
                    }
                    selected.add(choice);
                }
                chip.setSelections(selected.stream().map(label).map(String::stripLeading).toList());
                applyFilters();
            };
            chip.button.setOnAction(event -> popup.showMultiple(chip, choices, all,
                    choice -> all.equals(choice) ? i18n("curse.category.0") : label.apply(choice), selected, toggle));
            chip.setClearAction(() -> toggle.accept(all));
        }

        private static HBox labelledFilter(String key, FilterChip chip) {
            Label label = new Label(i18n(key));
            label.getStyleClass().add("addon-filter-heading");
            label.setLabelFor(chip.button);
            HBox group = new HBox(8, label, chip);
            group.setAlignment(Pos.CENTER_LEFT);
            return group;
        }

        private void refreshTarget() {
            if (page.instanceReference == null) {
                return;
            }

            HMCLGameInstance selected = page.getInstanceOptional().instance();
            if (targetInitialized && target == selected) {
                return;
            }

            target = selected;
            targetInitialized = true;
            gameVersion = selected != null && !GameVersionNumber.unknown().equals(selected.getVersion())
                    ? selected.getVersion().toString() : "";
            selectedLoaders.clear();
            if (selected != null && page.type == RemoteAddon.Type.MOD) {
                var instanceLoaders = selected.getModLoaders();
                loaderChoices.stream()
                        .filter(loader -> loader != ModLoaderType.UNKNOWN && instanceLoaders.contains(loader))
                        .forEach(selectedLoaders::add);
                if (selectedLoaders.isEmpty() && instanceLoaders.contains(ModLoaderType.CLEANROOM)) {
                    selectedLoaders.add(ModLoaderType.FORGE);
                }
            }
            updateTargetChip();
            versionChip.setValue(gameVersion, !gameVersion.isEmpty());
            updateLoaderChip();
            applyFilters();
        }

        private void updateLoaderChoices() {
            boolean supportsLegacyFabric = page.type == RemoteAddon.Type.MOD
                    && (page.repository instanceof ModrinthRemoteAddonRepository || "addon.modrinth".equals(page.downloadSource.get()));
            ModLoaderType legacyFabric = ModLoaderType.LEGACY_FABRIC;
            if (supportsLegacyFabric && !loaderChoices.contains(legacyFabric)) {
                loaderChoices.add(legacyFabric);
                if (target != null && target.getModLoaders().contains(legacyFabric)) {
                    selectedLoaders.add(legacyFabric);
                }
            } else if (!supportsLegacyFabric) {
                loaderChoices.remove(legacyFabric);
                selectedLoaders.remove(legacyFabric);
            }
            updateLoaderChip();
        }

        private void updateLoaderChip() {
            loaderChip.setSelections(selectedLoaders.stream().map(ModLoaderType::displayName).toList());
        }

        private void updateTargetChip() {
            targetChip.setVisible(page.instanceSelection || target != null);
            targetChip.setManaged(targetChip.isVisible());
            targetChip.setValue(target != null ? target.getId().toString() : "", target != null && page.instanceSelection);
            targetChip.button.setContentDisplay(target == null ? ContentDisplay.RIGHT : ContentDisplay.LEFT);
            if (target != null) {
                ImageView icon = new ImageView(target.getIconImage());
                icon.setFitWidth(16);
                icon.setFitHeight(16);
                icon.setPreserveRatio(true);
                targetChip.button.setGraphic(icon);
            }
        }

        private static String sortName(RemoteAddonRepository.SortType sort) {
            return i18n("addon.sort." + sort.name().toLowerCase(Locale.ROOT));
        }

        private void setVersion(String value) {
            gameVersion = value.strip();
            versionChip.setValue(gameVersion, !gameVersion.isEmpty());
            applyFilters();
        }

        private void setSort(RemoteAddonRepository.SortType value) {
            sort = value;
            sortChip.setValue(sortName(sort), sort != RemoteAddonRepository.SortType.RELEVANCY);
            applyFilters();
        }

        private boolean canAddCategory(int count) {
            boolean curseForge = page.repository instanceof CurseForgeRemoteAddonRepository
                    || "addon.curseforge".equals(page.downloadSource.get());
            if (curseForge && count >= CurseForgeRemoteAddonRepository.MAX_SEARCH_CATEGORIES) {
                Controllers.showToast(i18n("addon.search.category_limit", CurseForgeRemoteAddonRepository.MAX_SEARCH_CATEGORIES));
                return false;
            }
            return true;
        }

        private void applyFilters() {
            searchDelay.stop();
            searchTerm = query.getText().strip();
            page.pageOffset.set(0);
            search();
        }

        private void search() {
            if (page.instanceReference != null) {
                skin.iconLoader.clearInvalidCache();
                skin.listView.scrollTo(0);
                var categories = selectedCategories.stream().map(CategoryIndented::category).toList();
                page.search(gameVersion, Set.copyOf(selectedLoaders), categories, page.pageOffset.get(), searchTerm, sort);
            }
        }

        private void loadCategories() {
            int request = ++categoryRequest;
            selectedCategories.clear();
            categories.setAll(CategoryIndented.ALL);
            categoryChip.button.setDisable(true);
            categoryChip.setSelections(List.of());
            sourceChip.setValue(page.getLocalizedOfficialPage(), false);
            Task.supplyAsync(() -> {
                List<CategoryIndented> result = new ArrayList<>();
                result.add(CategoryIndented.ALL);
                try (var stream = page.repository.getCategories(page.type)) {
                    stream.forEach(item -> resolveCategory(item, 0, result));
                }
                return result;
            }).whenCompleteAsync(Schedulers.javafx(), (result, failure) -> {
                if (request == categoryRequest) {
                    if (failure == null) {
                        categories.setAll(result);
                    }
                    categoryChip.button.setDisable(false);
                    categoryChip.setSelections(List.of());
                }
            }).start();
        }

        private void chooseTarget() {
            if (page.instanceReference == null) {
                return;
            }

            HMCLGameRepository repository = page.instanceReference.repository();
            JFXDialogLayout dialog = new JFXDialogLayout();
            dialog.setHeading(new Label(i18n("addon.search.target")));
            VBox rows = new VBox(4);
            repository.getDisplayInstances().forEach(instance -> {
                String loaders = instance.getModLoaders().stream()
                        .map(ModLoaderType::displayName)
                        .collect(Collectors.joining(", "));
                TwoLineListItem item = new TwoLineListItem();
                item.setTitle(instance.getId().toString());
                item.setSubtitle(loaders.isEmpty() ? instance.getVersion().toString() : instance.getVersion() + " · " + loaders);
                ImageView icon = new ImageView(instance.getIconImage());
                icon.setFitWidth(32);
                icon.setFitHeight(32);
                icon.setPreserveRatio(true);
                item.setLeading(icon);
                TwoLineListItem.setMargin(icon, new Insets(0, 10, 0, 0));
                Button row = new Button();
                row.getStyleClass().add("addon-target-option");
                if (instance == target) {
                    row.getStyleClass().add("addon-target-selected");
                }
                row.setGraphic(item);
                row.setAccessibleText(item.getTitleLabel().getText() + ", " + item.getSubtitleLabel().getText());
                row.setMaxWidth(Double.MAX_VALUE);
                item.prefWidthProperty().bind(row.widthProperty().subtract(20));
                row.setOnAction(event -> {
                    dialog.fireEvent(new DialogCloseEvent());
                    if (repository == page.instanceReference.repository()) {
                        page.selectInstance(instance.getId());
                    }
                });
                rows.getChildren().add(row);
            });
            if (rows.getChildren().isEmpty()) {
                rows.getChildren().add(new Label(i18n("addon.search.no_targets")));
            }
            ScrollPane scroll = new ScrollPane(rows);
            scroll.getStyleClass().add("addon-target-list");
            scroll.setFitToWidth(true);
            scroll.setPrefViewportWidth(360);
            scroll.setPrefViewportHeight(Math.min(320, rows.getChildren().size() * 56));
            scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
            ScrollUtils.installSmoothScrolling(scroll);
            dialog.setBody(scroll);

            JFXButton cancel = new JFXButton(i18n("button.cancel"));
            cancel.getStyleClass().add("dialog-cancel");
            cancel.setOnAction(event -> dialog.fireEvent(new DialogCloseEvent()));
            FXUtils.onEscPressed(dialog, cancel::fire);
            dialog.setActions(cancel);
            Controllers.dialog(dialog);
        }
    }

    private static final class FilterPopup {
        private static final PseudoClass EXPANDED = PseudoClass.getPseudoClass("expanded");
        private final Pane overlay;
        private Button popupAnchor;
        private Runnable releasePopup;
        private Timeline closing;
        private VBox closingContent;

        private FilterPopup(Pane overlay) {
            this.overlay = overlay;
        }

        private void showSearchable(FilterChip chip, ObservableList<String> versions, String selected,
                                    String prompt, Consumer<String> select) {
            var matches = new FilteredList<>(versions);
            TextField input = new TextField(selected);
            input.setPromptText(prompt);
            input.setAccessibleText(chip.button.getAccessibleText());
            input.setOnAction(event -> {
                close();
                chip.button.requestFocus();
                select.accept(input.getText());
            });
            input.textProperty().addListener((observable, oldValue, value) -> {
                String fragment = value.strip().toLowerCase(Locale.ROOT);
                matches.setPredicate(version -> version.toLowerCase(Locale.ROOT).contains(fragment));
            });
            show(chip, matches, Function.identity(), selected, selected::equals, select, false, input);
        }

        private <T> void showSingle(FilterChip chip, ObservableList<T> choices, Function<T, String> label,
                                    T selected, Consumer<T> select) {
            show(chip, choices, label, selected, value -> Objects.equals(value, selected), select, false, null);
        }

        private <T> void showMultiple(FilterChip chip, ObservableList<T> choices, T all, Function<T, String> label,
                                      Set<T> selected, Consumer<T> select) {
            show(chip, choices, label, selected.stream().findFirst().orElse(all),
                    value -> all.equals(value) ? selected.isEmpty() : selected.contains(value),
                    select, true, null);
        }

        private <T> void show(FilterChip chip, ObservableList<T> choices, Function<T, String> label,
                              T selected, Predicate<T> checked, Consumer<T> select, boolean multiple, TextField input) {
            Button anchor = chip.button;
            boolean sameAnchor = popupAnchor == anchor;
            close();
            Scene scene = anchor.getScene();
            if (sameAnchor || scene == null) {
                return;
            }

            ListView<T> list = new ListView<>(choices);
            list.getStyleClass().addAll("addon-filter-options", "no-horizontal-scrollbar");
            list.setAccessibleText(anchor.getAccessibleText());
            list.setFixedCellSize(multiple ? 28 : 30);
            list.setMinHeight(0);
            list.prefHeightProperty().bind(Bindings.max(1, Bindings.size(choices)).multiply(list.getFixedCellSize()));
            list.setPlaceholder(new Label(i18n("search.no_results_found")));
            Consumer<T> choose = value -> {
                if (!multiple) {
                    close();
                    anchor.requestFocus();
                }
                select.accept(value);
                if (multiple) {
                    list.refresh();
                }
            };
            list.setCellFactory(view -> {
                ListCell<T> cell = new ListCell<>() {
                    private final Label name = new Label();
                    private final Node check = SVG.CHECK.createIcon(15);
                    private final HBox row = new HBox(7, name, check);

                    {
                        row.getStyleClass().add("addon-filter-option");
                        row.setAlignment(Pos.CENTER_LEFT);
                        row.setMouseTransparent(true);
                        row.prefWidthProperty().bind(widthProperty()
                                .subtract(Bindings.createDoubleBinding(() -> getInsets().getLeft() + getInsets().getRight(), insetsProperty())));
                        name.setMinWidth(0);
                        name.setMaxWidth(Double.MAX_VALUE);
                        name.setTextOverrun(OverrunStyle.ELLIPSIS);
                        HBox.setHgrow(name, Priority.ALWAYS);
                    }

                    @Override
                    protected void updateItem(T item, boolean empty) {
                        super.updateItem(item, empty);
                        String text = empty ? null : label.apply(item);
                        name.setText(text);
                        setAccessibleText(text);
                        check.setVisible(!empty && checked.test(item));
                        setGraphic(empty ? null : row);
                    }
                };
                cell.setOnMouseClicked(event -> {
                    if (event.getButton() == MouseButton.PRIMARY && !cell.isEmpty()) {
                        choose.accept(cell.getItem());
                    }
                });
                return cell;
            });
            list.setOnKeyPressed(event -> {
                T value = list.getSelectionModel().getSelectedItem();
                if ((event.getCode() == KeyCode.ENTER || multiple && event.getCode() == KeyCode.SPACE) && value != null) {
                    choose.accept(value);
                    event.consume();
                }
            });
            VBox content = new VBox(4);
            Scale reveal = new Scale(1, 1);
            content.getTransforms().add(reveal);
            content.getStyleClass().add("addon-filter-popup");
            content.setPadding(new Insets(6));
            if (input != null) {
                input.setPrefHeight(32);
                input.setMinHeight(32);
                input.setMaxHeight(32);
                content.getChildren().add(input);
                input.setOnKeyPressed(event -> {
                    if (event.getCode() == KeyCode.DOWN && !choices.isEmpty()) {
                        list.requestFocus();
                        list.getSelectionModel().selectFirst();
                        event.consume();
                    }
                });
            }
            content.getChildren().add(list);
            content.setManaged(false);
            overlay.getChildren().add(content);
            if (!positionChoices(anchor, content, list, reveal, input != null)) {
                overlay.getChildren().remove(content);
                return;
            }

            Timeline opening = AnimationUtils.isAnimationEnabled()
                    ? AnimationUtils.popupOpening(content, reveal, false)
                    : null;
            InvalidationListener reposition = observable -> {
                if (!positionChoices(anchor, content, list, reveal, input != null)) {
                    close();
                }
            };
            EventHandler<MouseEvent> outsideClick = event -> {
                if (event.getTarget() instanceof Node node && !containsNode(content, node) && !containsNode(anchor, node)) {
                    close();
                }
            };
            EventHandler<KeyEvent> escape = event -> {
                if (event.getCode() == KeyCode.ESCAPE) {
                    close();
                    anchor.requestFocus();
                    event.consume();
                }
            };
            popupAnchor = anchor;
            chip.pseudoClassStateChanged(EXPANDED, true);
            releasePopup = () -> {
                chip.pseudoClassStateChanged(EXPANDED, false);
                overlay.layoutBoundsProperty().removeListener(reposition);
                anchor.localToSceneTransformProperty().removeListener(reposition);
                anchor.sceneProperty().removeListener(reposition);
                list.prefHeightProperty().removeListener(reposition);
                scene.removeEventFilter(MouseEvent.MOUSE_PRESSED, outsideClick);
                scene.removeEventFilter(KeyEvent.KEY_PRESSED, escape);
                content.setMouseTransparent(true);
                if (containsNode(content, scene.getFocusOwner())) {
                    anchor.requestFocus();
                }
                hide(content, reveal, opening);
            };
            overlay.layoutBoundsProperty().addListener(reposition);
            anchor.localToSceneTransformProperty().addListener(reposition);
            anchor.sceneProperty().addListener(reposition);
            list.prefHeightProperty().addListener(reposition);
            scene.addEventFilter(MouseEvent.MOUSE_PRESSED, outsideClick);
            scene.addEventFilter(KeyEvent.KEY_PRESSED, escape);

            if (opening != null) {
                opening.playFromStart();
                opening.jumpTo(Duration.ZERO);
            }

            Platform.runLater(() -> {
                if (content.getParent() == null || content.isMouseTransparent()) {
                    return;
                }
                if (input != null) {
                    input.requestFocus();
                    input.selectAll();
                } else {
                    int index = choices.indexOf(selected);
                    if (index >= 0) {
                        list.getSelectionModel().select(index);
                        list.scrollTo(Math.max(0, index - 2));
                    }
                    list.requestFocus();
                }
            });
        }

        private void close() {
            if (releasePopup != null) {
                Runnable release = releasePopup;
                releasePopup = null;
                popupAnchor = null;
                release.run();
            }
        }

        private void hide(VBox content, Scale reveal, Timeline opening) {
            finishClosing();
            if (opening == null) {
                overlay.getChildren().remove(content);
                return;
            }

            double opacity = content.getOpacity();
            double scale = reveal.getY();
            opening.stop();
            if (content.getScene() == null || opacity <= 0) {
                overlay.getChildren().remove(content);
                return;
            }

            content.setOpacity(opacity);
            reveal.setY(scale);
            closingContent = content;
            closing = AnimationUtils.popupClosing(content, reveal, false);
            closing.setOnFinished(event -> finishClosing());
            closing.play();
        }

        private void finishClosing() {
            if (closing != null) {
                closing.stop();
                overlay.getChildren().remove(closingContent);
                closing = null;
                closingContent = null;
            }
        }

        private static boolean containsNode(Node ancestor, Node node) {
            for (Node current = node; current != null; current = current.getParent()) {
                if (current == ancestor) {
                    return true;
                }
            }
            return false;
        }

        private boolean positionChoices(Button anchor, VBox content, ListView<?> list, Scale reveal, boolean hasInput) {
            if (anchor.getScene() == null || anchor.getScene() != overlay.getScene()) {
                return false;
            }

            Bounds chipBounds = overlay.sceneToLocal(anchor.localToScene(anchor.getLayoutBounds()));
            double below = chipBounds.getMaxY() + 4;
            double above = chipBounds.getMinY() - 4;
            double chromeHeight = hasInput ? 48 : 12;
            double preferredListHeight = Math.min(8 * list.getFixedCellSize(), list.getPrefHeight());
            double preferredHeight = preferredListHeight + chromeHeight;
            double roomBelow = overlay.getHeight() - 8 - below;
            double roomAbove = above - 8;
            boolean openAbove = roomBelow < preferredHeight && roomAbove > roomBelow;
            double availableHeight = openAbove ? roomAbove : roomBelow;
            double width = Math.min(overlay.getWidth() - 20, hasInput || list.getItems().size() > 8 ? 192 : 164);
            if (width <= 0 || availableHeight <= chromeHeight) {
                return false;
            }

            double listHeight = Math.min(preferredListHeight, availableHeight - chromeHeight);
            double height = listHeight + chromeHeight;
            list.setMaxHeight(listHeight);
            double x = MathUtils.clamp(chipBounds.getMinX(), 10, overlay.getWidth() - 10 - width);
            double y = openAbove ? above - height : below;
            content.resizeRelocate(x, y, width, height);
            reveal.setPivotY(openAbove ? height : 0);
            return true;
        }

    }

    private static final class FilterChip extends HBox {
        private static final PseudoClass PLACEHOLDER = PseudoClass.getPseudoClass("placeholder");
        private static final PseudoClass INTERACTIVE = PseudoClass.getPseudoClass("interactive");
        private final String label;
        private final String prompt;
        private final Button button = new Button();
        private final Button clear = new Button("", SVG.CLOSE.createIcon(14));
        private final Label count = new Label();
        private final HBox indicator = new HBox(2, count, SVG.ARROW_DROP_DOWN.createIcon(12));

        private FilterChip(String labelKey) {
            this(labelKey, i18n(labelKey) + "…");
        }

        private FilterChip(String labelKey, String prompt) {
            label = i18n(labelKey);
            this.prompt = prompt;
            getStyleClass().add("addon-filter-chip");
            setAlignment(Pos.CENTER_LEFT);
            button.setMaxWidth(200);
            button.setMinWidth(0);
            button.setTextOverrun(OverrunStyle.ELLIPSIS);
            Tooltip tooltip = new Tooltip();
            tooltip.textProperty().bind(button.accessibleTextProperty());
            button.setTooltip(tooltip);
            button.setContentDisplay(ContentDisplay.RIGHT);
            count.getStyleClass().add("addon-filter-count");
            count.managedProperty().bind(count.visibleProperty());
            indicator.setAlignment(Pos.CENTER);
            clear.getStyleClass().add("addon-filter-clear");
            clear.setAccessibleText(i18n("button.clear") + " " + label);
            clear.managedProperty().bind(clear.visibleProperty());
            getChildren().addAll(button, clear);
        }

        private void setClearAction(Runnable action) {
            clear.setOnAction(event -> action.run());
        }

        private void setSelections(List<String> names) {
            int visibleCount = Math.min(2, names.size());
            setValue(String.join(" / ", names.subList(0, visibleCount)),
                    String.join(" / ", names), !names.isEmpty(), names.size() - visibleCount);
        }

        private void setValue(String value, boolean clearable) {
            setValue(value, value, clearable, 0);
        }

        private void setValue(String value, String fullValue, boolean clearable, int hiddenCount) {
            button.setText(value.isEmpty() ? prompt : value);
            pseudoClassStateChanged(PLACEHOLDER, value.isEmpty());
            button.setAccessibleText(fullValue.isEmpty() ? label : label + " · " + fullValue);
            count.setText("+" + hiddenCount);
            count.setVisible(hiddenCount > 0);
            boolean interactive = !button.isDisabled();
            button.setGraphic(interactive ? indicator : null);
            clear.setVisible(clearable);
            pseudoClassStateChanged(INTERACTIVE, interactive);
            pseudoClassStateChanged(PseudoClass.getPseudoClass("active"), !value.isEmpty() && interactive);
        }
    }

    private static final class DownloadListCell extends ListCell<RemoteAddon> {
        private final DownloadListPage page;
        private final JFXListView<RemoteAddon> listView;
        private final RemoteImageLoader iconLoader;

        private static final Insets PADDING = new Insets(9, 9, 0, 9);
        private static final Insets LAST_PADDING = new Insets(9, 9, 9, 9);

        private final RipplerContainer graphic;
        private final StackPane wrapper = new StackPane();

        private final TwoLineListItem content = new TwoLineListItem();
        private final ImageContainer imageContainer = new ImageContainer(40);

        /// Creates a download card with its icon and text laid out by the same row.
        private DownloadListCell(DownloadListPage page, JFXListView<RemoteAddon> listView, RemoteImageLoader iconLoader) {
            this.page = page;
            this.listView = listView;
            this.iconLoader = iconLoader;

            setPadding(PADDING);

            content.setPadding(new Insets(8));
            content.setCursor(Cursor.HAND);
            TwoLineListItem.setMargin(imageContainer, new Insets(0, 8, 0, 0));
            imageContainer.setMouseTransparent(true);
            content.setLeading(imageContainer);

            this.graphic = new RipplerContainer(content);
            wrapper.getChildren().setAll(this.graphic);
            wrapper.getStyleClass().add("card-no-padding");

            graphic.setOnAction(event -> {
                RemoteAddon item = getItem();
                if (item != null) {
                    Controllers.navigate(new AddonDownloadPage(page, item, page.getInstanceOptional(), page.callback));
                }
            });

            setPrefWidth(0);

            FXUtils.limitCellWidth(listView, this);
        }

        /// Updates addon text and replaces category tags together so their labels can be reused.
        @Override
        protected void updateItem(@Nullable RemoteAddon item, boolean empty) {
            @Nullable RemoteAddon oldItem = getItem();
            boolean oldEmpty = isEmpty();

            super.updateItem(item, empty);

            if (oldItem == item && oldEmpty == empty) return;

            this.graphic.resetFeedback();

            if (empty || item == null) {
                setGraphic(null);
            } else {
                setPadding(
                        getIndex() == listView.getItems().size() - 1
                                ? LAST_PADDING
                                : PADDING
                );

                @Nullable AddonProjectInfoRegistry<?> registry = AddonProjectInfoRegistry.getByAddonType(page.type);
                @Nullable AddonProjectInfo mod = registry != null ? registry.getInfoByCurseForgeId(item.slug()) : null;
                content.setTitle(mod != null && I18n.isUseChinese() ? mod.displayName() : item.title());
                @Nullable String description = item.description();
                if (description != null) {
                    description = description.replaceAll("\\R", " ");
                }
                content.setSubtitle(description);
                content.getTags().setAll(item.categories().stream()
                        .filter(page::shouldDisplayCategory)
                        .map(category -> new Tag(page.getLocalizedCategory(category, null)))
                        .toList());
                iconLoader.load(imageContainer.imageProperty(), item.iconUrl());
                setGraphic(wrapper);
            }
        }
    }
}
