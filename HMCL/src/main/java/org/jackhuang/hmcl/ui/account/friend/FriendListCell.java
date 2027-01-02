// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.account.friend;

import com.jfoenix.controls.JFXButton;
import javafx.animation.PauseTransition;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.canvas.Canvas;
import javafx.scene.control.ListView;
import javafx.scene.layout.HBox;
import javafx.util.Duration;
import org.jackhuang.hmcl.auth.Account;
import org.jackhuang.hmcl.auth.Account.FriendControl.FriendUpdateType;
import org.jackhuang.hmcl.game.TexturesLoader;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.ListPaneBase.ItemCell;
import org.jackhuang.hmcl.ui.SVG;
import org.jackhuang.hmcl.ui.account.friend.FriendListPage.Row;
import org.jackhuang.hmcl.ui.construct.Tag;
import org.jackhuang.hmcl.ui.construct.TwoLineListItem;

import java.util.function.Consumer;

import static org.jackhuang.hmcl.util.i18n.I18n.i18n;

public final class FriendListCell extends ItemCell<Row> {
    private final Account account;
    private final FriendListPage page;
    private final Canvas avatar = new Canvas(32, 32);
    private final PauseTransition avatarDelay = new PauseTransition(Duration.millis(120));
    private final TwoLineListItem twoLineListItem = new TwoLineListItem();

    private final JFXButton copyButton;
    private final JFXButton deleteButton;
    private final JFXButton acceptButton;
    private final JFXButton rejectButton;
    private final JFXButton revokeButton;
    private final HBox actions = new HBox();

    FriendListCell(ListView<Row> listView, Account account, FriendListPage friendListPage) {
        super(listView);

        this.account = account;
        this.page = friendListPage;
        sceneProperty().addListener((observable, oldScene, scene) -> {
            if (scene == null) {
                clearAvatarBinding();
            } else {
                Row item = getItem();
                if (item != null && !isEmpty()) loadAvatar(item);
            }
        });

        twoLineListItem.setPadding(new Insets(8));
        avatar.setMouseTransparent(true);
        TwoLineListItem.setMargin(avatar, new Insets(0, 8, 0, 0));
        twoLineListItem.setLeading(avatar);

        copyButton = rowAction(SVG.CONTENT_COPY, i18n("account.copy_uuid"),
                item -> FXUtils.copyText(item.friend().profileId().toString(), i18n("account.friend.uuid.copied")));
        deleteButton = updateAction(SVG.PERSON_OFF, "account.friend.delete", friendListPage, FriendUpdateType.REMOVE);
        acceptButton = updateAction(SVG.PERSON_CHECK, "account.friend.accept", friendListPage, FriendUpdateType.ADD);
        rejectButton = updateAction(SVG.PERSON_CANCEL, "account.friend.reject", friendListPage, FriendUpdateType.REMOVE);
        revokeButton = updateAction(SVG.PERSON_CANCEL, "account.friend.revoke", friendListPage, FriendUpdateType.REMOVE);

        actions.setAlignment(Pos.CENTER_RIGHT);
        actions.setSpacing(4);

        twoLineListItem.setTrailing(actions);
        setContent(twoLineListItem);
    }

    @Override
    protected void updateListItem(Row item) {
        clearAvatarBinding();
        if (item == null) return;
        loadAvatar(item);

        twoLineListItem.setTitle(item.friend().name());

        twoLineListItem.getTags().clear();
        switch (item.relationship()) {
            case FRIEND -> actions.getChildren().setAll(deleteButton, copyButton);
            case INCOMING -> {
                twoLineListItem.addTag(i18n("account.friend.incoming"), Tag.Type.WARNING);
                actions.getChildren().setAll(acceptButton, rejectButton, copyButton);
            }
            case OUTGOING -> {
                twoLineListItem.addTag(i18n("account.friend.outgoing"));
                actions.getChildren().setAll(revokeButton, copyButton);
            }
        }
    }

    private void clearAvatarBinding() {
        avatarDelay.stop();
        avatarDelay.setOnFinished(null);
        TexturesLoader.unbindAvatar(avatar);
    }

    private void loadAvatar(Row item) {
        var uuid = item.friend().profileId();
        TexturesLoader.drawAvatar(avatar, TexturesLoader.getDefaultSkin(uuid).image());
        if (getScene() == null || page.isClosed()) return;

        if (TexturesLoader.getCachedAvatarSkin(account, uuid).isPresent()) {
            TexturesLoader.bindAvatar(avatar, account, uuid);
        } else {
            avatarDelay.setOnFinished(event -> {
                if (getScene() != null && getItem() == item && !isEmpty() && !page.isClosed())
                    TexturesLoader.bindAvatar(avatar, account, uuid);
            });
            avatarDelay.playFromStart();
        }
    }

    private JFXButton rowAction(SVG icon, String label, Consumer<Row> action) {
        JFXButton button = FXUtils.newToggleButton4(icon);
        button.setAccessibleText(label);
        FXUtils.installFastTooltip(button, label);
        button.setOnAction(event -> {
            Row item = getItem();
            if (item != null) action.accept(item);
        });
        return button;
    }

    private JFXButton updateAction(SVG icon, String key, FriendListPage page, FriendUpdateType type) {
        JFXButton button = rowAction(icon, i18n(key),
                item -> page.confirmUpdateFriend(item, type, i18n(key + ".confirm"), i18n(key + ".failed")));
        button.disableProperty().bind(page.updatingFriendProperty());
        return button;
    }
}
