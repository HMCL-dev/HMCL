// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.account;

import com.jfoenix.controls.*;
import javafx.application.Platform;
import javafx.beans.binding.BooleanBinding;
import javafx.css.PseudoClass;
import javafx.geometry.HPos;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.canvas.Canvas;
import javafx.scene.control.Hyperlink;
import javafx.scene.control.Label;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import org.jackhuang.hmcl.auth.*;
import org.jackhuang.hmcl.auth.authlibinjector.AuthlibInjectorAccountFactory;
import org.jackhuang.hmcl.auth.authlibinjector.AuthlibInjectorServer;
import org.jackhuang.hmcl.auth.authlibinjector.BoundAuthlibInjectorAccountFactory;
import org.jackhuang.hmcl.auth.yggdrasil.GameProfile;
import org.jackhuang.hmcl.auth.yggdrasil.YggdrasilService;
import org.jackhuang.hmcl.game.TexturesLoader;
import org.jackhuang.hmcl.setting.Accounts;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutor;
import org.jackhuang.hmcl.ui.Controllers;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.SVG;
import org.jackhuang.hmcl.ui.construct.*;
import org.jackhuang.hmcl.upgrade.IntegrityChecker;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;

import static java.util.Collections.emptyList;
import static java.util.Collections.unmodifiableList;
import static javafx.beans.binding.Bindings.bindContent;
import static javafx.beans.binding.Bindings.createBooleanBinding;
import static org.jackhuang.hmcl.setting.SettingsManager.getAuthlibInjectorServers;
import static org.jackhuang.hmcl.ui.FXUtils.*;
import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

public class AuthlibInjectorAccountLoginPane extends JFXDialogLayout implements DialogAware {
    private static final String[] ALLOWED_LINKS = {"homepage", "register"};

    private static List<Hyperlink> createHyperlinks(@Nullable AuthlibInjectorServer server) {
        if (server == null) {
            return emptyList();
        }

        Map<String, String> links = server.getLinks();
        List<Hyperlink> result = new ArrayList<>();
        for (String key : ALLOWED_LINKS) {
            String value = links.get(key);
            if (value != null) {
                JFXHyperlink link = new JFXHyperlink(i18n("account.injector.link." + key));
                FXUtils.installSlowTooltip(link, value);
                link.setOnAction(e -> FXUtils.openLink(value));
                result.add(link);
            }
        }
        return unmodifiableList(result);
    }

    private final @Nullable AccountFactory<?> factory;
    private final @Nullable ClassicAccount accountToRelogin;
    private final @Nullable Consumer<AuthInfo> loginCallback;
    private final @Nullable Runnable cancelCallback;

    private @Nullable AuthlibInjectorServer server;
    private @Nullable JFXComboBox<AuthlibInjectorServer> cboServers;
    private @Nullable JFXTextField txtUsername;
    private final JFXPasswordField txtPassword;
    private final GridPane body;
    private final Label lblErrorMessage;
    private final JFXButton btnAccept;
    private final SpinnerPane spinner;

    private TaskExecutor loginTask;

    public AuthlibInjectorAccountLoginPane() {
        this(Accounts.FACTORY_AUTHLIB_INJECTOR, false);
    }

    public AuthlibInjectorAccountLoginPane(boolean bodyonly) {
        this(Accounts.FACTORY_AUTHLIB_INJECTOR, bodyonly);
    }

    public AuthlibInjectorAccountLoginPane(AuthlibInjectorServer server) {
        this(server, false);
    }

    public AuthlibInjectorAccountLoginPane(AuthlibInjectorServer server, boolean bodyonly) {
        this(Accounts.getAccountFactoryByAuthlibInjectorServer(server), bodyonly);
    }

    public AuthlibInjectorAccountLoginPane(AccountFactory<?> factory, boolean bodyonly) {
        this(factory, null, null, null, bodyonly);
    }

    public AuthlibInjectorAccountLoginPane(ClassicAccount account, Consumer<AuthInfo> success, Runnable onCancel, boolean bodyonly) {
        this(null, Objects.requireNonNull(account), success, onCancel, bodyonly);
    }

    private AuthlibInjectorAccountLoginPane(
            @Nullable AccountFactory<?> factory,
            @Nullable ClassicAccount accountToRelogin,
            @Nullable Consumer<AuthInfo> loginCallback,
            @Nullable Runnable cancelCallback,
            boolean bodyonly
    ) {
        if (accountToRelogin == null
                && !(factory instanceof AuthlibInjectorAccountFactory)
                && !(factory instanceof BoundAuthlibInjectorAccountFactory)) {
            throw new IllegalArgumentException("Unsupported account factory: " + factory);
        }

        this.factory = factory;
        this.accountToRelogin = accountToRelogin;
        this.loginCallback = loginCallback;
        this.cancelCallback = cancelCallback;

        getStyleClass().add("login-dialog");
        if (bodyonly) {
            this.pseudoClassStateChanged(PseudoClass.getPseudoClass("bodyonly"), true);
        } else {
            String title = accountToRelogin != null
                    ? i18n("login.enter_password")
                    : i18n("account.create." + Accounts.getLoginType(factory));
            Label heading = new Label(title);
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

        if (!IntegrityChecker.isOfficial()) {
            HintPane hintPane = new HintPane(MessageDialogPane.MessageType.WARNING);
            hintPane.setSegment(i18n("unofficial.hint"));
            GridPane.setColumnSpan(hintPane, 2);
            body.add(hintPane, 0, rowIndex);

            rowIndex++;
        }

        if (accountToRelogin != null) {
            Label lblUsername = new Label(i18n("account.username"));
            GridPane.setHalignment(lblUsername, HPos.LEFT);
            body.add(lblUsername, 0, rowIndex);

            Label usernameValue = new Label(accountToRelogin.getLoginName());
            body.add(usernameValue, 1, rowIndex);

            rowIndex++;
        } else {
            if (factory instanceof BoundAuthlibInjectorAccountFactory bound) {
                this.server = bound.getServer();

                Label lblServers = new Label(i18n("account.injector.server"));
                GridPane.setHalignment(lblServers, HPos.LEFT);
                body.add(lblServers, 0, rowIndex);

                Label lblServerName = new Label(this.server.getName());
                lblServerName.setMaxWidth(Double.MAX_VALUE);
                HBox.setHgrow(lblServerName, Priority.ALWAYS);

                HBox linksContainer = new HBox();
                linksContainer.setAlignment(Pos.CENTER);
                linksContainer.getChildren().setAll(createHyperlinks(this.server));
                linksContainer.setMinWidth(USE_PREF_SIZE);

                HBox boxServers = new HBox(lblServerName, linksContainer);
                boxServers.setAlignment(Pos.CENTER_LEFT);
                body.add(boxServers, 1, rowIndex);

                rowIndex++;
            } else if (factory instanceof AuthlibInjectorAccountFactory) {
                Label lblServers = new Label(i18n("account.injector.server"));
                GridPane.setHalignment(lblServers, HPos.LEFT);
                body.add(lblServers, 0, rowIndex);

                cboServers = new JFXComboBox<>();
                cboServers.setConverter(stringConverter(it -> String.format("%s (%s)", it.getName(), it.getDisplayHostUrl())));
                bindContent(cboServers.getItems(), getAuthlibInjectorServers());
                cboServers.getItems().addListener(onInvalidating(
                        () -> Platform.runLater( // the selection will not be updated as expected if we call it immediately
                                cboServers.getSelectionModel()::selectFirst)));
                cboServers.getSelectionModel().selectFirst();

                Label noServersLabel = new Label(i18n("account.injector.empty"));
                BooleanBinding noServers = createBooleanBinding(cboServers.getItems()::isEmpty, cboServers.getItems());

                HBox.setHgrow(cboServers, Priority.ALWAYS);
                HBox.setMargin(cboServers, new Insets(0, 10, 0, 0));
                cboServers.setMaxWidth(Double.MAX_VALUE);
                HBox.setHgrow(noServersLabel, Priority.ALWAYS);
                HBox.setMargin(noServersLabel, new Insets(0, 10, 0, 0));
                noServersLabel.setMaxWidth(Double.MAX_VALUE);

                HBox linksContainer = new HBox();
                linksContainer.setAlignment(Pos.CENTER);
                onChangeAndOperate(cboServers.valueProperty(), s -> {
                    this.server = s;
                    linksContainer.getChildren().setAll(createHyperlinks(s));

                    if (txtUsername != null)
                        txtUsername.validate();
                });
                linksContainer.setMinWidth(USE_PREF_SIZE);

                JFXButton btnAddServer = FXUtils.newToggleButton4(SVG.ADD, 20);
                btnAddServer.setOnAction(e -> Controllers.dialog(new AddAuthlibInjectorServerPane()));

                noServersLabel.visibleProperty().bind(noServers);
                noServersLabel.managedProperty().bind(noServers);
                cboServers.visibleProperty().bind(noServers.not());
                cboServers.managedProperty().bind(noServers.not());

                HBox boxServers = new HBox(cboServers, noServersLabel, linksContainer, btnAddServer);
                boxServers.setAlignment(Pos.CENTER_LEFT);
                body.add(boxServers, 1, rowIndex);

                rowIndex++;
            }

            Label lblUsername = new Label(i18n("account.username"));
            GridPane.setHalignment(lblUsername, HPos.LEFT);
            body.add(lblUsername, 0, rowIndex);

            txtUsername = new JFXTextField();
            txtUsername.setValidators(
                    new RequiredValidator(),
                    new Validator(i18n("input.email"), username -> !requiresEmailAsUsername() || username.contains("@")));
            setValidateWhileTextChanged(txtUsername, true);
            txtUsername.setOnAction(e -> btnAccept.fire());
            body.add(txtUsername, 1, rowIndex);

            rowIndex++;
        }

        Label lblPassword = new Label(i18n("account.password"));
        GridPane.setHalignment(lblPassword, HPos.LEFT);
        body.add(lblPassword, 0, rowIndex);

        txtPassword = new JFXPasswordField();
        txtPassword.setValidators(new RequiredValidator());
        setValidateWhileTextChanged(txtPassword, true);
        txtPassword.setOnAction(e -> btnAccept.fire());
        body.add(txtPassword, 1, rowIndex);

        setBody(body);

        BooleanBinding valid = new BooleanBinding() {
            {
                if (cboServers != null)
                    bind(cboServers.valueProperty());
                if (txtUsername != null)
                    bind(txtUsername.textProperty());
                bind(txtPassword.textProperty());
            }

            @Override
            protected boolean computeValue() {
                if (cboServers != null && cboServers.getValue() == null)
                    return false;
                if (txtUsername != null && !txtUsername.validate())
                    return false;
                if (!txtPassword.validate())
                    return false;
                return true;
            }
        };
        btnAccept.disableProperty().bind(valid.not());
    }

    private boolean requiresEmailAsUsername() {
        if ((factory instanceof AuthlibInjectorAccountFactory) && this.server != null) {
            return !server.isNonEmailLogin();
        }
        if (factory instanceof BoundAuthlibInjectorAccountFactory bound) {
            return !bound.getServer().isNonEmailLogin();
        }
        return false;
    }

    private void onAccept() {
        spinner.showSpinner();
        lblErrorMessage.setText("");
        body.setDisable(true);

        String password = txtPassword.getText();

        if (accountToRelogin != null) {
            loginTask = Task.supplyAsync(() -> accountToRelogin.logInWithPassword(password))
                    .thenAcceptAsync(Schedulers.javafx(), authInfo -> {
                        if (loginCallback != null) {
                            loginCallback.accept(authInfo);
                        }
                        spinner.hideSpinner();
                        fireEvent(new DialogCloseEvent());
                    }).whenCompleteAsync(Schedulers.javafx(), (ignored, exception) -> {
                        if (exception == null || exception instanceof CancellationException) return;
                        LOG.info("Failed to login with password: " + accountToRelogin, exception);
                        if (exception instanceof NoSelectedCharacterException) {
                            if (cancelCallback != null) {
                                cancelCallback.run();
                            }
                            fireEvent(new DialogCloseEvent());
                        } else {
                            lblErrorMessage.setText(Accounts.localizeErrorMessage(exception));
                        }
                        body.setDisable(false);
                        spinner.hideSpinner();
                    }).executor(true);
            return;
        }

        Objects.requireNonNull(factory);
        String username = txtUsername != null ? txtUsername.getText() : null;
        Object additionalData = factory instanceof AuthlibInjectorAccountFactory ? this.server : null;

        loginTask = Task.supplyAsync(() -> factory.create(new DialogCharacterSelector(), username, password, null, additionalData))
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
        if (cancelCallback != null) {
            cancelCallback.run();
        }
        fireEvent(new DialogCloseEvent());
    }

    @Override
    public void onDialogShown() {
        if (txtUsername != null) {
            txtUsername.requestFocus();
        } else {
            txtPassword.requestFocus();
        }
    }

    public static class DialogCharacterSelector extends JFXDialogLayout implements CharacterSelector {

        private final AdvancedListBox listBox = new AdvancedListBox();
        private final JFXButton cancel = new JFXButton();

        private final CountDownLatch latch = new CountDownLatch(1);
        private GameProfile selectedProfile = null;

        public DialogCharacterSelector() {
            setStyle("-fx-padding: 8px;");

            cancel.setText(i18n("button.cancel"));
            cancel.setOnAction(e -> latch.countDown());
            cancel.getStyleClass().add("dialog-cancel");

            listBox.startCategory(i18n("account.choose").toUpperCase(Locale.ROOT));

            setBody(listBox);

            HBox hbox = new HBox();
            hbox.setAlignment(Pos.CENTER_RIGHT);
            hbox.getChildren().add(cancel);
            setActions(hbox);

            onEscPressed(this, cancel::fire);
        }

        @Override
        public GameProfile select(YggdrasilService service, List<GameProfile> profiles) throws NoSelectedCharacterException {
            Platform.runLater(() -> {
                for (GameProfile profile : profiles) {
                    Canvas portraitCanvas = new Canvas(32, 32);
                    TexturesLoader.bindAvatar(portraitCanvas, service, profile.getId());

                    IconedItem accountItem = new IconedItem(portraitCanvas, profile.getName());
                    accountItem.setOnAction(event -> {
                        selectedProfile = profile;
                        latch.countDown();
                    });
                    listBox.add(accountItem);
                }
                Controllers.dialog(this);
            });

            try {
                latch.await();

                if (selectedProfile == null)
                    throw new NoSelectedCharacterException();

                return selectedProfile;
            } catch (InterruptedException ignored) {
                throw new NoSelectedCharacterException();
            } finally {
                Platform.runLater(() -> fireEvent(new DialogCloseEvent()));
            }
        }
    }
}
