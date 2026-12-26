// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.account.friend;

import com.google.gson.JsonParseException;
import com.jfoenix.controls.JFXPopup;
import javafx.beans.property.ObjectProperty;
import javafx.beans.property.ReadOnlyObjectProperty;
import javafx.beans.property.ReadOnlyObjectWrapper;
import javafx.beans.property.SimpleObjectProperty;
import javafx.collections.ListChangeListener;
import javafx.collections.transformation.FilteredList;
import org.jackhuang.hmcl.auth.Account;
import org.jackhuang.hmcl.auth.Account.FriendControl;
import org.jackhuang.hmcl.auth.Account.FriendControl.FriendResponse;
import org.jackhuang.hmcl.auth.AccountID;
import org.jackhuang.hmcl.auth.microsoft.MicrosoftAccount;
import org.jackhuang.hmcl.auth.microsoft.MicrosoftService;
import org.jackhuang.hmcl.setting.Accounts;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.ui.Controllers;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.SVG;
import org.jackhuang.hmcl.ui.account.AccountAdvancedListItem;
import org.jackhuang.hmcl.ui.account.AccountListPopupMenu;
import org.jackhuang.hmcl.ui.account.friend.FriendListPage.Category;
import org.jackhuang.hmcl.ui.construct.*;
import org.jackhuang.hmcl.ui.decorator.DecoratorAnimatedPage;
import org.jackhuang.hmcl.ui.decorator.DecoratorPage;
import org.jackhuang.hmcl.util.Lang;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.io.ResponseCodeException;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.jackhuang.hmcl.util.i18n.I18n.i18n;

public final class FriendPage extends DecoratorAnimatedPage implements DecoratorPage, PageAware {
    private static final long PREPARATION_TTL = TimeUnit.SECONDS.toNanos(15);
    private static AccountID preparedAccount;
    private static CompletableFuture<FriendResponse> preparedFriends;
    private static long preparationTime;
    private final FilteredList<Account> accounts = new FilteredList<>(Accounts.getAccounts(), account -> account instanceof FriendControl);
    private final ObjectProperty<Account> selectedAccount = new SimpleObjectProperty<>();
    private final ObjectProperty<Category> category = new SimpleObjectProperty<>(Category.FRIENDS);
    private final ReadOnlyObjectWrapper<State> state = new ReadOnlyObjectWrapper<>(State.fromTitle(i18n("account.friend")));

    public static void prepareSelectedAccount() {
        if (!(Accounts.getSelectedAccount() instanceof MicrosoftAccount account)) return;

        long now = System.nanoTime();
        if (account.getAccountID().equals(preparedAccount) && canUsePreparation(now)) return;
        preparedAccount = account.getAccountID();
        preparationTime = now;
        preparedFriends = CompletableFuture.supplyAsync(Lang.wrap(account::getFriendList), Schedulers.io());
    }

    private static boolean canUsePreparation(long now) {
        return preparedFriends != null && !preparedFriends.isCompletedExceptionally()
                && (!preparedFriends.isDone() || now - preparationTime < PREPARATION_TTL);
    }

    public FriendPage() {
        getSidebar()
                .addNavigationDrawerItem(Category.FRIENDS.label(), SVG.GROUP,
                        () -> category.set(Category.FRIENDS), item -> item.activeProperty().bind(category.isEqualTo(Category.FRIENDS)))
                .addNavigationDrawerItem(Category.REQUESTS.label(), SVG.PERSON_ADD,
                        () -> category.set(Category.REQUESTS), item -> item.activeProperty().bind(category.isEqualTo(Category.REQUESTS)));

        var accountItem = new AccountAdvancedListItem(accounts, selectedAccount);
        Runnable showAccounts = () -> AccountListPopupMenu.show(accountItem, JFXPopup.PopupVPosition.TOP,
                JFXPopup.PopupHPosition.LEFT, accountItem.getWidth(), 0, accounts, selectedAccount);
        accountItem.setOnAction(event -> showAccounts.run());
        FXUtils.onSecondaryButtonClicked(accountItem, showAccounts);
        setSidebarBottom(new AdvancedListBox().add(accountItem));

        selectedAccount.addListener((observable, previous, account) -> loadAccount(account));
        accounts.addListener((ListChangeListener<Account>) change -> {
            if (!accounts.contains(selectedAccount.get()))
                selectedAccount.set(defaultAccount());
        });
        if (accounts.isEmpty())
            loadAccount(null);
        else
            selectedAccount.set(defaultAccount());
    }

    private Account defaultAccount() {
        Account current = Accounts.getSelectedAccount();
        if (accounts.contains(current)) return current;
        return accounts.stream().filter(MicrosoftAccount.class::isInstance).findFirst()
                .orElse(accounts.isEmpty() ? null : accounts.get(0));
    }

    private void loadAccount(Account account) {
        onPageHidden();
        if (!(account instanceof FriendControl control)) {
            var empty = new SpinnerPane();
            empty.setFailedReason(i18n("account.empty"));
            empty.setOnFailedAction(event -> Controllers.navigate(Controllers.getAccountListPage()));
            setContent(empty);
            return;
        }

        var list = new FriendListPage(account, control, category, this::onAddFriend);
        setContent(list);
        CompletableFuture<FriendResponse> prepared = null;
        if (account.getAccountID().equals(preparedAccount)) {
            if (canUsePreparation(System.nanoTime()))
                prepared = preparedFriends;
            preparedFriends = null;
        }
        list.refresh(prepared);
    }

    @Override
    public void onPageHidden() {
        if (getContent() instanceof FriendListPage list) list.close();
    }

    private void onAddFriend() {
        if (!(getContent() instanceof FriendListPage friendListPage)) return;
        Controllers.prompt(i18n("account.friend.add.prompt"), (name, resultHandler) -> {
            if (friendListPage.isClosed()) {
                resultHandler.resolve();
                return;
            }
            boolean submitted = friendListPage.addFriend(name, e -> {
                if (friendListPage.isClosed()) {
                    resultHandler.resolve();
                } else if (e == null) {
                    resultHandler.resolve();
                    if (getContent() == friendListPage) Controllers.showToast(i18n("account.friend.add.sent", name));
                } else {
                    resultHandler.reject(e);
                }
            });
            if (!submitted) resultHandler.reject(i18n("account.failed.already_friends"));
        }, null, new RequiredValidator(i18n("account.invalid_name")));
    }

    static boolean isAuthenticationFailure(ResponseCodeException error) {
        @Nullable String status = friendErrorStatus(error);
        return status == null || status.equals("invalid_token") || status.equals("unauthorized");
    }

    private static @Nullable String friendErrorStatus(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof ResponseCodeException response) {
                String status = readFriendErrorStatus(response);
                if (status != null) return status;
            }
        }
        return null;
    }

    private static String readFriendErrorStatus(ResponseCodeException response) {
        if (response.getData() == null) return null;
        try {
            @Nullable MicrosoftService.MinecraftErrorResponse details = JsonUtils.fromJson(
                    response.getData(), MicrosoftService.MinecraftErrorResponse.class);
            if (details != null && details.details != null && details.details.status != null)
                return details.details.status.toLowerCase(Locale.ROOT);
        } catch (JsonParseException ignored) {
        }
        return null;
    }

    static String friendError(Throwable error) {
        String status = friendErrorStatus(error);
        if (status == null) return Accounts.localizeErrorMessage(error);
        return switch (status) {
            case "unknown_profile" -> i18n("account.failed.unknown_profile");
            case "cannot_add_self" -> i18n("account.failed.cannot_add_self");
            case "already_friends" -> i18n("account.failed.already_friends");
            case "invite_rejected" -> i18n("account.failed.invite_rejected");
            default -> Accounts.localizeErrorMessage(error);
        };
    }

    @Override
    public ReadOnlyObjectProperty<State> stateProperty() {
        return state.getReadOnlyProperty();
    }
}
