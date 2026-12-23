package com.opsassistant.ui.view;

import com.opsassistant.app.AppContext;
import com.opsassistant.application.AiProviderService;
import com.opsassistant.application.KnowledgeBackupService;
import com.opsassistant.application.KnowledgeService;
import com.opsassistant.domain.ai.AiProviderProfile;
import com.opsassistant.domain.ai.AiProviderType;
import com.opsassistant.domain.ai.AiTestResult;
import com.opsassistant.domain.knowledge.KnowledgeBackupPreview;
import com.opsassistant.domain.server.ConnectionState;
import com.opsassistant.ui.component.EditorSubPanel;
import com.opsassistant.ui.component.FrostedComboPopup;
import com.opsassistant.ui.component.UiDialogs;
import javafx.application.Platform;
import javafx.beans.property.SimpleStringProperty;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.PasswordField;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Spinner;
import javafx.scene.control.SplitPane;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.control.TitledPane;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.DirectoryChooser;
import javafx.stage.FileChooser;
import javafx.stage.Window;

import java.io.File;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

public class SettingsView extends VBox {
    private final AppContext ctx;
    private final Runnable onSettingsChanged;

    private final ObservableList<AiProviderProfile> providerItems = FXCollections.observableArrayList();
    private final TableView<AiProviderProfile> providerTable = new TableView<>(providerItems);

    private final ComboBox<AiProviderProfile> activeChatCombo = new ComboBox<>();
    private final ComboBox<AiProviderProfile> activeEmbCombo = new ComboBox<>();
    private final Spinner<Integer> topKSpinner = new Spinner<>(1, 20, 5);

    private EditorSubPanel editorSubPanel;
    private AiProviderProfile editingProvider;
    private boolean isNewDraft = false;
    private boolean loadingForm = false;
    private boolean dirty = false;
    private boolean suppressTableSelection = false;

    private final ComboBox<AiProviderType> typeCombo = new ComboBox<>(FXCollections.observableArrayList(AiProviderType.values()));
    private final TextField nameField = new TextField();
    private final PasswordField apiKeyField = new PasswordField();
    private final Button fetchModelsBtn = new Button("获取模型列表");

    private final CheckBox chatEnabledCheck = new CheckBox("启用聊天模型 (Chat)");
    private final ComboBox<String> chatModelCombo = new ComboBox<>();

    private final CheckBox embEnabledCheck = new CheckBox("启用向量模型 (Embedding)");
    private final ComboBox<String> embModelCombo = new ComboBox<>();
    private final Label embHintLabel = new Label();

    private final TitledPane advancedPane = new TitledPane();
    private final TextField chatBaseUrlField = new TextField();
    private final TextField embBaseUrlField = new TextField();
    private final TextField timeoutField = new TextField("60");
    private final TextArea extraHeadersArea = new TextArea();
    private final Label testStatusLabel = new Label();
    private final Button cleanupBackupsBtn = new Button("立即清理当前目录过期备份");

    private boolean updatingActiveCombos = false;
    private final AtomicLong refreshSeq = new AtomicLong(0);
    private Set<String> defaultPresetNames;

    public SettingsView(AppContext ctx, Runnable onSettingsChanged) {
        this.ctx = ctx;
        this.onSettingsChanged = onSettingsChanged;

        setSpacing(12);
        setPadding(new Insets(16));

        Label pageTitle = new Label("设置 · AI 服务商与本地数据管理");
        pageTitle.getStyleClass().add("page-title");

        VBox activeModelCard = buildActiveModelCard();

        ScrollPane formBody = buildProviderFormBody();
        this.editorSubPanel = new EditorSubPanel(
                "未打开任何 AI 服务配置",
                "点击左侧列表选择已有服务商进行修改，或点击下方按钮新增新的 AI 服务商配置。",
                "+ 新增 AI 服务",
                formBody,
                this::requestNewProvider,
                this::requestCloseEditor
        );

        SplitPane split = new SplitPane();
        VBox.setVgrow(split, Priority.ALWAYS);
        split.getItems().addAll(buildProviderListCard(), editorSubPanel);
        split.setDividerPositions(0.42);

        VBox dataCard = buildDataManagementCard();

        getChildren().addAll(pageTitle, activeModelCard, split, dataCard);
        ctx.getServerConnectionService().addStateListener((srv, state) ->
                Platform.runLater(() -> syncRemoteBackupControls(state)));
        syncRemoteBackupControls(ctx.getServerConnectionService().getConnectionState());
        installDirtyTracking();
        refreshAll();
    }

    private void installDirtyTracking() {
        Runnable mark = this::markDirty;
        nameField.textProperty().addListener((o, ov, nv) -> mark.run());
        apiKeyField.textProperty().addListener((o, ov, nv) -> mark.run());
        chatEnabledCheck.selectedProperty().addListener((o, ov, nv) -> mark.run());
        chatModelCombo.valueProperty().addListener((o, ov, nv) -> mark.run());
        if (chatModelCombo.getEditor() != null) {
            chatModelCombo.getEditor().textProperty().addListener((o, ov, nv) -> mark.run());
        }
        embEnabledCheck.selectedProperty().addListener((o, ov, nv) -> mark.run());
        embModelCombo.valueProperty().addListener((o, ov, nv) -> mark.run());
        if (embModelCombo.getEditor() != null) {
            embModelCombo.getEditor().textProperty().addListener((o, ov, nv) -> mark.run());
        }
        chatBaseUrlField.textProperty().addListener((o, ov, nv) -> mark.run());
        embBaseUrlField.textProperty().addListener((o, ov, nv) -> mark.run());
        timeoutField.textProperty().addListener((o, ov, nv) -> mark.run());
        extraHeadersArea.textProperty().addListener((o, ov, nv) -> mark.run());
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

    private VBox buildActiveModelCard() {
        VBox card = new VBox(8);
        card.getStyleClass().add("card");

        Label title = new Label("当前生效模型组合（聊天与向量可来自不同服务商）");
        title.getStyleClass().add("section-title");

        configureProviderCombo(activeChatCombo, "未选择聊天服务");
        configureProviderCombo(activeEmbCombo, "不使用向量（仅关键词检索）");

        activeChatCombo.valueProperty().addListener((obs, o, n) -> {
            if (updatingActiveCombos) return;
            try {
                ctx.getAiProviderService().setActiveChatProvider(n == null ? null : n.getId());
                notifyChanged();
            } catch (Exception e) {
                UiDialogs.showError(getWindow(), "设置失败", e.getMessage(), null);
            }
        });

        activeEmbCombo.valueProperty().addListener((obs, o, n) -> {
            if (updatingActiveCombos) return;
            try {
                ctx.getAiProviderService().setActiveEmbeddingProvider(n == null ? null : n.getId());
                notifyChanged();
                if (n != null && ctx.getKnowledgeService().isIndexRebuildRequired()) {
                    UiDialogs.showInfo(getWindow(), "向量模型已切换",
                            "检测到已切换 Embedding 服务或模型",
                            "为避免混用不同模型生成的向量，请点击“重建向量索引”。在重建完成前，问答将自动降级为关键词检索。");
                }
            } catch (Exception e) {
                UiDialogs.showError(getWindow(), "设置失败", e.getMessage(), null);
            }
        });

        topKSpinner.setEditable(true);
        topKSpinner.setPrefWidth(75);
        topKSpinner.valueProperty().addListener((obs, o, n) -> {
            if (!updatingActiveCombos && n != null) {
                ctx.getAiProviderService().setRagTopK(n);
            }
        });

        Button rebuildIdxBtn = new Button("重建向量索引");
        rebuildIdxBtn.getStyleClass().add("secondary-button");
        rebuildIdxBtn.setOnAction(e -> runRebuildIndex());

        HBox row = new HBox(10,
                new Label("聊天服务："), activeChatCombo,
                new Label("向量服务："), activeEmbCombo,
                new Label("检索 Top-K："), topKSpinner,
                rebuildIdxBtn);
        row.setAlignment(Pos.CENTER_LEFT);

        card.getChildren().addAll(title, row);
        return card;
    }

    @SuppressWarnings("unchecked")
    private VBox buildProviderListCard() {
        VBox card = new VBox(8);
        card.getStyleClass().add("card");

        Label title = new Label("AI 服务商列表");
        title.getStyleClass().add("section-title");

        Button addBtn = new Button("+ 新增 AI 服务");
        addBtn.getStyleClass().add("primary-button");
        addBtn.setOnAction(e -> requestNewProvider());

        Button deleteBtn = new Button("删除");
        deleteBtn.getStyleClass().add("danger-button");
        deleteBtn.setOnAction(e -> deleteSelectedProvider());

        HBox toolbar = new HBox(8, addBtn, deleteBtn);

        TableColumn<AiProviderProfile, String> nameCol = new TableColumn<>("名称");
        nameCol.setCellValueFactory(c -> new SimpleStringProperty(c.getValue().getName()));
        nameCol.setPrefWidth(130);

        TableColumn<AiProviderProfile, String> capCol = new TableColumn<>("能力");
        capCol.setCellValueFactory(c -> {
            AiProviderProfile p = c.getValue();
            String caps = (p.isChatEnabled() ? "Chat" : "") + (p.isChatEnabled() && p.isEmbeddingEnabled() ? " + " : "")
                    + (p.isEmbeddingEnabled() ? "Embed" : "");
            return new SimpleStringProperty(caps);
        });
        capCol.setPrefWidth(82);

        TableColumn<AiProviderProfile, String> modelCol = new TableColumn<>("已选模型");
        modelCol.setCellValueFactory(c -> new SimpleStringProperty(
                (c.getValue().getChatModel() == null ? "" : c.getValue().getChatModel())
                        + (c.getValue().isEmbeddingEnabled() ? " / " + c.getValue().getEmbeddingModel() : "")));
        modelCol.setPrefWidth(135);

        TableColumn<AiProviderProfile, String> keyCol = new TableColumn<>("API Key");
        keyCol.setCellValueFactory(c -> new SimpleStringProperty(
                ctx.getAiProviderService().hasSessionApiKey(c.getValue().getId()) ? "已保存(加密)" : "未配置"));
        keyCol.setPrefWidth(82);

        providerTable.getColumns().setAll(nameCol, capCol, modelCol, keyCol);
        providerTable.getSelectionModel().selectedItemProperty().addListener((obs, oldSel, newSel) -> {
            if (suppressTableSelection || newSel == null) return;
            if (editorSubPanel.isOpen() && !isNewDraft && editingProvider != null
                    && editingProvider.getId().equals(newSel.getId())) {
                return;
            }
            if (!confirmLeaveCurrentEditor()) {
                restoreTableSelection(oldSel);
                return;
            }
            isNewDraft = false;
            editorSubPanel.openWithTransition(false, newSel.getName(), () -> loadProviderForm(newSel));
        });
        VBox.setVgrow(providerTable, Priority.ALWAYS);

        card.getChildren().addAll(title, toolbar, providerTable);
        return card;
    }

    private ScrollPane buildProviderFormBody() {
        VBox box = new VBox(12);
        box.setPadding(new Insets(6, 4, 8, 2));

        Label formTitle = new Label("快速配置：选服务商 → 填 API Key → 一键获取并下拉选择模型");
        formTitle.getStyleClass().add("muted-text");

        typeCombo.setMaxWidth(Double.MAX_VALUE);
        typeCombo.setVisibleRowCount(10);
        FrostedComboPopup.install(typeCombo);
        typeCombo.setCellFactory(cb -> new ListCell<>() {
            @Override
            protected void updateItem(AiProviderType item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? null : item.getDisplayName());
            }
        });
        typeCombo.setButtonCell(new ListCell<>() {
            @Override
            protected void updateItem(AiProviderType item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? null : item.getDisplayName());
            }
        });
        typeCombo.valueProperty().addListener((obs, oldType, newType) -> {
            if (loadingForm || newType == null) return;
            applyPresetOnTypeSwitch(newType);
            markDirty();
        });

        nameField.setPromptText("例如：OpenRouter / Google Gemini / Kimi / DeepSeek");
        apiKeyField.setPromptText("输入 API Key（保存后本地 AES-256 加密存储，下次打开自动加载）");
        fetchModelsBtn.getStyleClass().add("primary-button");
        fetchModelsBtn.setOnAction(e -> runFetchModels());

        HBox apiKeyRow = new HBox(8, apiKeyField, fetchModelsBtn);
        HBox.setHgrow(apiKeyField, Priority.ALWAYS);

        chatModelCombo.setEditable(true);
        chatModelCombo.setMaxWidth(Double.MAX_VALUE);
        FrostedComboPopup.install(chatModelCombo);
        chatModelCombo.setPromptText("点击“获取模型列表”后下拉选择，或直接输入模型名");
        chatEnabledCheck.selectedProperty().addListener((obs, o, enabled) -> chatModelCombo.setDisable(!enabled));

        embModelCombo.setEditable(true);
        embModelCombo.setMaxWidth(Double.MAX_VALUE);
        FrostedComboPopup.install(embModelCombo);
        embModelCombo.setPromptText("点击“获取模型列表”后下拉选择向量模型，或手动输入");
        embEnabledCheck.selectedProperty().addListener((obs, o, enabled) -> embModelCombo.setDisable(!enabled));

        embHintLabel.getStyleClass().add("muted-text");
        embHintLabel.setWrapText(true);

        GridPane mainGrid = new GridPane();
        mainGrid.setHgap(10);
        mainGrid.setVgap(10);

        int r = 0;
        addRow(mainGrid, r++, "1. 选择服务商", typeCombo);
        addRow(mainGrid, r++, "配置名称", nameField);
        addRow(mainGrid, r++, "2. API Key", apiKeyRow);
        mainGrid.add(chatEnabledCheck, 0, r);
        mainGrid.add(chatModelCombo, 1, r++);
        mainGrid.add(embEnabledCheck, 0, r);
        mainGrid.add(embModelCombo, 1, r++);
        mainGrid.add(embHintLabel, 1, r++);

        GridPane.setHgrow(typeCombo, Priority.ALWAYS);
        GridPane.setHgrow(nameField, Priority.ALWAYS);
        GridPane.setHgrow(apiKeyRow, Priority.ALWAYS);
        GridPane.setHgrow(chatModelCombo, Priority.ALWAYS);
        GridPane.setHgrow(embModelCombo, Priority.ALWAYS);

        GridPane advGrid = new GridPane();
        advGrid.setHgap(10);
        advGrid.setVgap(8);
        advGrid.setPadding(new Insets(8));

        chatBaseUrlField.setPromptText("例如：https://api.deepseek.com/v1 或 http://localhost:11434/v1");
        embBaseUrlField.setPromptText("留空则默认与 Chat Base URL 相同");
        extraHeadersArea.setPromptText("可选额外请求头，每行一条 Key: Value");
        extraHeadersArea.setPrefRowCount(2);

        int ar = 0;
        addRow(advGrid, ar++, "Chat Base URL", chatBaseUrlField);
        addRow(advGrid, ar++, "Embedding URL", embBaseUrlField);
        addRow(advGrid, ar++, "超时秒数", timeoutField);
        addRow(advGrid, ar++, "额外请求头", extraHeadersArea);
        GridPane.setHgrow(chatBaseUrlField, Priority.ALWAYS);
        GridPane.setHgrow(embBaseUrlField, Priority.ALWAYS);
        GridPane.setHgrow(extraHeadersArea, Priority.ALWAYS);

        advancedPane.setText("高级设置（Base URL / 超时 / 请求头 — 常用服务已自动填好，自定义服务请展开修改）");
        advancedPane.setContent(advGrid);
        advancedPane.setExpanded(false);

        Button saveAndUseBtn = new Button("保存并设为当前聊天");
        saveAndUseBtn.getStyleClass().add("primary-button");
        saveAndUseBtn.setOnAction(e -> {
            if (saveProviderForm()) {
                try {
                    if (editingProvider.isChatEnabled()) {
                        ctx.getAiProviderService().setActiveChatProvider(editingProvider.getId());
                    }
                    if (editingProvider.isEmbeddingEnabled()
                            && ctx.getAiProviderService().getActiveEmbeddingProvider().isEmpty()) {
                        ctx.getAiProviderService().setActiveEmbeddingProvider(editingProvider.getId());
                    }
                    refreshAll();
                    notifyChanged();
                    testStatusLabel.setText("已保存并设为当前聊天服务：" + editingProvider.getName()
                            + " (" + editingProvider.getChatModel() + ")");
                } catch (Exception ex) {
                    UiDialogs.showError(getWindow(), "设为当前服务失败", ex.getMessage(), null);
                }
            }
        });

        Button saveBtn = new Button("仅保存");
        saveBtn.getStyleClass().add("secondary-button");
        saveBtn.setOnAction(e -> saveProviderForm());

        Button testChatBtn = new Button("测试聊天");
        testChatBtn.getStyleClass().add("secondary-button");
        testChatBtn.setOnAction(e -> runTest(true));

        Button testEmbBtn = new Button("测试向量");
        testEmbBtn.getStyleClass().add("secondary-button");
        testEmbBtn.setOnAction(e -> runTest(false));

        HBox actions = new HBox(8, saveAndUseBtn, saveBtn, testChatBtn, testEmbBtn);
        testStatusLabel.setWrapText(true);
        testStatusLabel.getStyleClass().add("muted-text");

        box.getChildren().addAll(formTitle, mainGrid, advancedPane, actions, testStatusLabel);
        ScrollPane scroll = new ScrollPane(box);
        scroll.setFitToWidth(true);
        return scroll;
    }

    private VBox buildDataManagementCard() {
        VBox card = new VBox(8);
        card.getStyleClass().add("card");

        Label title = new Label("本地数据存储与维护");
        title.getStyleClass().add("section-title");

        Label pathLbl = new Label("本地数据目录：" + ctx.getDataDir().toAbsolutePath());
        pathLbl.getStyleClass().add("muted-text");
        pathLbl.setMinWidth(0);
        pathLbl.setTooltip(new Tooltip(ctx.getDataDir().toAbsolutePath().toString()));
        HBox.setHgrow(pathLbl, Priority.ALWAYS);

        Button backupZipBtn = new Button("备份知识库 (ZIP)");
        backupZipBtn.getStyleClass().add("secondary-button");
        backupZipBtn.setMinWidth(Region.USE_PREF_SIZE);
        backupZipBtn.setTooltip(new Tooltip("打包知识手册、全部历史版本与非敏感设置（绝不包含任何密码/私钥口令/API Key）"));
        backupZipBtn.setOnAction(e -> exportKbZipBackup());

        Button restoreZipBtn = new Button("从备份恢复...");
        restoreZipBtn.getStyleClass().add("secondary-button");
        restoreZipBtn.setMinWidth(Region.USE_PREF_SIZE);
        restoreZipBtn.setTooltip(new Tooltip("先校验 ZIP 格式与 SHA-256 并预览影响范围，再确认恢复知识库"));
        restoreZipBtn.setOnAction(e -> restoreKbZipBackup());

        Button exportBtn = new Button("导出全部 Markdown");
        exportBtn.getStyleClass().add("secondary-button");
        exportBtn.setMinWidth(Region.USE_PREF_SIZE);
        exportBtn.setOnAction(e -> exportMarkdown());

        Button wipeBtn = new Button("删除全部本地数据");
        wipeBtn.getStyleClass().add("danger-button");
        wipeBtn.setMinWidth(Region.USE_PREF_SIZE);
        wipeBtn.setOnAction(e -> wipeAllData());

        HBox row = new HBox(8, pathLbl, backupZipBtn, restoreZipBtn, exportBtn, wipeBtn);
        row.setAlignment(Pos.CENTER_LEFT);

        // Remote overwrite backup retention policy (1-30 days, default 7)
        Label backupLbl = new Label("远程覆盖备份保留天数：");
        backupLbl.setMinWidth(Region.USE_PREF_SIZE);
        Spinner<Integer> retentionSpinner = new Spinner<>(
                com.opsassistant.infrastructure.sftp.RemoteTempBackupNaming.MIN_BACKUP_RETENTION_DAYS,
                com.opsassistant.infrastructure.sftp.RemoteTempBackupNaming.MAX_BACKUP_RETENTION_DAYS,
                Math.max(1, ctx.getFileUploadService().getBackupRetentionDays()));
        retentionSpinner.setEditable(true);
        retentionSpinner.setPrefWidth(76);
        retentionSpinner.setTooltip(new Tooltip("覆盖上传远程文件时，旧文件备份（.servermanage-backup-*.bak）的默认保留天数（1–30 天）"));
        retentionSpinner.valueProperty().addListener((obs, o, n) -> {
            if (n != null) {
                ctx.getFileUploadService().setBackupRetentionDays(n);
            }
        });

        Label backupHint = new Label("天（覆盖上传自动保留同目录备份，仅清理超出天数且由本应用创建的备份）");
        backupHint.getStyleClass().add("muted-text");
        backupHint.setMinWidth(0);
        HBox.setHgrow(backupHint, Priority.ALWAYS);

        cleanupBackupsBtn.getStyleClass().add("secondary-button");
        cleanupBackupsBtn.setMinWidth(Region.USE_PREF_SIZE);
        cleanupBackupsBtn.setOnAction(e -> cleanupExpiredRemoteBackupsNow());

        HBox backupRow = new HBox(8, backupLbl, retentionSpinner, backupHint, cleanupBackupsBtn);
        backupRow.setAlignment(Pos.CENTER_LEFT);

        CheckBox autoReconnectCheck = new CheckBox("断线时尝试短间隔自动重连（仅在已保存凭据且非认证/指纹异常时最多重试 2 次）");
        autoReconnectCheck.setSelected(ctx.getServerConnectionService().isAutoReconnectEnabled());
        autoReconnectCheck.setWrapText(true);
        autoReconnectCheck.selectedProperty().addListener((obs, o, n) ->
                ctx.getServerConnectionService().setAutoReconnectEnabled(Boolean.TRUE.equals(n)));

        // P2-2: SHA-256 verification switches
        CheckBox verifySha256Check = new CheckBox("上传后启用 SHA-256 完整性校验（默认仅做大小校验）");
        verifySha256Check.setSelected(ctx.getFileUploadService().isVerifySha256Enabled());
        verifySha256Check.setTooltip(new Tooltip(
                "开启后优先使用 SFTP check-file 扩展进行 SHA-256 校验；校验不一致时拒绝发布并保留原远程文件。"));

        CheckBox allowReadOnlyHashCmdCheck = new CheckBox("无 SFTP 校验扩展时，允许执行固定只读命令（sha256sum / shasum）");
        allowReadOnlyHashCmdCheck.setSelected(ctx.getFileUploadService().isAllowReadOnlyHashCommand());
        allowReadOnlyHashCmdCheck.setDisable(!verifySha256Check.isSelected());
        allowReadOnlyHashCmdCheck.setTooltip(new Tooltip(
                "由应用代码固定构造并对路径做单引号安全转义，绝不由 AI 生成；若未开启且服务端无 SFTP 扩展，则明确提示“仅完成大小校验”。"));

        verifySha256Check.selectedProperty().addListener((obs, o, n) -> {
            boolean enabled = Boolean.TRUE.equals(n);
            ctx.getFileUploadService().setVerifySha256Enabled(enabled);
            allowReadOnlyHashCmdCheck.setDisable(!enabled);
        });
        allowReadOnlyHashCmdCheck.selectedProperty().addListener((obs, o, n) ->
                ctx.getFileUploadService().setAllowReadOnlyHashCommand(Boolean.TRUE.equals(n)));

        HBox integrityRow = new HBox(14, verifySha256Check, allowReadOnlyHashCmdCheck);
        integrityRow.setAlignment(Pos.CENTER_LEFT);

        // P2-3 & P2-1: Upload history retention + default directory exclusions
        Label historyRetLbl = new Label("上传历史保留：");
        historyRetLbl.setMinWidth(Region.USE_PREF_SIZE);
        Spinner<Integer> historyRetentionSpinner = new Spinner<>(1, 365,
                ctx.getFileUploadService().getUploadHistoryRetentionDays());
        historyRetentionSpinner.setEditable(true);
        historyRetentionSpinner.setPrefWidth(72);
        historyRetentionSpinner.valueProperty().addListener((obs, o, n) -> {
            if (n != null) {
                ctx.getFileUploadService().setUploadHistoryRetentionDays(n);
            }
        });
        Label historyDaysLbl = new Label("天");
        historyDaysLbl.setMinWidth(Region.USE_PREF_SIZE);

        Button purgeHistoryBtn = new Button("清理过期历史");
        purgeHistoryBtn.getStyleClass().add("secondary-button");
        purgeHistoryBtn.setMinWidth(Region.USE_PREF_SIZE);
        purgeHistoryBtn.setOnAction(e -> {
            var res = ctx.getFileUploadService().purgeExpiredHistoryWithReport();
            String header = res.deletedCount() > 0
                    ? "已清理 " + res.deletedCount() + " 条过期普通上传历史"
                    : "没有可清理的过期普通上传历史";
            String detail = "当前保留策略：" + ctx.getFileUploadService().getUploadHistoryRetentionDays() + " 天"
                    + (res.protectedPendingCount() > 0
                    ? "\n受保护保留：" + res.protectedPendingCount() + " 条（仍关联未决发布恢复或远程残留 .part 临时文件，恢复/清理完成后才会进入过期计算）"
                    : "");
            UiDialogs.showInfo(getWindow(), "上传历史清理", header, detail);
        });

        Label dirExclLbl = new Label("目录默认排除：");
        dirExclLbl.setMinWidth(Region.USE_PREF_SIZE);
        TextField dirExclField = new TextField(
                com.opsassistant.infrastructure.sftp.DirectoryExclusionMatcher.formatRulesText(
                        ctx.getFileUploadService().getDefaultDirectoryExclusions()));
        dirExclField.setPromptText(".git, node_modules, __pycache__, *.log");
        HBox.setHgrow(dirExclField, Priority.ALWAYS);

        Button saveExclBtn = new Button("保存规则");
        saveExclBtn.getStyleClass().add("secondary-button");
        saveExclBtn.setMinWidth(Region.USE_PREF_SIZE);
        saveExclBtn.setOnAction(e -> {
            List<String> parsed = com.opsassistant.infrastructure.sftp.DirectoryExclusionMatcher
                    .parseRulesText(dirExclField.getText());
            ctx.getFileUploadService().setDefaultDirectoryExclusions(parsed);
            dirExclField.setText(com.opsassistant.infrastructure.sftp.DirectoryExclusionMatcher.formatRulesText(parsed));
            UiDialogs.showInfo(getWindow(), "目录排除规则已保存",
                    "已更新目录上传默认排除规则（共 " + parsed.size() + " 条）",
                    parsed.isEmpty() ? "当前无默认排除规则" : String.join("、", parsed));
        });

        HBox historyAndExclRow = new HBox(8,
                historyRetLbl, historyRetentionSpinner, historyDaysLbl, purgeHistoryBtn,
                dirExclLbl, dirExclField, saveExclBtn);
        historyAndExclRow.setAlignment(Pos.CENTER_LEFT);

        card.getChildren().addAll(title, row, backupRow, autoReconnectCheck, integrityRow, historyAndExclRow);
        return card;
    }

    private void syncRemoteBackupControls(ConnectionState state) {
        boolean operational = state != null && state.isOperational() && ctx.getServerConnectionService().isConnected();
        cleanupBackupsBtn.setDisable(!operational);
        if (operational) {
            cleanupBackupsBtn.setTooltip(new Tooltip("清理当前连接服务器目录中超出保留天数的本应用备份（未决恢复备份受保护跳过）"));
        } else {
            String stateName = state == null ? "未连接" : state.getDisplayName();
            cleanupBackupsBtn.setTooltip(new Tooltip(
                    "当前未连接服务器（" + stateName + "），远程备份清理已禁用，请先前往“服务器”页面建立连接"));
        }
    }

    private void cleanupExpiredRemoteBackupsNow() {
        if (!ctx.getServerConnectionService().isConnected()) {
            UiDialogs.showError(getWindow(), "未连接服务器", "请先连接服务器后再清理远程目录中的过期备份文件。", null);
            return;
        }
        String rawDir = ctx.getServerConnectionService().getCurrentRemoteDir();
        String remoteDir = (rawDir == null || rawDir.isBlank()) ? "/" : rawDir.trim();
        int days = ctx.getFileUploadService().getBackupRetentionDays();
        boolean confirmed = UiDialogs.showConfirm(getWindow(),
                "清理过期备份文件",
                "确认清理远程目录 " + remoteDir + " 中超过 " + days + " 天的应用备份？",
                "仅清理本应用创建的 .servermanage-backup-*.bak 文件，不会触碰任何业务文件。");
        if (!confirmed) return;

        ctx.getBackgroundExecutor().submit(() -> {
            try {
                List<String> removed = ctx.getFileUploadService().cleanupExpiredBackups(remoteDir, java.time.Instant.now());
                Platform.runLater(() -> UiDialogs.showInfo(getWindow(), "备份清理完成",
                        removed.isEmpty() ? "当前目录没有已过期的备份文件" : "已清理 " + removed.size() + " 个过期备份文件",
                        removed.isEmpty() ? "目录：" + remoteDir : String.join("\n", removed)));
            } catch (Exception ex) {
                Platform.runLater(() -> UiDialogs.showError(getWindow(), "清理过期备份失败", ex.getMessage(), ex.toString()));
            }
        });
    }

    private void addRow(GridPane grid, int row, String label, javafx.scene.Node node) {
        Label l = new Label(label);
        l.setMinWidth(105);
        grid.add(l, 0, row);
        grid.add(node, 1, row);
    }

    private void configureProviderCombo(ComboBox<AiProviderProfile> combo, String emptyText) {
        combo.setPrefWidth(215);
        FrostedComboPopup.install(combo);
        combo.setCellFactory(lv -> new ListCell<>() {
            @Override
            protected void updateItem(AiProviderProfile item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty ? null : (item == null ? emptyText : item.getName()));
            }
        });
        combo.setButtonCell(new ListCell<>() {
            @Override
            protected void updateItem(AiProviderProfile item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? emptyText : item.getName());
            }
        });
    }

    private boolean confirmLeaveCurrentEditor() {
        if (!editorSubPanel.isOpen() || !dirty) {
            return true;
        }
        String label = nameField.getText().isBlank() ? "AI 服务商配置" : nameField.getText().trim();
        UiDialogs.UnsavedDecision decision = UiDialogs.askUnsavedChanges(getWindow(), label);
        if (decision == UiDialogs.UnsavedDecision.CANCEL) {
            return false;
        }
        if (decision == UiDialogs.UnsavedDecision.SAVE_AND_CONTINUE) {
            return saveProviderForm();
        }
        clearDirty();
        return true;
    }

    private void restoreTableSelection(AiProviderProfile previous) {
        Platform.runLater(() -> {
            suppressTableSelection = true;
            try {
                if (previous != null && !isNewDraft) {
                    providerTable.getSelectionModel().select(previous);
                } else {
                    providerTable.getSelectionModel().clearSelection();
                }
            } finally {
                suppressTableSelection = false;
            }
        });
    }

    private void requestNewProvider() {
        if (!confirmLeaveCurrentEditor()) {
            return;
        }
        suppressTableSelection = true;
        try {
            providerTable.getSelectionModel().clearSelection();
        } finally {
            suppressTableSelection = false;
        }
        isNewDraft = true;
        AiProviderProfile preset = ctx.getAiProviderService().createPreset(AiProviderType.DEEPSEEK);
        editorSubPanel.openWithTransition(true, "新建 AI 服务", () -> {
            loadProviderForm(preset);
            testStatusLabel.setText("选择服务商并输入 API Key 后，点击“获取模型列表”即可直接下拉选择模型。");
            apiKeyField.requestFocus();
        });
    }

    private void requestCloseEditor() {
        if (!confirmLeaveCurrentEditor()) {
            return;
        }
        suppressTableSelection = true;
        try {
            providerTable.getSelectionModel().clearSelection();
            providerTable.refresh();
        } finally {
            suppressTableSelection = false;
        }
        editingProvider = null;
        isNewDraft = false;
        clearDirty();
        editorSubPanel.closeWithTransition(null);
    }

    public void refreshAll() {
        long seq = refreshSeq.incrementAndGet();
        ctx.getBackgroundExecutor().submit(() -> {
            List<AiProviderProfile> all = ctx.getAiProviderService().listProviders();
            String activeChatId = ctx.getAiProviderService().getActiveChatProviderId().orElse(null);
            String activeEmbId = ctx.getAiProviderService().getActiveEmbeddingProviderId().orElse(null);
            int topK = ctx.getAiProviderService().getRagTopK();

            Platform.runLater(() -> {
                if (refreshSeq.get() != seq) return;
                suppressTableSelection = true;
                try {
                    String currentEditingId = (!isNewDraft && editingProvider != null) ? editingProvider.getId() : null;
                    providerItems.setAll(all);
                    if (currentEditingId != null && editorSubPanel.isOpen()) {
                        for (AiProviderProfile p : all) {
                            if (currentEditingId.equals(p.getId())) {
                                providerTable.getSelectionModel().select(p);
                                break;
                            }
                        }
                    }
                    providerTable.refresh();
                } finally {
                    suppressTableSelection = false;
                }

                updatingActiveCombos = true;
                try {
                    List<AiProviderProfile> chatList = all.stream().filter(AiProviderProfile::isChatEnabled).toList();
                    activeChatCombo.setItems(FXCollections.observableArrayList(chatList));
                    activeChatCombo.setValue(chatList.stream().filter(p -> p.getId().equals(activeChatId)).findFirst().orElse(null));

                    ObservableList<AiProviderProfile> embList = FXCollections.observableArrayList();
                    embList.add(null);
                    all.stream().filter(AiProviderProfile::isEmbeddingEnabled).forEach(embList::add);
                    activeEmbCombo.setItems(embList);
                    activeEmbCombo.setValue(all.stream().filter(p -> p.getId().equals(activeEmbId)).findFirst().orElse(null));

                    topKSpinner.getValueFactory().setValue(topK);
                } finally {
                    updatingActiveCombos = false;
                }
            });
        });
    }

    private void applyPresetOnTypeSwitch(AiProviderType newType) {
        AiProviderProfile preset = ctx.getAiProviderService().createPreset(newType);
        loadingForm = true;
        try {
            if (isNewDraft || nameField.getText().isBlank() || isDefaultPresetName(nameField.getText())) {
                nameField.setText(preset.getName());
            }
            chatBaseUrlField.setText(preset.getChatBaseUrl());
            embBaseUrlField.setText(preset.getEmbeddingBaseUrl());
            chatEnabledCheck.setSelected(preset.isChatEnabled());
            embEnabledCheck.setSelected(preset.isEmbeddingEnabled());

            populateModelCombo(chatModelCombo, ctx.getAiProviderService().getRecommendedChatModels(newType), preset.getChatModel());
            populateModelCombo(embModelCombo, ctx.getAiProviderService().getRecommendedEmbeddingModels(newType), preset.getEmbeddingModel());
            chatModelCombo.setDisable(!preset.isChatEnabled());
            embModelCombo.setDisable(!preset.isEmbeddingEnabled());

            advancedPane.setExpanded(newType.requiresCustomEndpoint());
            updateEmbeddingHint(newType);
        } finally {
            loadingForm = false;
        }
    }

    private boolean isDefaultPresetName(String currentName) {
        if (defaultPresetNames == null) {
            Set<String> names = new HashSet<>();
            for (AiProviderType t : AiProviderType.values()) {
                names.add(ctx.getAiProviderService().createPreset(t).getName());
            }
            defaultPresetNames = names;
        }
        return defaultPresetNames.contains(currentName);
    }

    private void loadProviderForm(AiProviderProfile p) {
        loadingForm = true;
        try {
            editingProvider = p;
            AiProviderType type = p.getProviderType() == null ? AiProviderType.CUSTOM_OPENAI : p.getProviderType();
            typeCombo.setValue(type);
            nameField.setText(p.getName() == null ? "" : p.getName());
            apiKeyField.setText(ctx.getAiProviderService().getSessionApiKey(p.getId()).orElse(""));

            chatEnabledCheck.setSelected(p.isChatEnabled());
            populateModelCombo(chatModelCombo, ctx.getAiProviderService().getRecommendedChatModels(type), p.getChatModel());
            chatModelCombo.setDisable(!p.isChatEnabled());

            embEnabledCheck.setSelected(p.isEmbeddingEnabled());
            populateModelCombo(embModelCombo, ctx.getAiProviderService().getRecommendedEmbeddingModels(type), p.getEmbeddingModel());
            embModelCombo.setDisable(!p.isEmbeddingEnabled());

            chatBaseUrlField.setText(p.getChatBaseUrl() == null ? "" : p.getChatBaseUrl());
            embBaseUrlField.setText(p.getEmbeddingBaseUrl() == null ? "" : p.getEmbeddingBaseUrl());
            timeoutField.setText(String.valueOf(p.getTimeoutSeconds()));
            StringBuilder hdrs = new StringBuilder();
            p.getExtraHeaders().forEach((k, v) -> hdrs.append(k).append(": ").append(v).append('\n'));
            extraHeadersArea.setText(hdrs.toString().trim());

            advancedPane.setExpanded(type.requiresCustomEndpoint());
            updateEmbeddingHint(type);
            testStatusLabel.setText("");
            clearDirty();
        } finally {
            loadingForm = false;
        }
    }

    private void populateModelCombo(ComboBox<String> combo, List<String> candidates, String currentValue) {
        List<String> items = new ArrayList<>();
        if (currentValue != null && !currentValue.isBlank()) {
            items.add(currentValue.trim());
        }
        if (candidates != null) {
            for (String m : candidates) {
                if (m != null && !m.isBlank() && !items.contains(m.trim())) {
                    items.add(m.trim());
                }
            }
        }
        combo.setItems(FXCollections.observableArrayList(items));
        String value = currentValue == null ? "" : currentValue.trim();
        combo.setValue(value);
        if (combo.getEditor() != null) {
            combo.getEditor().setText(value);
        }
    }

    private String readComboText(ComboBox<String> combo) {
        String editorText = combo.getEditor() != null ? combo.getEditor().getText() : null;
        if (editorText != null && !editorText.isBlank()) {
            return editorText.trim();
        }
        String val = combo.getValue();
        return val == null ? "" : val.trim();
    }

    private void updateEmbeddingHint(AiProviderType type) {
        String baseUrl = chatBaseUrlField.getText().trim();
        if (type == AiProviderType.DEEPSEEK) {
            embHintLabel.setText("默认地址：" + baseUrl + "。DeepSeek 暂不提供向量模型，向量检索可在顶部选其他支持向量的服务或使用关键词检索。");
        } else if (type.requiresCustomEndpoint()) {
            embHintLabel.setText("提示：请在下方展开的“高级设置”中确认自定义 Base URL，再点“获取模型列表”。");
        } else {
            embHintLabel.setText("默认地址：" + baseUrl + "。输入 API Key 后点击“获取模型列表”自动拉取可用模型，保存后本地加密持久化。");
        }
    }

    private AiProviderProfile collectForm() {
        if (editingProvider == null) {
            editingProvider = new AiProviderProfile();
        }
        editingProvider.setName(nameField.getText().trim());
        editingProvider.setProviderType(typeCombo.getValue() == null ? AiProviderType.CUSTOM_OPENAI : typeCombo.getValue());
        editingProvider.setChatEnabled(chatEnabledCheck.isSelected());
        editingProvider.setChatBaseUrl(chatBaseUrlField.getText().trim());
        editingProvider.setChatModel(readComboText(chatModelCombo));
        editingProvider.setEmbeddingEnabled(embEnabledCheck.isSelected());
        editingProvider.setEmbeddingBaseUrl(embBaseUrlField.getText().trim());
        editingProvider.setEmbeddingModel(readComboText(embModelCombo));
        try {
            editingProvider.setTimeoutSeconds(Integer.parseInt(timeoutField.getText().trim()));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("超时时间必须为数字。");
        }
        Map<String, String> headers = new LinkedHashMap<>();
        for (String line : extraHeadersArea.getText().split("\\R")) {
            int idx = line.indexOf(':');
            if (idx > 0) {
                String k = line.substring(0, idx).trim();
                String v = line.substring(idx + 1).trim();
                if (!k.isEmpty()) headers.put(k, v);
            }
        }
        editingProvider.setExtraHeaders(headers);
        return editingProvider;
    }

    private void runFetchModels() {
        AiProviderProfile probe;
        try {
            probe = collectForm();
        } catch (Exception e) {
            UiDialogs.showError(getWindow(), "配置参数有误", e.getMessage(), null);
            return;
        }
        String key = apiKeyField.getText();
        fetchModelsBtn.setDisable(true);
        testStatusLabel.setText("正在从 " + probe.getChatBaseUrl() + " 拉取可用模型列表...");

        ctx.getBackgroundExecutor().submit(() -> {
            AiProviderService.ModelListResult res = ctx.getAiProviderService().fetchModels(probe, key);
            Platform.runLater(() -> {
                fetchModelsBtn.setDisable(false);
                if (res.success()) {
                    String currentChat = readComboText(chatModelCombo);
                    String chosenChat = (!currentChat.isBlank() && res.chatModels().contains(currentChat))
                            ? currentChat
                            : (res.chatModels().isEmpty() ? currentChat : res.chatModels().get(0));
                    populateModelCombo(chatModelCombo, res.chatModels(), chosenChat);

                    if (!res.embeddingModels().isEmpty()) {
                        String currentEmb = readComboText(embModelCombo);
                        String chosenEmb = (!currentEmb.isBlank() && res.embeddingModels().contains(currentEmb))
                                ? currentEmb
                                : res.embeddingModels().get(0);
                        populateModelCombo(embModelCombo, res.embeddingModels(), chosenEmb);
                    } else if (probe.getProviderType() == AiProviderType.DEEPSEEK) {
                        embEnabledCheck.setSelected(false);
                    }

                    markDirty();
                    testStatusLabel.setText("✓ " + res.userMessage() + "，请在下方下拉选择模型后点击保存。");
                    if (!res.chatModels().isEmpty() && chatEnabledCheck.isSelected()) {
                        chatModelCombo.show();
                    }
                } else {
                    testStatusLabel.setText("✗ [" + res.errorType().getDisplayName() + "] " + res.userMessage());
                    UiDialogs.showError(getWindow(), "获取模型列表失败",
                            "[" + res.errorType().getDisplayName() + "] " + res.userMessage(),
                            res.technicalDetail());
                }
            });
        });
    }

    private boolean saveProviderForm() {
        try {
            AiProviderProfile p = collectForm();
            ctx.getAiProviderService().saveProvider(p, apiKeyField.getText());
            isNewDraft = false;
            clearDirty();
            editorSubPanel.updateHeader(false, p.getName());
            refreshAll();
            notifyChanged();
            testStatusLabel.setText("配置已保存到本地（API Key 已加密存储，下次打开自动加载）。");
            return true;
        } catch (Exception e) {
            UiDialogs.showError(getWindow(), "保存配置失败", e.getMessage(), null);
            return false;
        }
    }

    private void deleteSelectedProvider() {
        AiProviderProfile sel = providerTable.getSelectionModel().getSelectedItem();
        if (sel == null) return;
        if (UiDialogs.showConfirm(getWindow(), "删除 AI 服务商",
                "确定要删除服务商配置 [" + sel.getName() + "] 吗？", "")) {
            ctx.getAiProviderService().deleteProvider(sel.getId());
            if (editingProvider != null && editingProvider.getId().equals(sel.getId())) {
                editingProvider = null;
                isNewDraft = false;
                clearDirty();
                editorSubPanel.closeWithTransition(null);
            }
            refreshAll();
            notifyChanged();
        }
    }

    private void runTest(boolean isChat) {
        if (!saveProviderForm()) return;
        AiProviderProfile p = editingProvider;
        String key = apiKeyField.getText();
        testStatusLabel.setText(isChat ? "正在测试聊天能力..." : "正在测试向量能力...");

        ctx.getBackgroundExecutor().submit(() -> {
            AiTestResult result = isChat
                    ? ctx.getAiProviderService().testChat(p, key)
                    : ctx.getAiProviderService().testEmbedding(p, key);
            Platform.runLater(() -> {
                testStatusLabel.setText((result.success() ? "✓ " : "✗ [" + result.errorType().getDisplayName() + "] ")
                        + result.userMessage());
                if (result.success()) {
                    UiDialogs.showInfo(getWindow(), "能力测试通过", result.userMessage(),
                            result.technicalDetail() == null ? "" : result.technicalDetail());
                } else {
                    UiDialogs.showError(getWindow(), "能力测试失败",
                            "[" + result.errorType().getDisplayName() + "] " + result.userMessage(),
                            result.technicalDetail());
                }
            });
        });
    }

    private void runRebuildIndex() {
        testStatusLabel.setText("正在重建全部知识库向量索引...");
        ctx.getBackgroundExecutor().submit(() -> {
            KnowledgeService.RebuildResult res = ctx.getKnowledgeService().rebuildAllIndexes();
            Platform.runLater(() -> {
                testStatusLabel.setText(res.message());
                notifyChanged();
                if (res.success()) {
                    UiDialogs.showInfo(getWindow(), "索引重建完成", res.message(), "");
                } else {
                    UiDialogs.showError(getWindow(), "索引重建失败", res.message(), null);
                }
            });
        });
    }

    private void exportKbZipBackup() {
        FileChooser chooser = new FileChooser();
        chooser.setTitle("保存完整知识库备份 (ZIP)");
        chooser.setInitialFileName("servermanage-kb-backup-"
                + DateTimeFormatter.ofPattern("yyyyMMdd-HHmm").withZone(ZoneId.systemDefault()).format(Instant.now()) + ".zip");
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("知识库备份压缩包 (*.zip)", "*.zip"));
        File file = chooser.showSaveDialog(getWindow());
        if (file == null) return;

        ctx.getBackgroundExecutor().submit(() -> {
            try {
                KnowledgeBackupService.BackupManifest m = ctx.getKnowledgeBackupService().exportBackup(file.toPath());
                Platform.runLater(() -> UiDialogs.showInfo(getWindow(), "知识库备份完成",
                        "已生成完整知识库 ZIP 备份",
                        "文件：" + file.getAbsolutePath()
                                + "\n手册数：" + m.entryCount()
                                + " · 历史版本数：" + m.revisionCount()
                                + " · 非敏感设置数：" + m.settingCount()
                                + "\n安全承诺：备份中绝不包含服务器密码、私钥口令、API Key 或本地密钥库。"));
            } catch (Exception e) {
                Platform.runLater(() -> UiDialogs.showError(getWindow(), "知识库备份失败", e.getMessage(), e.toString()));
            }
        });
    }

    private void restoreKbZipBackup() {
        FileChooser chooser = new FileChooser();
        chooser.setTitle("选择要恢复的知识库备份 (ZIP)");
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("知识库备份压缩包 (*.zip)", "*.zip"));
        File file = chooser.showOpenDialog(getWindow());
        if (file == null) return;

        DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());
        ctx.getBackgroundExecutor().submit(() -> {
            try {
                KnowledgeBackupPreview preview = ctx.getKnowledgeBackupService().inspectBackup(file.toPath());
                Platform.runLater(() -> {
                    String overlap = preview.overlappingEntryTitles().isEmpty()
                            ? "无"
                            : String.join("、", preview.overlappingEntryTitles().subList(0, Math.min(8, preview.overlappingEntryTitles().size())))
                              + (preview.overlappingEntryTitles().size() > 8 ? " 等共 " + preview.overlappingEntryTitles().size() + " 篇" : "");
                    boolean ok = UiDialogs.showConfirm(getWindow(),
                            "确认从备份恢复知识库",
                            "备份完整性校验通过（格式 v" + preview.formatVersion() + "，SHA-256 匹配）。确认恢复？",
                            "备份时间：" + (preview.createdAt() == null ? "-" : fmt.format(preview.createdAt()))
                                    + "\n备份包含：" + preview.backupEntryCount() + " 篇手册、" + preview.backupRevisionCount()
                                    + " 条历史版本、" + preview.backupSettingCount() + " 项非敏感配置"
                                    + "\n本机将被覆盖：" + preview.currentLocalEntryCount() + " 篇手册、" + preview.currentLocalRevisionCount() + " 条历史版本"
                                    + "\n重叠手册标题：" + overlap
                                    + "\n\n不会影响服务器配置、保存的密码/API Key 及上传记录。");
                    if (!ok) return;
                    ctx.getBackgroundExecutor().submit(() -> {
                        try {
                            KnowledgeBackupService.RestoreResult res = ctx.getKnowledgeBackupService().restoreBackup(file.toPath());
                            Platform.runLater(() -> {
                                notifyChanged();
                                UiDialogs.showInfo(getWindow(), "恢复完成",
                                        "已恢复 " + res.restoredEntries() + " 篇手册、" + res.restoredRevisions() + " 条历史版本",
                                        "如已开启向量检索，请点击“重建向量索引”以恢复向量检索能力。");
                            });
                        } catch (Exception e) {
                            Platform.runLater(() -> UiDialogs.showError(getWindow(), "恢复失败", e.getMessage(), e.toString()));
                        }
                    });
                });
            } catch (Exception e) {
                Platform.runLater(() -> UiDialogs.showError(getWindow(), "备份校验失败", e.getMessage(), e.toString()));
            }
        });
    }

    private void exportMarkdown() {
        DirectoryChooser chooser = new DirectoryChooser();
        chooser.setTitle("选择 Markdown 导出目录");
        File dir = chooser.showDialog(getWindow());
        if (dir == null) return;
        try {
            int count = ctx.getKnowledgeService().exportAllToMarkdown(dir.toPath());
            UiDialogs.showInfo(getWindow(), "导出完成", "成功导出 " + count + " 篇升级手册", dir.getAbsolutePath());
        } catch (Exception e) {
            UiDialogs.showError(getWindow(), "导出失败", e.getMessage(), e.toString());
        }
    }

    private void wipeAllData() {
        boolean ok = UiDialogs.showConfirm(getWindow(),
                "删除全部本地数据",
                "此操作将永久删除所有本地服务器配置、AI 配置、升级手册与向量索引！",
                "影响范围：仅清理本地应用数据目录中的数据库与本地加密密钥库，不会影响远程服务器上的任何文件。\n确定要继续吗？");
        if (!ok) return;
        ctx.wipeAllLocalData();
        editingProvider = null;
        isNewDraft = false;
        clearDirty();
        editorSubPanel.closeWithTransition(null);
        refreshAll();
        notifyChanged();
        UiDialogs.showInfo(getWindow(), "数据已清空", "全部本地数据已删除并恢复默认预设。", "");
    }

    private void notifyChanged() {
        if (onSettingsChanged != null) {
            onSettingsChanged.run();
        }
    }

    private Window getWindow() {
        return getScene() == null ? null : getScene().getWindow();
    }
}
