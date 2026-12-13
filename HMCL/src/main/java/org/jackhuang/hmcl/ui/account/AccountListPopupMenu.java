// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.account;

import com.jfoenix.controls.JFXPopup;
import javafx.application.Platform;
import javafx.beans.InvalidationListener;
import javafx.beans.WeakInvalidationListener;
import javafx.beans.binding.Bindings;
import javafx.beans.binding.BooleanBinding;
import javafx.beans.property.ObjectProperty;
import javafx.collections.ObservableList;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.layout.StackPane;
import org.jackhuang.hmcl.auth.Account;
import org.jackhuang.hmcl.setting.Accounts;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.construct.AdvancedListBox;

import static org.jackhuang.hmcl.util.i18n.I18n.i18n;

public final class AccountListPopupMenu extends StackPane {
    private static final String KEY = AccountListPopupMenu.class.getName() + ".popup";

    public static void show(Node owner, JFXPopup.PopupVPosition vAlign, JFXPopup.PopupHPosition hAlign,
                            double initOffsetX, double initOffsetY) {
        show(owner, vAlign, hAlign, initOffsetX, initOffsetY, Accounts.getAccounts(), Accounts.selectedAccountProperty());
    }

    public static void show(Node owner, JFXPopup.PopupVPosition vAlign, JFXPopup.PopupHPosition hAlign,
                            double initOffsetX, double initOffsetY, ObservableList<Account> accounts,
                            ObjectProperty<Account> selection) {
        if (owner.getProperties().get(KEY) instanceof JFXPopup showingPopup && showingPopup.isShowing()) {
            showingPopup.hide();
            return;
        }

        var menu = new AccountListPopupMenu(accounts, selection);
        JFXPopup popup = new JFXPopup(menu);
        owner.getProperties().put(KEY, popup);
        popup.setOnHidden(event -> owner.getProperties().remove(KEY, popup));
        popup.show(owner, vAlign, hAlign, initOffsetX, initOffsetY, true);
    }

    @SuppressWarnings("FieldCanBeLocal")
    private final BooleanBinding isEmpty;
    @SuppressWarnings("FieldCanBeLocal")
    private final InvalidationListener listener;

    public AccountListPopupMenu() {
        this(Accounts.getAccounts(), Accounts.selectedAccountProperty());
    }

    private AccountListPopupMenu(ObservableList<Account> accounts, ObjectProperty<Account> selection) {
        isEmpty = Bindings.isEmpty(accounts);
        AdvancedListBox box = new AdvancedListBox();
        box.getStyleClass().add("no-padding");
        box.setPrefWidth(220);
        box.setPrefHeight(-1);
        box.setMaxHeight(260);

        listener = o -> {
            box.clear();

            for (Account account : accounts) {
                AccountAdvancedListItem item = new AccountAdvancedListItem(account);
                item.activeProperty().bind(selection.isEqualTo(account));
                item.setOnAction(e -> {
                    selection.set(account);
                    if (getScene().getWindow() instanceof JFXPopup popup)
                        popup.hide();
                });
                box.add(item);
            }

            // https://github.com/HMCL-dev/HMCL/issues/5343
            Platform.runLater(() -> box.setVvalue(0.0));
        };
        listener.invalidated(null);
        accounts.addListener(new WeakInvalidationListener(listener));

        Label placeholder = new Label(i18n("account.empty"));
        placeholder.setStyle("-fx-padding: 10px; -fx-text-fill: -monet-on-surface-variant; -fx-font-style: italic;");

        FXUtils.onChangeAndOperate(isEmpty, empty -> {
            getChildren().setAll(empty ? placeholder : box);
        });
    }

}
