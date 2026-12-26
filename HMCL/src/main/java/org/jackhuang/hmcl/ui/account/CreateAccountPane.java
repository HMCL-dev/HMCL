// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.account;

import com.jfoenix.controls.JFXDialogLayout;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.layout.Pane;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import org.jackhuang.hmcl.auth.AccountFactory;
import org.jackhuang.hmcl.auth.authlibinjector.AuthlibInjectorAccountFactory;
import org.jackhuang.hmcl.auth.authlibinjector.BoundAuthlibInjectorAccountFactory;
import org.jackhuang.hmcl.auth.microsoft.MicrosoftAccountFactory;
import org.jackhuang.hmcl.auth.offline.OfflineAccountFactory;
import org.jackhuang.hmcl.setting.Accounts;
import org.jackhuang.hmcl.ui.construct.DialogAware;
import org.jackhuang.hmcl.ui.construct.DialogCloseEvent;
import org.jackhuang.hmcl.ui.construct.TabHeader;
import org.jackhuang.hmcl.ui.construct.TabItem;
import org.jetbrains.annotations.Nullable;

import java.util.IdentityHashMap;

import static org.jackhuang.hmcl.setting.SettingsManager.settings;
import static org.jackhuang.hmcl.ui.FXUtils.onChange;
import static org.jackhuang.hmcl.ui.FXUtils.onEscPressed;
import static org.jackhuang.hmcl.util.i18n.I18n.i18n;

public class CreateAccountPane extends JFXDialogLayout implements DialogAware {
    private AccountFactory<?> factory;

    private final Pane detailsContainer;
    private Node detailsPane;


    public CreateAccountPane() {
        boolean showMethodSwitcher;

        if (AccountListPage.RESTRICTED.get()) {
            showMethodSwitcher = false;
            factory = Accounts.FACTORY_MICROSOFT;
        } else {
            showMethodSwitcher = true;
            String preferred = settings().preferredLoginTypeProperty().get();
            try {
                factory = Accounts.getAccountFactory(preferred);
            } catch (IllegalArgumentException e) {
                factory = Accounts.FACTORY_OFFLINE;
            }
        }

        setHeading(new Label(i18n(showMethodSwitcher ? "account.create" : "account.create." + Accounts.getLoginType(factory))));
        setActions();

        if (showMethodSwitcher) {
            TabItem<?>[] tabs = new TabItem<?>[Accounts.FACTORIES.size()];
            var tabToFactory = new IdentityHashMap<TabItem<?>, AccountFactory<?>>();

            @Nullable TabItem<?> selected = null;
            for (int i = 0; i < tabs.length; i++) {
                AccountFactory<?> f = Accounts.FACTORIES.get(i);
                TabItem<Node> tab = new TabItem<>();
                tabs[i] = tab;

                tab.setText(Accounts.getLocalizedLoginTypeName(f));
                tabToFactory.put(tab, f);
                if (factory == f) {
                    selected = tab;
                }
            }

            TabHeader tabHeader = new TabHeader(tabs);
            tabHeader.getStyleClass().add("add-account-tab-header");
            tabHeader.setMinWidth(USE_PREF_SIZE);
            tabHeader.setMaxWidth(USE_PREF_SIZE);
            if (selected != null) {
                tabHeader.getController().selectTab(selected);
            }
            onChange(tabHeader.getController().selectedTabProperty(), newItem -> {
                if (newItem == null) return;
                AccountFactory<?> newMethod = tabToFactory.get(newItem);
                settings().preferredLoginTypeProperty().set(Accounts.getLoginType(newMethod));
                this.factory = newMethod;
                initDetailsPane();
            });

            detailsContainer = new StackPane();
            detailsContainer.setPadding(new Insets(15, 0, 0, 0));

            VBox boxBody = new VBox(tabHeader, detailsContainer);
            boxBody.setAlignment(Pos.CENTER);
            setBody(boxBody);
        } else {
            detailsContainer = new StackPane();
            detailsContainer.setPadding(new Insets(10, 0, 0, 0));
            setBody(detailsContainer);
        }

        onEscPressed(this, () -> fireEvent(new DialogCloseEvent()));
        initDetailsPane();
        setPrefWidth(560);
    }

    private void initDetailsPane() {
        if (factory instanceof MicrosoftAccountFactory) {
            detailsPane = new MicrosoftAccountLoginPane(true);
        } else if (factory instanceof OfflineAccountFactory) {
            detailsPane = new OfflineAccountLoginPane(true);
        } else if (factory instanceof AuthlibInjectorAccountFactory || factory instanceof BoundAuthlibInjectorAccountFactory) {
            detailsPane = new AuthlibInjectorAccountLoginPane(factory, true);
        } else {
            throw new IllegalArgumentException("Unsupported account factory: " + factory);
        }

        detailsContainer.getChildren().setAll(detailsPane);
    }

    @Override
    public void onDialogShown() {
        if (detailsPane instanceof DialogAware aware) {
            aware.onDialogShown();
        }
    }
}
