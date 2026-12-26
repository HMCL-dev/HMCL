// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.main;

import javafx.beans.property.ReadOnlyObjectProperty;
import javafx.beans.property.ReadOnlyObjectWrapper;
import org.jackhuang.hmcl.game.HMCLGameInstance;
import org.jackhuang.hmcl.game.HMCLGameRepository;
import org.jackhuang.hmcl.setting.GameDirectoryManager;
import org.jackhuang.hmcl.setting.GameSettings;
import org.jackhuang.hmcl.ui.SVG;
import org.jackhuang.hmcl.ui.animation.TransitionPane;
import org.jackhuang.hmcl.ui.construct.Navigator;
import org.jackhuang.hmcl.ui.construct.PageAware;
import org.jackhuang.hmcl.ui.construct.TabController;
import org.jackhuang.hmcl.ui.construct.TabItem;
import org.jackhuang.hmcl.ui.decorator.DecoratorAnimatedPage;
import org.jackhuang.hmcl.ui.decorator.DecoratorPage;
import org.jackhuang.hmcl.ui.game.GameSettingsPage;

import java.util.Locale;

import static org.jackhuang.hmcl.util.i18n.I18n.i18n;

public class LauncherSettingsPage extends DecoratorAnimatedPage implements DecoratorPage, PageAware {
    private final ReadOnlyObjectWrapper<State> state = new ReadOnlyObjectWrapper<>(State.fromTitle(i18n("settings")));
    /// Manages tab selection and content transitions independently of the sidebar.
    private final TabController tabController;
    /// The tab for editing game settings presets.
    private final TabItem<GameSettingsPage<GameSettings.Preset>> gameTab;
    /// The tab whose content manages installed Java runtimes.
    private final TabItem<JavaManagementPage> javaManagementTab;
    /// The tab for general launcher settings.
    private final TabItem<SettingsPage> settingsTab;
    /// The tab for launcher appearance settings.
    private final TabItem<PersonalizationPage> personalizationTab;
    /// The tab for download settings.
    private final TabItem<DownloadSettingsPage> downloadTab;
    /// The tab displaying launcher help.
    private final TabItem<HelpPage> helpTab;
    /// The tab displaying launcher information.
    private final TabItem<AboutPage> aboutTab;
    /// The tab displaying feedback and contact information.
    private final TabItem<FeedbackPage> feedbackTab;
    /// The tab for language.
    private final TabItem<LanguageSettingsPage> languageTab;

    private final TransitionPane transitionPane = new TransitionPane();

    /// Creates the settings tabs and fills the shared navigation sidebar.
    public LauncherSettingsPage() {
        gameTab = new TabItem<>(() -> new GameSettingsPage<>(GameSettings.Preset.class, null));
        javaManagementTab = new TabItem<>(JavaManagementPage::new);
        settingsTab = new TabItem<>(SettingsPage::new);
        languageTab = new TabItem<>(LanguageSettingsPage::new);
        personalizationTab = new TabItem<>(PersonalizationPage::new);
        downloadTab = new TabItem<>(DownloadSettingsPage::new);
        helpTab = new TabItem<>(HelpPage::new);
        feedbackTab = new TabItem<>(FeedbackPage::new);
        aboutTab = new TabItem<>(AboutPage::new);
        tabController = new TabController(transitionPane, gameTab, javaManagementTab, settingsTab, languageTab, personalizationTab,
                downloadTab,
                helpTab,
                feedbackTab,
                aboutTab);

        tabController.selectTab(gameTab);
        addEventHandler(Navigator.NavigationEvent.NAVIGATED, event -> gameTab.getNode().loadInstance(HMCLGameInstance.Optional.empty(GameDirectoryManager.getSelectedRepository())));

        getSidebar()
                .addNavigationDrawerTab(tabController, gameTab, i18n("settings.type.global.manage"), SVG.STADIA_CONTROLLER, SVG.STADIA_CONTROLLER_FILL)
                .addNavigationDrawerTab(tabController, javaManagementTab, i18n("java.management"), SVG.LOCAL_CAFE, SVG.LOCAL_CAFE_FILL)
                .startCategory(i18n("launcher").toUpperCase(Locale.ROOT))
                .addNavigationDrawerTab(tabController, settingsTab, i18n("settings.launcher.general"), SVG.TUNE)
                .addNavigationDrawerTab(tabController, languageTab, i18n("settings.launcher.language"), SVG.TRANSLATE)
                .addNavigationDrawerTab(tabController, personalizationTab, i18n("settings.launcher.appearance"), SVG.STYLE, SVG.STYLE_FILL)
                .addNavigationDrawerTab(tabController, downloadTab, i18n("download"), SVG.DOWNLOAD)
                .startCategory(i18n("help").toUpperCase(Locale.ROOT))
                .addNavigationDrawerTab(tabController, helpTab, i18n("help"), SVG.HELP, SVG.HELP_FILL)
                .addNavigationDrawerTab(tabController, feedbackTab, i18n("contact"), SVG.FEEDBACK, SVG.FEEDBACK_FILL)
                .addNavigationDrawerTab(tabController, aboutTab, i18n("about"), SVG.INFO, SVG.INFO_FILL);

        setContent(transitionPane);
    }

    @Override
    public void onPageShown() {
        tabController.onPageShown();
    }

    @Override
    public void onPageHidden() {
        tabController.onPageHidden();
    }

    public void showGameSettings(HMCLGameRepository repository) {
        gameTab.getNode().loadInstance(HMCLGameInstance.Optional.empty(repository));
        tabController.selectTab(gameTab, false);
    }

    public void showFeedback() {
        tabController.selectTab(feedbackTab, false);
    }

    @Override
    public ReadOnlyObjectProperty<State> stateProperty() {
        return state.getReadOnlyProperty();
    }
}
