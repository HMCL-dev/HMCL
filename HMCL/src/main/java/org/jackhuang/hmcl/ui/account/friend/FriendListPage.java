// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.account.friend;

import com.jfoenix.controls.JFXButton;
import com.jfoenix.controls.JFXTextField;
import javafx.beans.InvalidationListener;
import javafx.beans.property.ObjectProperty;
import javafx.beans.property.ReadOnlyBooleanProperty;
import javafx.beans.property.ReadOnlyBooleanWrapper;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.collections.transformation.FilteredList;
import javafx.geometry.Insets;
import javafx.scene.control.ListView;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import org.jackhuang.hmcl.auth.Account;
import org.jackhuang.hmcl.auth.Account.FriendControl;
import org.jackhuang.hmcl.auth.Account.FriendControl.*;
import org.jackhuang.hmcl.auth.microsoft.MicrosoftAccount;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutor;
import org.jackhuang.hmcl.ui.Controllers;
import org.jackhuang.hmcl.ui.ListPaneBase;
import org.jackhuang.hmcl.ui.SVG;
import org.jackhuang.hmcl.ui.account.AccountListItem;
import org.jackhuang.hmcl.ui.construct.MessageDialogPane;
import org.jackhuang.hmcl.util.io.ResponseCodeException;
import org.jetbrains.annotations.Unmodifiable;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

public final class FriendListPage extends ListPaneBase<FriendListPage.Row> {
    private final Account account;
    private final FriendControl control;
    private final ObservableList<Row> rows = FXCollections.observableArrayList();
    private final FilteredList<Row> visibleRows = new FilteredList<>(rows);
    private final JFXTextField search = new JFXTextField();
    private final ObjectProperty<Category> category;
    private final InvalidationListener categoryChanged = observable -> applyFilter();
    private final JFXButton refreshButton = createToolbarButton(i18n("button.refresh"), SVG.REFRESH, this::refresh);
    private final JFXButton addButton;
    private final ReadOnlyBooleanWrapper updatingFriend = new ReadOnlyBooleanWrapper();
    private final ReadOnlyBooleanWrapper loaded = new ReadOnlyBooleanWrapper();
    private FriendResponse currentFriends;
    private PresenceResponse lastPresence;
    private TaskExecutor refreshTask;
    private boolean closed;

    FriendListPage(Account account, FriendControl control, ObjectProperty<Category> category, Runnable onAddFriend) {
        this.account = account;
        this.control = control;
        this.category = category;

        getListView().setItems(visibleRows);
        getListView().setAccessibleText(i18n("account.friend"));

        search.setPromptText(i18n("account.friend.search"));
        search.setAccessibleText(i18n("account.friend.search"));
        search.setPrefColumnCount(10);
        search.setMinWidth(80);
        search.setMaxWidth(320);
        HBox.setHgrow(search, Priority.ALWAYS);
        HBox.setMargin(search, new Insets(0, 6, 0, 8));
        category.addListener(categoryChanged);
        search.textProperty().addListener((observable, oldValue, value) -> applyFilter());

        addButton = createToolbarButton(i18n("account.friend.add"), SVG.ADD, onAddFriend);
        addButton.disableProperty().bind(updatingFriend.or(loaded.not()));
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.SOMETIMES);
        setToolbarButtons(List.of(search, spacer, refreshButton, addButton));
        applyFilter();
    }

    public void refresh() {
        refresh(null);
    }

    void refresh(CompletableFuture<FriendResponse> prepared) {
        if (closed || refreshButton.isDisable()) return;

        FriendResponse beforeRefresh = currentFriends;
        refreshButton.setDisable(true);
        if (beforeRefresh == null) {
            setFailedReason(null);
            setLoading(true);
        }

        Task<FriendResponse> request = prepared == null ? Task.supplyAsync(Schedulers.io(), control::getFriendList)
                : Task.fromCompletableFuture(prepared);
        refreshTask = request.whenCompleteAsync(Schedulers.javafx(), (friends, error) -> {
            if (closed) return;
            if (error instanceof ResponseCodeException response && (response.getResponseCode() == 401 || response.getResponseCode() == 403)) {
                refreshTask = AccountListItem.refreshAsync(account)
                        .thenCompose(Task.supplyAsync(Schedulers.io(), control::getFriendList))
                        .whenCompleteAsync(Schedulers.javafx(), (result, failure) -> finishRefresh(beforeRefresh, result, failure)).executor();
                refreshTask.start();
            } else {
                finishRefresh(beforeRefresh, friends, error);
            }
        }).executor();
        refreshTask.start();
    }

    private void finishRefresh(FriendResponse beforeRefresh, FriendResponse friends, Throwable error) {
        if (closed) return;
        refreshTask = null;
        setLoading(false);
        if (error != null) {
            refreshButton.setDisable(false);
            if (currentFriends == null && error instanceof ResponseCodeException response && response.getResponseCode() == 404) {
                setOnFailedAction(null);
                setFailedReason(i18n("account.friend.unsupported"));
            } else if (currentFriends == null) {
                LOG.warning("Failed to get friend list: " + error.getMessage());
                setOnFailedAction(e -> refresh());
                setFailedReason(i18n("account.friend.failed"));
            } else {
                LOG.warning("Failed to refresh friend list: " + error.getMessage());
                Controllers.showToast(i18n("account.friend.refresh.failed"));
            }
            return;
        }

        loaded.set(true);
        if (currentFriends == beforeRefresh) {
            setData(friends);
            if (friends.equals(beforeRefresh)) getListView().refresh();
        }
        if (currentFriends.friends().isEmpty()) {
            lastPresence = null;
            refreshButton.setDisable(false);
            return;
        }

        refreshTask = Task.supplyAsync(Schedulers.io(), () -> control.getPresence(PresenceStatus.ONLINE)).whenCompleteAsync(Schedulers.javafx(), (presence, presenceError) -> {
            if (closed) return;
            refreshTask = null;
            refreshButton.setDisable(false);
            if (presenceError == null) {
                lastPresence = presence;
                renderRows(currentFriends);
            } else {
                LOG.debug("Could not refresh friend presence: " + presenceError.getMessage());
            }
        }).executor();
        refreshTask.start();
    }

    void close() {
        closed = true;
        category.removeListener(categoryChanged);
        if (refreshTask != null) refreshTask.cancel();
    }

    @Override
    protected ItemCell<Row> createItemCell(ListView<Row> listView) {
        return new FriendListCell(listView, account, this);
    }

    void confirmUpdateFriend(Row item, FriendUpdateType updateType, String text, String failedText) {
        Controllers.confirm(String.format(text, item.friend().name()), i18n("message.question"),
                () -> updateFriend(null, item.friend().profileId(), updateType, error -> {
                    if (error != null) Controllers.dialog(failedText, null, MessageDialogPane.MessageType.ERROR);
                }), null);
    }

    ReadOnlyBooleanProperty updatingFriendProperty() {
        return updatingFriend.getReadOnlyProperty();
    }

    boolean addFriend(String name, Consumer<Throwable> onComplete) {
        if (currentFriends != null && currentFriends.friends().stream().anyMatch(friend -> name.equalsIgnoreCase(friend.name()))) {
            return false;
        }
        updateFriend(name, null, FriendUpdateType.ADD, onComplete);
        return true;
    }

    void updateFriend(String name, UUID id, FriendUpdateType updateType,
                      Consumer<Throwable> onComplete) {
        if (updatingFriend.get()) return;

        updatingFriend.set(true);
        Task.supplyAsync(Schedulers.io(), () -> control.updateFriend(name, id, updateType))
                .whenCompleteAsync(Schedulers.javafx(), (result, error) -> {
                    updatingFriend.set(false);
                    if (error == null) {
                        setData(result);
                    } else {
                        LOG.warning("Failed to update friend: " + error.getMessage());
                    }
                    onComplete.accept(error);
                }).start();
    }

    private void setData(FriendResponse friends) {
        currentFriends = friends;
        renderRows(friends);
    }

    private void renderRows(FriendResponse friends) {
        PresenceResponse presence = lastPresence;
        List<PresenceItem> reported = presence == null ? null : presence.presence();
        Map<UUID, PresenceItem> presenceMap = new HashMap<>();
        if (reported != null) {
            for (PresenceItem item : reported) {
                presenceMap.put(item.profileId(), item);
            }
        }
        PresenceStatus missingStatus = reported != null && account instanceof MicrosoftAccount
                ? PresenceStatus.OFFLINE : null;

        List<Row> updatedRows = new ArrayList<>();
        if (!friends.empty()) {
            @Unmodifiable List<Map.Entry<List<FriendItem>, Relationship>> sources = List.of(
                    Map.entry(friends.incomingRequests(), Relationship.INCOMING),
                    Map.entry(friends.outgoingRequests(), Relationship.OUTGOING),
                    Map.entry(friends.friends(), Relationship.FRIEND)
            );
            for (var entry : sources) {
                for (FriendItem friend : entry.getKey()) {
                    PresenceItem item = presenceMap.get(friend.profileId());
                    updatedRows.add(new Row(friend, entry.getValue(), item == null ? missingStatus : item.status(),
                            item == null ? null : item.lastUpdated()));
                }
            }
        }
        if (!rows.equals(updatedRows)) {
            rows.setAll(updatedRows);
        }
        updateEmptyState();
    }

    private void applyFilter() {
        String query = Objects.toString(search.getText(), "").strip().toLowerCase(Locale.ROOT);
        Category selection = category.get();
        visibleRows.setPredicate(item -> {
            boolean matchesCategory = switch (selection) {
                case FRIENDS -> item.relationship() == Relationship.FRIEND;
                case REQUESTS -> item.relationship() != Relationship.FRIEND;
            };
            return matchesCategory && (query.isEmpty() || item.friend().name().toLowerCase(Locale.ROOT).contains(query)
                    || item.friend().profileId().toString().contains(query));
        });
        updateEmptyState();
    }

    private void updateEmptyState() {
        if (currentFriends == null) return;

        if (!visibleRows.isEmpty()) {
            setOnFailedAction(null);
            setFailedReason(null);
        } else if (category.get() == Category.FRIENDS && currentFriends.friends().isEmpty()) {
            setOnFailedAction(e -> addButton.fire());
            setFailedReason(i18n("account.friend.empty"));
        } else if (category.get() == Category.REQUESTS
                && currentFriends.incomingRequests().isEmpty() && currentFriends.outgoingRequests().isEmpty()) {
            setOnFailedAction(null);
            setFailedReason(i18n("search.no_results_found"));
        } else {
            setOnFailedAction(e -> search.clear());
            setFailedReason(i18n("account.friend.no_matches"));
        }
    }

    record Row(FriendItem friend, Relationship relationship, PresenceStatus status, Instant lastUpdated) {
    }

    enum Relationship {
        FRIEND,
        INCOMING,
        OUTGOING
    }

    enum Category {
        FRIENDS,
        REQUESTS;

        String label() {
            return switch (this) {
                case FRIENDS -> i18n("account.friend.filter.friends");
                case REQUESTS -> i18n("account.friend.filter.requests");
            };
        }
    }
}
