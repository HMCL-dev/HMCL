// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.account;

import com.jfoenix.controls.JFXButton;
import com.jfoenix.controls.JFXDialogLayout;
import com.jfoenix.controls.JFXTextField;
import com.jfoenix.validation.base.ValidatorBase;
import javafx.beans.NamedArg;
import javafx.beans.binding.BooleanBinding;
import javafx.css.PseudoClass;
import javafx.geometry.HPos;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.control.TextInputControl;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import org.glavo.uuid.UUIDs;
import org.jackhuang.hmcl.auth.Account;
import org.jackhuang.hmcl.auth.NoSelectedCharacterException;
import org.jackhuang.hmcl.auth.offline.OfflineAccountFactory;
import org.jackhuang.hmcl.auth.yggdrasil.YggdrasilService;
import org.jackhuang.hmcl.setting.Accounts;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutor;
import org.jackhuang.hmcl.ui.Controllers;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.construct.*;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.javafx.BindingMapping;

import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.regex.Pattern;

import static org.jackhuang.hmcl.ui.FXUtils.onEscPressed;
import static org.jackhuang.hmcl.ui.FXUtils.setValidateWhileTextChanged;
import static org.jackhuang.hmcl.util.i18n.I18n.i18n;

public class OfflineAccountLoginPane extends JFXDialogLayout implements DialogAware {
    private static final Pattern USERNAME_CHECKER_PATTERN = Pattern.compile("^[A-Za-z0-9_]+$");

    private final GridPane body;
    private final JFXTextField txtUsername;
    private final JFXTextField txtUUID;
    private final Label lblErrorMessage;
    private final JFXButton btnAccept;
    private final SpinnerPane spinner;

    private TaskExecutor loginTask;

    public OfflineAccountLoginPane() {
        this(false);
    }

    public OfflineAccountLoginPane(boolean bodyonly) {
        getStyleClass().add("login-dialog");

        if (bodyonly) {
            this.pseudoClassStateChanged(PseudoClass.getPseudoClass("bodyonly"), true);
        } else {
            Label heading = new Label(i18n("account.create." + Accounts.getLoginType(Accounts.FACTORY_OFFLINE)));
            heading.getStyleClass().add("header-label");
            setHeading(heading);
            setPrefWidth(560);
        }

        lblErrorMessage = new Label();
        lblErrorMessage.setWrapText(true);
        lblErrorMessage.setMaxWidth(400);

        btnAccept = new JFXButton(i18n("account.login"));
        btnAccept.getStyleClass().add("dialog-accept");
        btnAccept.setOnAction(e -> onAccept());

        spinner = new SpinnerPane();
        spinner.getStyleClass().add("small-spinner-pane");
        spinner.setContent(btnAccept);

        JFXButton btnCancel = new JFXButton(i18n("button.cancel"));
        btnCancel.getStyleClass().add("dialog-cancel");
        btnCancel.setOnAction(e -> onCancel());
        onEscPressed(this, btnCancel::fire);

        HBox actions = new HBox(spinner, btnCancel);
        actions.setAlignment(Pos.CENTER_RIGHT);
        setActions(lblErrorMessage, actions);

        body = new GridPane();
        body.setVgap(22);
        body.setHgap(15);
        body.setAlignment(Pos.CENTER);

        ColumnConstraints col0 = new ColumnConstraints();
        col0.setMinWidth(USE_PREF_SIZE);
        body.getColumnConstraints().add(col0);
        ColumnConstraints col1 = new ColumnConstraints();
        col1.setHgrow(Priority.ALWAYS);
        body.getColumnConstraints().add(col1);

        int rowIndex = 0;

        Label lblUsername = new Label(i18n("account.username"));
        GridPane.setHalignment(lblUsername, HPos.LEFT);
        body.add(lblUsername, 0, rowIndex);

        txtUsername = new JFXTextField();
        txtUsername.setValidators(new RequiredValidator());
        setValidateWhileTextChanged(txtUsername, true);
        txtUsername.setPromptText(i18n("account.methods.offline.name.special_characters"));
        FXUtils.installFastTooltip(txtUsername, i18n("account.methods.offline.name.special_characters"));
        txtUsername.setOnAction(e -> btnAccept.fire());
        body.add(txtUsername, 1, rowIndex);

        rowIndex++;

        JFXHyperlink purchaseLink = new JFXHyperlink(i18n("account.methods.microsoft.purchase"));
        purchaseLink.setExternalLink(YggdrasilService.PURCHASE_URL);
        HBox linkPane = new HBox(purchaseLink);
        GridPane.setColumnSpan(linkPane, 2);
        body.add(linkPane, 0, rowIndex);

        rowIndex++;

        HBox box = new HBox();
        ExpandablePane advancedPane = new ExpandablePane();
        box.getChildren().setAll(advancedPane);
        advancedPane.setText(i18n("settings.advanced"));
        GridPane.setColumnSpan(box, 2);
        body.add(box, 0, rowIndex);

        GridPane advancedMenu = new GridPane();
        advancedMenu.setPadding(new Insets(8, 0, 0, 0));
        advancedMenu.setHgap(8);
        advancedMenu.setVgap(8);

        Label lblUUID = new Label(i18n("account.methods.offline.uuid"));
        GridPane.setHalignment(lblUUID, HPos.LEFT);
        advancedMenu.add(lblUUID, 0, 0);

        txtUUID = new JFXTextField();
        txtUUID.setValidators(new UUIDValidator());
        txtUUID.promptTextProperty().bind(BindingMapping.of(txtUsername.textProperty()).map(name -> OfflineAccountFactory.getUUIDFromUserName(name).toString()));
        txtUUID.setOnAction(e -> btnAccept.fire());
        advancedMenu.add(txtUUID, 1, 0);

        HintPane hintPane = new HintPane(MessageDialogPane.MessageType.WARNING);
        hintPane.setText(i18n("account.methods.offline.uuid.hint"));
        GridPane.setColumnSpan(hintPane, 2);
        advancedMenu.add(hintPane, 0, 1);

        advancedPane.getContent().add(advancedMenu);

        setBody(body);

        BooleanBinding valid = new BooleanBinding() {
            {
                bind(txtUsername.textProperty());
                bind(txtUUID.textProperty());
            }

            @Override
            protected boolean computeValue() {
                if (!txtUsername.validate())
                    return false;
                if (!txtUUID.validate())
                    return false;
                return true;
            }
        };
        btnAccept.disableProperty().bind(valid.not());
    }

    private void onAccept() {
        spinner.showSpinner();
        lblErrorMessage.setText("");
        body.setDisable(true);

        String username = txtUsername.getText();
        UUID uuid = StringUtils.isBlank(txtUUID.getText()) ? null : UUIDs.parse(txtUUID.getText());
        OfflineAccountFactory.AdditionalData additionalData = new OfflineAccountFactory.AdditionalData(uuid, null);

        Runnable doCreate = () -> {
            loginTask = Task.supplyAsync(() -> Accounts.FACTORY_OFFLINE.create(null, username, null, null, additionalData))
                    .thenAcceptAsync(Schedulers.javafx(), account -> {
                        if (Accounts.isAccountFilesReadOnly(account)) {
                            body.setDisable(false);
                            spinner.hideSpinner();
                            Controllers.confirmBackupAndOverwrite(i18n("account.storage.read_only"), () -> {
                                Accounts.forceOverwriteAccountFiles(account);
                                completeLogin(account);
                            });
                            return;
                        }

                        completeLogin(account);
                    }).whenCompleteAsync(Schedulers.javafx(), (ignored, exception) -> {
                        if (exception == null || exception instanceof CancellationException) return;
                        if (exception instanceof NoSelectedCharacterException) {
                            fireEvent(new DialogCloseEvent());
                        } else {
                            lblErrorMessage.setText(Accounts.localizeErrorMessage(exception));
                        }
                        body.setDisable(false);
                        spinner.hideSpinner();
                    }).executor(true);
        };

        if (username != null && (!USERNAME_CHECKER_PATTERN.matcher(username).matches() || username.length() > 16)) {
            Controllers.confirmWithCountdown(i18n("account.methods.offline.name.invalid"), i18n("message.warning"), 10,
                    MessageDialogPane.MessageType.WARNING,
                    doCreate, () -> {
                        body.setDisable(false);
                        spinner.hideSpinner();
                    });
        } else {
            doCreate.run();
        }
    }

    /// Adds the logged-in account, selects it, and closes the dialog.
    private void completeLogin(Account account) {
        int oldIndex = Accounts.getAccounts().indexOf(account);
        if (oldIndex == -1) {
            Accounts.getAccounts().add(account);
        } else {
            Accounts.getAccounts().remove(oldIndex);
            Accounts.getAccounts().add(oldIndex, account);
        }

        Accounts.setSelectedAccount(account);

        spinner.hideSpinner();
        fireEvent(new DialogCloseEvent());
    }

    private void onCancel() {
        if (loginTask != null) {
            loginTask.cancel();
        }
        fireEvent(new DialogCloseEvent());
    }

    @Override
    public void onDialogShown() {
        txtUsername.requestFocus();
    }

    private static class UUIDValidator extends ValidatorBase {

        public UUIDValidator() {
            this(i18n("account.methods.offline.uuid.malformed"));
        }

        public UUIDValidator(@NamedArg("message") String message) {
            super(message);
        }

        @Override
        protected void eval() {
            if (srcControl.get() instanceof TextInputControl) {
                evalTextInputField();
            }
        }

        private void evalTextInputField() {
            TextInputControl textField = ((TextInputControl) srcControl.get());
            if (StringUtils.isBlank(textField.getText())) {
                hasErrors.set(false);
                return;
            }

            try {
                UUIDs.parse(textField.getText());
                hasErrors.set(false);
            } catch (IllegalArgumentException ignored) {
                hasErrors.set(true);
            }
        }
    }
}
