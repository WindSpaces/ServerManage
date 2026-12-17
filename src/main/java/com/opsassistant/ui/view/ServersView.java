package com.opsassistant.ui.view;

import com.opsassistant.app.AppContext;
import com.opsassistant.domain.server.AuthType;
import com.opsassistant.domain.server.ServerProfile;
import com.opsassistant.infrastructure.sftp.SftpException;
import com.opsassistant.ui.component.EditorSubPanel;
import com.opsassistant.ui.component.FrostedComboPopup;
import com.opsassistant.ui.component.UiDialogs;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.PasswordField;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.SplitPane;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import javafx.stage.Window;

import java.io.File;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

public class ServersView extends VBox {
    private final AppContext ctx;
    private final Runnable onConnectedNavigate;
    private final ObservableList<ServerProfile> serverItems = FXCollections.observableArrayList();
    private final ListView<ServerProfile> serverListView = new ListView<>(serverItems);

    private EditorSubPanel editorSubPanel;
    private ServerProfile editingProfile;
    private boolean isNewDraft = false;
    private boolean loadingForm = false;
    private boolean dirty = false;
    private boolean suppressListSelection = false;

    private final TextField nameField = new TextField();
    private final TextField hostField = new TextField();
    private final TextField portField = new TextField("22");
    private final TextField usernameField = new TextField();
    private final ComboBox<AuthType> authTypeCombo = new ComboBox<>(FXCollections.observableArrayList(AuthType.values()));
    private final PasswordField passwordField = new PasswordField();
    private final CheckBox rememberPasswordCheck = new CheckBox("加密保存密码");
    private final Button clearPasswordBtn = new Button("清除已存");
    private final TextField keyPathField = new TextField();
    private final PasswordField passphraseField = new PasswordField();
    private final CheckBox rememberPassphraseCheck = new CheckBox("加密保存口令");
    private final Button clearPassphraseBtn = new Button("清除已存");
    private final TextField defaultDirField = new TextField("/");
    private final TextField fingerprintField = new TextField();
    private final TextArea notesArea = new TextArea();
    private final Label statusLabel = new Label();

    private final Button chooseKeyBtn = new Button("选择私钥...");
    private final Button clearFingerprintBtn = new Button("清除指纹");
    private final Button testBtn = new Button("测试连接");
    private final Button connectBtn = new Button("连接服务器");
    private final Button disconnectBtn = new Button("断开连接");

    private final AtomicLong refreshSeq = new AtomicLong(0);

    public ServersView(AppContext ctx, Runnable onConnectedNavigate) {
        this.ctx = ctx;
        this.onConnectedNavigate = onConnectedNavigate;

        setSpacing(12);
        setPadding(new Insets(16));

        Label title = new Label("服务器连接管理");
        title.getStyleClass().add("page-title");

        Label subtitle = new Label("管理 Linux SSH/SFTP 连接配置。支持勾选本机加密保存密码/口令（Windows DPAPI + AES-256-GCM，仅当前系统用户可解密，绝不写入数据库或日志）。");
        subtitle.getStyleClass().add("muted-text");
        subtitle.setWrapText(true);

        ScrollPane formBody = buildFormBody();
        this.editorSubPanel = new EditorSubPanel(
                "未打开任何服务器配置",
                "从左侧列表选择一台服务器查看、编辑或建立 SFTP 连接，或点击下方按钮新建服务器配置。",
                "+ 新建服务器",
                formBody,
                this::requestNewProfile,
                this::requestCloseEditor
        );

        SplitPane split = new SplitPane();
        VBox.setVgrow(split, Priority.ALWAYS);

        VBox leftPane = buildLeftListPane();
        split.getItems().addAll(leftPane, editorSubPanel);
        split.setDividerPositions(0.32);

        getChildren().addAll(title, subtitle, split);

        installDirtyTracking();
        refreshList();
    }

    private void installDirtyTracking() {
        Runnable mark = this::markDirty;
        nameField.textProperty().addListener((o, ov, nv) -> mark.run());
        hostField.textProperty().addListener((o, ov, nv) -> mark.run());
        portField.textProperty().addListener((o, ov, nv) -> mark.run());
        usernameField.textProperty().addListener((o, ov, nv) -> mark.run());
        authTypeCombo.valueProperty().addListener((o, ov, nv) -> mark.run());
        passwordField.textProperty().addListener((o, ov, nv) -> mark.run());
        rememberPasswordCheck.selectedProperty().addListener((o, ov, nv) -> mark.run());
        keyPathField.textProperty().addListener((o, ov, nv) -> mark.run());
        passphraseField.textProperty().addListener((o, ov, nv) -> mark.run());
        rememberPassphraseCheck.selectedProperty().addListener((o, ov, nv) -> mark.run());
        defaultDirField.textProperty().addListener((o, ov, nv) -> mark.run());
        notesArea.textProperty().addListener((o, ov, nv) -> mark.run());
    }

    private void markDirty() {
        if (!loadingForm && editorSubPanel != null && editorSubPanel.isOpen()) {
            dirty = true;
            editorSubPanel.setDirty(true);
        }
    }

    private void clearDirty() {
        dirty = false;
        if (editorSubPanel != null) {
            editorSubPanel.setDirty(false);
        }
    }

    private VBox buildLeftListPane() {
        VBox box = new VBox(10);
        box.setPadding(new Insets(12));
        box.getStyleClass().add("card");

        HBox bar = new HBox(8);
        bar.setAlignment(Pos.CENTER_LEFT);
        Label lbl = new Label("已保存服务器");
        lbl.getStyleClass().add("section-title");
        Button addBtn = new Button("+ 新建");
        addBtn.getStyleClass().add("primary-button");
        addBtn.setOnAction(e -> requestNewProfile());
        Button deleteBtn = new Button("删除");
        deleteBtn.getStyleClass().add("danger-button");
        deleteBtn.setOnAction(e -> deleteSelected());
        bar.getChildren().addAll(lbl, addBtn, deleteBtn);

        serverListView.setPlaceholder(new Label("暂无已保存服务器，点击“+ 新建”添加"));
        serverListView.setCellFactory(lv -> new ListCell<>() {
            @Override
            protected void updateItem(ServerProfile item, boolean empty) {
                super.updateItem(item, empty);
                if (empty || item == null) {
                    setText(null);
                } else {
                    ServerProfile active = ctx.getServerConnectionService().getActiveServer();
                    boolean isConn = active != null && active.getId().equals(item.getId())
                            && ctx.getServerConnectionService().isConnected();
                    boolean hasVaultCred = ctx.getServerConnectionService().isPasswordPersisted(item.getId())
                            || ctx.getServerConnectionService().isPassphrasePersisted(item.getId());
                    setText((isConn ? "● " : "") + item.getName() + (hasVaultCred ? "  🔒" : "") + "\n"
                            + item.getUsername() + "@" + item.getHost() + ":" + item.getPort());
                }
            }
        });
        serverListView.getSelectionModel().selectedItemProperty().addListener((obs, oldV, newV) -> {
            if (suppressListSelection || newV == null) return;
            if (editorSubPanel.isOpen() && !isNewDraft && editingProfile != null
                    && editingProfile.getId().equals(newV.getId())) {
                return;
            }
            if (!confirmLeaveCurrentEditor()) {
                restoreListSelection(oldV);
                return;
            }
            isNewDraft = false;
            editorSubPanel.openWithTransition(false, newV.getName(), () -> loadIntoForm(newV));
        });
        VBox.setVgrow(serverListView, Priority.ALWAYS);

        box.getChildren().addAll(bar, serverListView);
        return box;
    }

    private ScrollPane buildFormBody() {
        VBox box = new VBox(12);
        box.setPadding(new Insets(6, 4, 8, 2));

        GridPane grid = new GridPane();
        grid.setHgap(10);
        grid.setVgap(10);

        nameField.setPromptText("例如：prod-order-01");
        hostField.setPromptText("主机名或 IP，例如：192.168.1.100");
        usernameField.setPromptText("Linux 用户名，例如：deploy");
        passwordField.setPromptText("输入服务器登录密码（勾选右侧“加密保存密码”重启免输）");
        rememberPasswordCheck.setMinWidth(Region.USE_PREF_SIZE);
        rememberPasswordCheck.setTooltip(new Tooltip("勾选后通过 Windows DPAPI + AES-256-GCM 加密存入本机受限保险库，重启应用无需重输"));
        clearPasswordBtn.getStyleClass().add("secondary-button");
        clearPasswordBtn.setMinWidth(Region.USE_PREF_SIZE);
        clearPasswordBtn.setOnAction(e -> {
            if (editingProfile != null) {
                ctx.getServerConnectionService().clearServerPassword(editingProfile.getId());
            }
            loadingForm = true;
            try {
                passwordField.clear();
                rememberPasswordCheck.setSelected(false);
                updateCredentialHints();
            } finally {
                loadingForm = false;
            }
            refreshList();
            statusLabel.setText("已清除该服务器已保存的登录密码。");
        });

        keyPathField.setPromptText("仅保存私钥文件路径，不保存私钥内容");
        passphraseField.setPromptText("若私钥无口令可留空（勾选右侧可本机加密保存）");
        rememberPassphraseCheck.setMinWidth(Region.USE_PREF_SIZE);
        rememberPassphraseCheck.setTooltip(new Tooltip("勾选后通过 Windows DPAPI + AES-256-GCM 加密存入本机受限保险库，重启应用无需重输"));
        clearPassphraseBtn.getStyleClass().add("secondary-button");
        clearPassphraseBtn.setMinWidth(Region.USE_PREF_SIZE);
        clearPassphraseBtn.setOnAction(e -> {
            if (editingProfile != null) {
                ctx.getServerConnectionService().clearServerPassphrase(editingProfile.getId());
            }
            loadingForm = true;
            try {
                passphraseField.clear();
                rememberPassphraseCheck.setSelected(false);
                updateCredentialHints();
            } finally {
                loadingForm = false;
            }
            refreshList();
            statusLabel.setText("已清除该服务器已保存的私钥口令。");
        });
        defaultDirField.setPromptText("例如：/opt/order-service/releases");
        fingerprintField.setEditable(false);
        fingerprintField.setPromptText("首次连接确认后自动记录 SHA-256 指纹");
        notesArea.setPrefRowCount(3);

        authTypeCombo.setCellFactory(cb -> new ListCell<>() {
            @Override
            protected void updateItem(AuthType item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? null : item.getDisplayName());
            }
        });
        authTypeCombo.setButtonCell(new ListCell<>() {
            @Override
            protected void updateItem(AuthType item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? null : item.getDisplayName());
            }
        });
        authTypeCombo.valueProperty().addListener((obs, o, n) -> updateAuthFieldState());
        FrostedComboPopup.install(authTypeCombo);

        chooseKeyBtn.getStyleClass().add("secondary-button");
        chooseKeyBtn.setOnAction(e -> {
            FileChooser chooser = new FileChooser();
            chooser.setTitle("选择 SSH 私钥文件");
            File f = chooser.showOpenDialog(getWindow());
            if (f != null) {
                keyPathField.setText(f.getAbsolutePath());
            }
        });

        clearFingerprintBtn.getStyleClass().add("secondary-button");
        clearFingerprintBtn.setOnAction(e -> {
            if (editingProfile != null && UiDialogs.showConfirm(getWindow(),
                    "清除主机指纹", "确定要清除已保存的主机指纹吗？",
                    "下次连接该服务器时将重新提示核对 SHA-256 指纹。")) {
                editingProfile.setHostKeyAlgorithm(null);
                editingProfile.setHostKeyFingerprint(null);
                fingerprintField.setText("");
                if (ctx.getServerConnectionService().findProfile(editingProfile.getId()).isPresent()) {
                    ctx.getServerConnectionService().saveProfile(editingProfile);
                }
            }
        });

        int row = 0;
        addRow(grid, row++, "显示名称 *", nameField);
        addRow(grid, row++, "主机地址 *", hostField);
        addRow(grid, row++, "端口 *", portField);
        addRow(grid, row++, "用户名 *", usernameField);
        addRow(grid, row++, "认证方式", authTypeCombo);

        HBox pwdRow = new HBox(8, passwordField, rememberPasswordCheck, clearPasswordBtn);
        pwdRow.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(passwordField, Priority.ALWAYS);
        addRow(grid, row++, "登录密码", pwdRow);

        HBox keyRow = new HBox(8, keyPathField, chooseKeyBtn);
        HBox.setHgrow(keyPathField, Priority.ALWAYS);
        addRow(grid, row++, "私钥文件路径", keyRow);

        HBox passRow = new HBox(8, passphraseField, rememberPassphraseCheck, clearPassphraseBtn);
        passRow.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(passphraseField, Priority.ALWAYS);
        addRow(grid, row++, "私钥口令", passRow);
        addRow(grid, row++, "默认远程目录", defaultDirField);

        HBox fpRow = new HBox(8, fingerprintField, clearFingerprintBtn);
        HBox.setHgrow(fingerprintField, Priority.ALWAYS);
        addRow(grid, row++, "已知主机指纹", fpRow);
        addRow(grid, row++, "备注", notesArea);

        GridPane.setHgrow(nameField, Priority.ALWAYS);
        GridPane.setHgrow(hostField, Priority.ALWAYS);
        GridPane.setHgrow(usernameField, Priority.ALWAYS);
        GridPane.setHgrow(pwdRow, Priority.ALWAYS);
        GridPane.setHgrow(keyRow, Priority.ALWAYS);
        GridPane.setHgrow(passRow, Priority.ALWAYS);
        GridPane.setHgrow(fpRow, Priority.ALWAYS);
        GridPane.setHgrow(notesArea, Priority.ALWAYS);

        Button saveBtn = new Button("保存配置");
        saveBtn.getStyleClass().add("secondary-button");
        saveBtn.setOnAction(e -> saveCurrentForm());

        testBtn.getStyleClass().add("secondary-button");
        testBtn.setOnAction(e -> runTestConnection());

        connectBtn.getStyleClass().add("primary-button");
        connectBtn.setOnAction(e -> runConnect());

        disconnectBtn.getStyleClass().add("danger-button");
        disconnectBtn.setOnAction(e -> {
            disconnectBtn.setDisable(true);
            ctx.getBackgroundExecutor().submit(() -> {
                ctx.getServerConnectionService().disconnect();
                Platform.runLater(() -> {
                    disconnectBtn.setDisable(false);
                    statusLabel.setText("已断开 SFTP 连接。");
                    refreshList();
                });
            });
        });

        HBox actions = new HBox(10, saveBtn, testBtn, connectBtn, disconnectBtn);
        actions.setAlignment(Pos.CENTER_LEFT);

        statusLabel.setWrapText(true);
        statusLabel.getStyleClass().add("muted-text");

        box.getChildren().addAll(grid, actions, statusLabel);
        ScrollPane scroll = new ScrollPane(box);
        scroll.setFitToWidth(true);
        return scroll;
    }

    private void addRow(GridPane grid, int row, String label, javafx.scene.Node control) {
        Label l = new Label(label);
        l.setMinWidth(115);
        grid.add(l, 0, row);
        grid.add(control, 1, row);
    }

    private boolean confirmLeaveCurrentEditor() {
        if (!editorSubPanel.isOpen() || !dirty) {
            return true;
        }
        String label = nameField.getText().isBlank() ? "服务器配置" : nameField.getText().trim();
        UiDialogs.UnsavedDecision decision = UiDialogs.askUnsavedChanges(getWindow(), label);
        if (decision == UiDialogs.UnsavedDecision.CANCEL) {
            return false;
        }
        if (decision == UiDialogs.UnsavedDecision.SAVE_AND_CONTINUE) {
            return saveCurrentForm();
        }
        clearDirty();
        return true;
    }

    private void restoreListSelection(ServerProfile previous) {
        Platform.runLater(() -> {
            suppressListSelection = true;
            try {
                if (previous != null && !isNewDraft) {
                    serverListView.getSelectionModel().select(previous);
                } else {
                    serverListView.getSelectionModel().clearSelection();
                }
            } finally {
                suppressListSelection = false;
            }
        });
    }

    private void requestNewProfile() {
        if (!confirmLeaveCurrentEditor()) {
            return;
        }
        suppressListSelection = true;
        try {
            serverListView.getSelectionModel().clearSelection();
        } finally {
            suppressListSelection = false;
        }
        isNewDraft = true;
        editorSubPanel.openWithTransition(true, "新建服务器配置", this::populateNewProfileForm);
    }

    private void requestCloseEditor() {
        if (!confirmLeaveCurrentEditor()) {
            return;
        }
        suppressListSelection = true;
        try {
            serverListView.getSelectionModel().clearSelection();
            serverListView.refresh();
        } finally {
            suppressListSelection = false;
        }
        editingProfile = null;
        isNewDraft = false;
        clearDirty();
        editorSubPanel.closeWithTransition(null);
    }

    public void refreshList() {
        long seq = refreshSeq.incrementAndGet();
        ctx.getBackgroundExecutor().submit(() -> {
            List<ServerProfile> all = ctx.getServerConnectionService().listProfiles();
            Platform.runLater(() -> {
                if (refreshSeq.get() != seq) return;
                suppressListSelection = true;
                try {
                    String selectedId = (!isNewDraft && editingProfile != null) ? editingProfile.getId() : null;
                    serverItems.setAll(all);
                    if (selectedId != null && editorSubPanel.isOpen()) {
                        for (ServerProfile p : all) {
                            if (selectedId.equals(p.getId())) {
                                serverListView.getSelectionModel().select(p);
                                break;
                            }
                        }
                    }
                    serverListView.refresh();
                } finally {
                    suppressListSelection = false;
                }
            });
        });
    }

    private void populateNewProfileForm() {
        loadingForm = true;
        try {
            editingProfile = new ServerProfile();
            nameField.setText("");
            hostField.setText("");
            portField.setText("22");
            usernameField.setText("");
            authTypeCombo.setValue(AuthType.PASSWORD);
            passwordField.setText("");
            rememberPasswordCheck.setSelected(true);
            keyPathField.setText("");
            passphraseField.setText("");
            rememberPassphraseCheck.setSelected(false);
            defaultDirField.setText("/");
            fingerprintField.setText("");
            notesArea.setText("");
            statusLabel.setText("填写服务器地址与认证信息后，可先点击“测试连接”或直接“连接服务器”。");
            updateAuthFieldState();
            updateCredentialHints();
            clearDirty();
            nameField.requestFocus();
        } finally {
            loadingForm = false;
        }
    }

    private void loadIntoForm(ServerProfile p) {
        loadingForm = true;
        try {
            editingProfile = p;
            nameField.setText(p.getName() == null ? "" : p.getName());
            hostField.setText(p.getHost() == null ? "" : p.getHost());
            portField.setText(String.valueOf(p.getPort()));
            usernameField.setText(p.getUsername() == null ? "" : p.getUsername());
            authTypeCombo.setValue(p.getAuthType());
            // Never populate plaintext saved passwords into UI controls; keep empty and auto-use vault credential on connect
            passwordField.setText("");
            rememberPasswordCheck.setSelected(ctx.getServerConnectionService().isPasswordPersisted(p.getId()));
            keyPathField.setText(p.getPrivateKeyPath() == null ? "" : p.getPrivateKeyPath());
            passphraseField.setText("");
            rememberPassphraseCheck.setSelected(ctx.getServerConnectionService().isPassphrasePersisted(p.getId()));
            defaultDirField.setText(p.getDefaultRemoteDir() == null ? "/" : p.getDefaultRemoteDir());
            String fp = p.getHostKeyFingerprint();
            fingerprintField.setText(fp == null || fp.isBlank() ? "" : (p.getHostKeyAlgorithm() + " " + fp));
            notesArea.setText(p.getNotes() == null ? "" : p.getNotes());
            statusLabel.setText("");
            updateAuthFieldState();
            updateCredentialHints();
            clearDirty();
        } finally {
            loadingForm = false;
        }
    }

    private void updateAuthFieldState() {
        boolean isPwd = authTypeCombo.getValue() == AuthType.PASSWORD;
        passwordField.setDisable(!isPwd);
        rememberPasswordCheck.setDisable(!isPwd);
        clearPasswordBtn.setDisable(!isPwd);
        keyPathField.setDisable(isPwd);
        chooseKeyBtn.setDisable(isPwd);
        passphraseField.setDisable(isPwd);
        rememberPassphraseCheck.setDisable(isPwd);
        clearPassphraseBtn.setDisable(isPwd);
    }

    private void updateCredentialHints() {
        String id = editingProfile == null ? null : editingProfile.getId();
        boolean pwdPersisted = id != null && ctx.getServerConnectionService().isPasswordPersisted(id);
        boolean pwdInMem = id != null && ctx.getServerConnectionService().hasSavedPassword(id);
        if (pwdPersisted) {
            passwordField.setPromptText("🔒 已加密保存（留空直接沿用已存密码，输入新密码可覆盖）");
        } else if (pwdInMem) {
            passwordField.setPromptText("当前会话已缓存密码（勾选右侧并保存可加密持久化）");
        } else {
            passwordField.setPromptText("输入服务器登录密码（勾选右侧“加密保存密码”重启免输）");
        }
        clearPasswordBtn.setVisible(pwdInMem);
        clearPasswordBtn.setManaged(pwdInMem);

        boolean passPersisted = id != null && ctx.getServerConnectionService().isPassphrasePersisted(id);
        boolean passInMem = id != null && ctx.getServerConnectionService().hasSavedPassphrase(id);
        if (passPersisted) {
            passphraseField.setPromptText("🔒 已加密保存（留空直接沿用已存口令，输入新口令可覆盖）");
        } else if (passInMem) {
            passphraseField.setPromptText("当前会话已缓存口令（勾选右侧并保存可加密持久化）");
        } else {
            passphraseField.setPromptText("若私钥无口令可留空（勾选右侧可本机加密保存）");
        }
        clearPassphraseBtn.setVisible(passInMem);
        clearPassphraseBtn.setManaged(passInMem);
    }

    private ServerProfile collectForm() {
        if (editingProfile == null) {
            editingProfile = new ServerProfile();
        }
        editingProfile.setName(nameField.getText().trim());
        editingProfile.setHost(hostField.getText().trim());
        try {
            editingProfile.setPort(Integer.parseInt(portField.getText().trim()));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("端口必须为有效数字。");
        }
        editingProfile.setUsername(usernameField.getText().trim());
        editingProfile.setAuthType(authTypeCombo.getValue() == null ? AuthType.PASSWORD : authTypeCombo.getValue());
        editingProfile.setPrivateKeyPath(keyPathField.getText().trim());
        editingProfile.setDefaultRemoteDir(defaultDirField.getText().isBlank() ? "/" : defaultDirField.getText().trim());
        editingProfile.setNotes(notesArea.getText());
        return editingProfile;
    }

    private boolean saveCurrentForm() {
        try {
            ServerProfile p = collectForm();
            ctx.getServerConnectionService().saveProfile(p);
            String enteredPwd = passwordField.getText();
            String enteredPass = passphraseField.getText();
            ctx.getServerConnectionService().saveServerPassword(p.getId(), enteredPwd, rememberPasswordCheck.isSelected());
            ctx.getServerConnectionService().saveServerPassphrase(p.getId(), enteredPass, rememberPassphraseCheck.isSelected());

            loadingForm = true;
            try {
                // Wipe plaintext password from UI control after storing safely in memory/vault
                passwordField.clear();
                passphraseField.clear();
                updateCredentialHints();
            } finally {
                loadingForm = false;
            }

            isNewDraft = false;
            clearDirty();
            editorSubPanel.updateHeader(false, p.getName());
            refreshList();

            boolean persistedAny = ctx.getServerConnectionService().isPasswordPersisted(p.getId())
                    || ctx.getServerConnectionService().isPassphrasePersisted(p.getId());
            if (persistedAny) {
                String encMode = ctx.getSecretStore().isVaultDpapiBacked()
                        ? "Windows DPAPI + AES-256-GCM"
                        : "AES-256-GCM";
                statusLabel.setText("服务器配置已保存，凭据已通过 " + encMode + " 加密存入本机保险库。");
            } else {
                statusLabel.setText("服务器配置已保存（未持久化密码/口令，仅当前会话有效）。");
            }
            return true;
        } catch (Exception e) {
            UiDialogs.showError(getWindow(), "保存失败", e.getMessage(), null);
            return false;
        }
    }

    private void deleteSelected() {
        ServerProfile sel = serverListView.getSelectionModel().getSelectedItem();
        if (sel == null) return;
        if (UiDialogs.showConfirm(getWindow(), "删除服务器", "确定要删除服务器配置 [" + sel.getName() + "] 吗？",
                "此操作仅删除本地保存的连接配置，不会影响远程服务器。")) {
            ctx.getServerConnectionService().deleteProfile(sel.getId());
            if (editingProfile != null && editingProfile.getId().equals(sel.getId())) {
                editingProfile = null;
                isNewDraft = false;
                clearDirty();
                editorSubPanel.closeWithTransition(null);
            }
            refreshList();
        }
    }

    private void runTestConnection() {
        if (!saveCurrentForm()) return;
        ServerProfile profile = editingProfile;
        String pwd = passwordField.getText();
        String pass = passphraseField.getText();
        setBusy(true, "正在测试连接 " + profile.getHost() + ":" + profile.getPort() + " ...");

        ctx.getBackgroundExecutor().submit(() -> {
            try {
                ctx.getServerConnectionService().testConnection(
                        profile, pwd, pass,
                        UiDialogs.createFxHostKeyCallback(getWindow(), () -> {
                            if (editingProfile != null && editingProfile.getId().equals(profile.getId())) {
                                loadIntoForm(profile);
                            }
                        }));
                Platform.runLater(() -> {
                    setBusy(false, "连接测试成功！");
                    UiDialogs.showInfo(getWindow(), "连接测试成功", "SSH/SFTP 握手与认证通过",
                            "主机：" + profile.getHost() + ":" + profile.getPort());
                });
            } catch (SftpException e) {
                Platform.runLater(() -> {
                    setBusy(false, "测试失败：" + e.getUserMessage());
                    UiDialogs.showError(getWindow(), "连接测试失败", e.getUserMessage(), e.getTechnicalDetail());
                });
            } catch (Exception e) {
                Platform.runLater(() -> {
                    setBusy(false, "测试失败：" + e.getMessage());
                    UiDialogs.showError(getWindow(), "连接测试失败", e.getMessage(), e.toString());
                });
            }
        });
    }

    private void runConnect() {
        if (!saveCurrentForm()) return;
        ServerProfile profile = editingProfile;
        String pwd = passwordField.getText();
        String pass = passphraseField.getText();
        setBusy(true, "正在连接 " + profile.getName() + " ...");

        ctx.getBackgroundExecutor().submit(() -> {
            try {
                String initDir = ctx.getServerConnectionService().connect(
                        profile, pwd, pass,
                        UiDialogs.createFxHostKeyCallback(getWindow(), () -> {
                            if (editingProfile != null && editingProfile.getId().equals(profile.getId())) {
                                loadIntoForm(profile);
                            }
                        }));
                Platform.runLater(() -> {
                    setBusy(false, "已连接到 " + profile.getName() + "，当前目录：" + initDir);
                    refreshList();
                    if (onConnectedNavigate != null) {
                        onConnectedNavigate.run();
                    }
                });
            } catch (SftpException e) {
                Platform.runLater(() -> {
                    setBusy(false, "连接失败：" + e.getUserMessage());
                    UiDialogs.showError(getWindow(), "SFTP 连接失败", e.getUserMessage(), e.getTechnicalDetail());
                });
            } catch (Exception e) {
                Platform.runLater(() -> {
                    setBusy(false, "连接失败：" + e.getMessage());
                    UiDialogs.showError(getWindow(), "SFTP 连接失败", e.getMessage(), e.toString());
                });
            }
        });
    }

    private void setBusy(boolean busy, String message) {
        testBtn.setDisable(busy);
        connectBtn.setDisable(busy);
        statusLabel.setText(message);
    }

    private Window getWindow() {
        return getScene() == null ? null : getScene().getWindow();
    }
}
