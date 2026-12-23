package com.opsassistant.ui.view;

import com.opsassistant.app.AppContext;
import com.opsassistant.application.KnowledgeService;
import com.opsassistant.domain.ai.CitationValidationResult;
import com.opsassistant.domain.knowledge.KnowledgeEntry;
import com.opsassistant.domain.knowledge.KnowledgeSource;
import com.opsassistant.domain.knowledge.KnowledgeStatus;
import com.opsassistant.domain.knowledge.UpgradeTemplate;
import com.opsassistant.infrastructure.document.DocumentParser;
import com.opsassistant.infrastructure.document.ParsedDocument;
import com.opsassistant.infrastructure.persistence.AppSettingRepository;
import com.opsassistant.infrastructure.rag.CitationValidator;
import com.opsassistant.ui.component.EditorSubPanel;
import com.opsassistant.ui.component.FrostedComboPopup;
import com.opsassistant.ui.component.MarkdownView;
import com.opsassistant.ui.component.UiDialogs;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.SplitPane;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.Tooltip;
import javafx.scene.input.Dragboard;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyCodeCombination;
import javafx.scene.input.KeyCombination;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.TransferMode;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import javafx.stage.Window;
import javafx.util.Duration;

import java.io.File;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

public class KnowledgeBaseView extends VBox {
    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    private static final double DEFAULT_SPLIT_DIVIDER = 0.38;
    private static final double MIN_SPLIT_DIVIDER = 0.24;
    private static final double MAX_SPLIT_DIVIDER = 0.62;

    private final AppContext ctx;
    private final ObservableList<KnowledgeEntry> entryItems = FXCollections.observableArrayList();
    private final ListView<KnowledgeEntry> entryListView = new ListView<>(entryItems);
    private final SplitPane splitPane = new SplitPane();
    private VBox listPane;
    private double savedDividerPos = DEFAULT_SPLIT_DIVIDER;
    private boolean applyingDivider = false;
    private final PauseTransition dividerSaveDebounce = new PauseTransition(Duration.millis(260));

    private final HBox rebuildBanner = new HBox(10);
    private final TextField keywordField = new TextField();
    private final TextField appFilterField = new TextField();
    private final TextField serverFilterField = new TextField();
    private final ComboBox<KnowledgeStatus> statusFilterCombo = new ComboBox<>();

    private EditorSubPanel editorSubPanel;
    private KnowledgeEntry editingEntry;
    private boolean isNewDraft = false;
    private boolean forceDraftOnlyOnSave = false;
    private int pendingAiCitationCount = -1;
    private boolean loadingForm = false;
    private boolean dirty = false;
    private boolean suppressListSelection = false;

    private final TextField titleField = new TextField();
    private final TextField appNameField = new TextField();
    private final TextField serverTagsField = new TextField();
    private final TextField versionField = new TextField();
    private final ComboBox<KnowledgeStatus> statusCombo = new ComboBox<>(FXCollections.observableArrayList(KnowledgeStatus.values()));
    private final Label sourceLabel = new Label();
    private final TextField notesField = new TextField();
    private final TextArea contentArea = new TextArea();
    private final MarkdownView previewView = new MarkdownView();
    private final ScrollPane previewScroll = new ScrollPane(previewView);
    private final ToggleButton previewToggle = new ToggleButton("预览 Markdown");
    private final Label statusLabel = new Label();

    private final AtomicLong refreshSeq = new AtomicLong(0);

    public KnowledgeBaseView(AppContext ctx) {
        this.ctx = ctx;

        setSpacing(10);
        setPadding(new Insets(16));

        Label pageTitle = new Label("个人升级知识库");
        pageTitle.getStyleClass().add("page-title");

        buildRebuildBanner();
        HBox searchBar = buildSearchBar();

        this.savedDividerPos = loadSavedDividerPosition();
        this.dividerSaveDebounce.setOnFinished(e -> persistDividerPosition(savedDividerPos));

        VBox editorBody = buildEditorBody();
        this.editorSubPanel = new EditorSubPanel(
                "未打开任何升级手册",
                "从左侧列表选择一篇手册查看或编辑，或点击“+ 新建升级手册” / “上传文件解析导入”创建新手册。",
                "+ 新建升级手册",
                editorBody,
                this::requestNewBlankEntry,
                this::requestCloseEditor
        );
        this.editorSubPanel.setMinWidth(460);

        this.listPane = buildListPane();
        this.listPane.setMinWidth(290);
        VBox.setVgrow(splitPane, Priority.ALWAYS);
        // P1-2: When no manual is selected, list spans full width without wasting half the viewport
        splitPane.getItems().setAll(listPane);

        statusLabel.getStyleClass().add("muted-text");

        getChildren().addAll(pageTitle, rebuildBanner, searchBar, splitPane, statusLabel);
        installFileDropImport();
        installDirtyTracking();
        installKeyboardShortcuts();

        refreshEntries();
    }

    private double loadSavedDividerPosition() {
        try {
            return ctx.getAppSettingRepository().get(AppSettingRepository.KEY_KB_SPLIT_DIVIDER)
                    .map(Double::parseDouble)
                    .map(v -> Math.max(MIN_SPLIT_DIVIDER, Math.min(MAX_SPLIT_DIVIDER, v)))
                    .orElse(DEFAULT_SPLIT_DIVIDER);
        } catch (Exception e) {
            return DEFAULT_SPLIT_DIVIDER;
        }
    }

    private void persistDividerPosition(double pos) {
        double clamped = Math.max(MIN_SPLIT_DIVIDER, Math.min(MAX_SPLIT_DIVIDER, pos));
        ctx.getBackgroundExecutor().submit(() ->
                ctx.getAppSettingRepository().set(AppSettingRepository.KEY_KB_SPLIT_DIVIDER, String.format(java.util.Locale.ROOT, "%.4f", clamped)));
    }

    private void showEditorPane() {
        if (!splitPane.getItems().contains(editorSubPanel)) {
            splitPane.getItems().setAll(listPane, editorSubPanel);
            applyingDivider = true;
            Platform.runLater(() -> {
                try {
                    if (splitPane.getDividers().size() == 1) {
                        var divider = splitPane.getDividers().get(0);
                        divider.setPosition(savedDividerPos);
                        divider.positionProperty().addListener((obs, o, n) -> {
                            if (!applyingDivider && splitPane.getItems().size() == 2 && n != null) {
                                savedDividerPos = Math.max(MIN_SPLIT_DIVIDER, Math.min(MAX_SPLIT_DIVIDER, n.doubleValue()));
                                dividerSaveDebounce.playFromStart();
                            }
                        });
                    }
                } finally {
                    applyingDivider = false;
                }
            });
        }
    }

    private void hideEditorPane() {
        if (splitPane.getItems().contains(editorSubPanel)) {
            splitPane.getItems().setAll(listPane);
        }
    }

    private void installKeyboardShortcuts() {
        KeyCombination saveShortcut = new KeyCodeCombination(KeyCode.S, KeyCombination.CONTROL_DOWN);
        KeyCombination newShortcut = new KeyCodeCombination(KeyCode.N, KeyCombination.CONTROL_DOWN);
        addEventFilter(KeyEvent.KEY_PRESSED, event -> {
            if (saveShortcut.match(event)) {
                if (editorSubPanel.isOpen()) {
                    saveCurrentEntry(null);
                    event.consume();
                }
            } else if (newShortcut.match(event)) {
                requestNewBlankEntry();
                event.consume();
            } else if (event.getCode() == KeyCode.ESCAPE && editorSubPanel.isOpen()) {
                requestCloseEditor();
                event.consume();
            }
        });
    }

    private void installDirtyTracking() {
        Runnable mark = this::markDirty;
        titleField.textProperty().addListener((o, ov, nv) -> mark.run());
        appNameField.textProperty().addListener((o, ov, nv) -> mark.run());
        serverTagsField.textProperty().addListener((o, ov, nv) -> mark.run());
        versionField.textProperty().addListener((o, ov, nv) -> mark.run());
        statusCombo.valueProperty().addListener((o, ov, nv) -> mark.run());
        notesField.textProperty().addListener((o, ov, nv) -> mark.run());
        contentArea.textProperty().addListener((o, ov, nv) -> mark.run());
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

    private void buildRebuildBanner() {
        rebuildBanner.getStyleClass().add("banner-warning");
        rebuildBanner.setAlignment(Pos.CENTER_LEFT);
        Label msg = new Label("检测到当前向量模型与本地已存索引不一致（或部分手册未向量化），为防止混用不同模型向量，请重建索引。");
        msg.setWrapText(true);
        Button rebuildBtn = new Button("立即重建向量索引");
        rebuildBtn.getStyleClass().add("primary-button");
        rebuildBtn.setOnAction(e -> runRebuildIndex());
        rebuildBanner.getChildren().addAll(msg, rebuildBtn);
        rebuildBanner.setManaged(false);
        rebuildBanner.setVisible(false);
    }

    private HBox buildSearchBar() {
        HBox bar = new HBox(8);
        bar.setAlignment(Pos.CENTER_LEFT);

        keywordField.setPromptText("关键词（标题/正文）");
        appFilterField.setPromptText("应用名");
        serverFilterField.setPromptText("服务器标签");
        HBox.setHgrow(keywordField, Priority.ALWAYS);

        statusFilterCombo.getItems().add(null);
        statusFilterCombo.getItems().addAll(KnowledgeStatus.values());
        statusFilterCombo.setPromptText("全部状态");
        FrostedComboPopup.install(statusFilterCombo);
        statusFilterCombo.setCellFactory(cb -> new ListCell<>() {
            @Override
            protected void updateItem(KnowledgeStatus item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty ? null : (item == null ? "全部状态" : item.getDisplayName()));
            }
        });
        statusFilterCombo.setButtonCell(new ListCell<>() {
            @Override
            protected void updateItem(KnowledgeStatus item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? "全部状态" : item.getDisplayName());
            }
        });

        Button searchBtn = new Button("筛选");
        searchBtn.getStyleClass().add("secondary-button");
        searchBtn.setOnAction(e -> refreshEntries());

        Button importBtn = new Button("上传文件解析导入");
        importBtn.getStyleClass().add("secondary-button");
        importBtn.setOnAction(e -> chooseAndImportFiles());

        Button newBtn = new Button("+ 新建升级手册");
        newBtn.getStyleClass().add("primary-button");
        newBtn.setOnAction(e -> requestNewBlankEntry());

        bar.getChildren().addAll(keywordField, appFilterField, serverFilterField, statusFilterCombo, searchBtn, importBtn, newBtn);
        return bar;
    }

    private VBox buildListPane() {
        VBox box = new VBox(8);
        box.setPadding(new Insets(10));
        box.getStyleClass().add("card");
        box.setMinWidth(320);

        entryListView.getStyleClass().add("kb-card-list");
        entryListView.setPlaceholder(new Label("暂无升级手册，点击“+ 新建升级手册”或拖拽文档导入（支持键盘 ↑/↓ 选择、Enter 打开、Ctrl+S 保存、Esc 关闭）"));
        entryListView.setCellFactory(lv -> new ListCell<>() {
            private final VBox card = new VBox(5);
            private final HBox row1 = new HBox(8);
            private final Label titleLbl = new Label();
            private final Label statusBadge = new Label();
            private final HBox row2 = new HBox(10);
            private final Label metaLbl = new Label();
            private final Region spacer = new Region();
            private final Label timeLbl = new Label();
            private final Tooltip fullInfoTip = new Tooltip();

            {
                card.setPadding(new Insets(4, 6, 4, 6));
                card.maxWidthProperty().bind(lv.widthProperty().subtract(30));

                row1.setAlignment(Pos.CENTER_LEFT);
                titleLbl.getStyleClass().add("kb-card-title");
                titleLbl.setMinWidth(0);
                titleLbl.setMaxWidth(Double.MAX_VALUE);
                HBox.setHgrow(titleLbl, Priority.ALWAYS);

                statusBadge.getStyleClass().add("badge");
                statusBadge.setMinWidth(Region.USE_PREF_SIZE);
                row1.getChildren().addAll(titleLbl, statusBadge);

                row2.setAlignment(Pos.CENTER_LEFT);
                metaLbl.getStyleClass().add("kb-card-meta");
                metaLbl.setMinWidth(0);
                metaLbl.setMaxWidth(Double.MAX_VALUE);
                HBox.setHgrow(metaLbl, Priority.ALWAYS);

                HBox.setHgrow(spacer, Priority.SOMETIMES);
                timeLbl.getStyleClass().add("kb-card-meta");
                timeLbl.setMinWidth(Region.USE_PREF_SIZE);
                row2.getChildren().addAll(metaLbl, spacer, timeLbl);

                card.getChildren().addAll(row1, row2);
            }

            @Override
            protected void updateItem(KnowledgeEntry item, boolean empty) {
                super.updateItem(item, empty);
                if (empty || item == null) {
                    setGraphic(null);
                    setText(null);
                    setTooltip(null);
                    return;
                }
                String title = item.getTitle() == null ? "未命名手册" : item.getTitle();
                String app = (item.getAppName() == null || item.getAppName().isBlank()) ? "未分类" : item.getAppName();
                String ver = (item.getApplicableVersion() == null || item.getApplicableVersion().isBlank())
                        ? "" : " · v" + item.getApplicableVersion();
                String tags = (item.getServerTags() == null || item.getServerTags().isEmpty())
                        ? "" : " · 标签: " + String.join(", ", item.getServerTags());
                String timeText = item.getUpdatedAt() == null ? "-" : TIME_FMT.format(item.getUpdatedAt());

                titleLbl.setText(title);
                statusBadge.setText(item.getStatus().getDisplayName());
                statusBadge.getStyleClass().removeAll("badge-connected", "badge-warning", "badge-error", "badge-disconnected");
                statusBadge.getStyleClass().add(switch (item.getStatus()) {
                    case VERIFIED -> "badge-connected";
                    case DRAFT -> "badge-warning";
                    case OUTDATED -> "badge-error";
                    case ARCHIVED -> "badge-disconnected";
                });
                metaLbl.setText("应用：" + app + ver + tags);
                timeLbl.setText("更新：" + timeText);

                fullInfoTip.setText(title + "\n应用：" + app + ver + tags + "\n状态：" + item.getStatus().getDisplayName() + "\n更新：" + timeText);
                setTooltip(fullInfoTip);
                setGraphic(card);
            }
        });

        entryListView.getSelectionModel().selectedItemProperty().addListener((obs, oldSel, newSel) -> {
            if (suppressListSelection || newSel == null) return;
            openSelectedManual(newSel, oldSel, false);
        });

        // Keyboard navigation: Enter/Space opens and moves focus into editor
        entryListView.setOnKeyPressed(event -> {
            if (event.getCode() == KeyCode.ENTER || event.getCode() == KeyCode.SPACE) {
                KnowledgeEntry sel = entryListView.getSelectionModel().getSelectedItem();
                if (sel != null) {
                    openSelectedManual(sel, sel, true);
                    event.consume();
                }
            }
        });
        VBox.setVgrow(entryListView, Priority.ALWAYS);

        Button archiveBtn = new Button("归档选中");
        archiveBtn.getStyleClass().add("secondary-button");
        archiveBtn.setMinWidth(Region.USE_PREF_SIZE);
        archiveBtn.setOnAction(e -> archiveSelected());

        Button deleteBtn = new Button("删除选中");
        deleteBtn.getStyleClass().add("danger-button");
        deleteBtn.setMinWidth(Region.USE_PREF_SIZE);
        deleteBtn.setOnAction(e -> deleteSelected());

        Region bottomSpacer = new Region();
        HBox.setHgrow(bottomSpacer, Priority.ALWAYS);

        String fullShortcutText = "快捷键：↑/↓ 选择 · Enter 打开 · Ctrl+N 新建 · Ctrl+S 保存 · Esc 关闭";
        Label shortcutHint = new Label(fullShortcutText);
        shortcutHint.getStyleClass().add("muted-text");
        shortcutHint.setMinWidth(0);

        Label shortcutCompactBadge = new Label("⌨ 快捷键");
        shortcutCompactBadge.getStyleClass().add("muted-text");
        shortcutCompactBadge.setMinWidth(Region.USE_PREF_SIZE);
        shortcutCompactBadge.setTooltip(new Tooltip(fullShortcutText));

        // R2-REQ-007: Never crush destructive buttons into "…"; collapse long hint to tooltip badge when narrow
        var wideEnough = box.widthProperty().greaterThan(540);
        shortcutHint.visibleProperty().bind(wideEnough);
        shortcutHint.managedProperty().bind(wideEnough);
        shortcutCompactBadge.visibleProperty().bind(wideEnough.not());
        shortcutCompactBadge.managedProperty().bind(wideEnough.not());

        HBox bottomBar = new HBox(8, archiveBtn, deleteBtn, bottomSpacer, shortcutHint, shortcutCompactBadge);
        bottomBar.setAlignment(Pos.CENTER_LEFT);
        box.getChildren().addAll(entryListView, bottomBar);
        return box;
    }

    private void openSelectedManual(KnowledgeEntry target, KnowledgeEntry fallbackSelection, boolean focusEditor) {
        if (editorSubPanel.isOpen() && !isNewDraft && editingEntry != null
                && editingEntry.getId().equals(target.getId())) {
            if (focusEditor) {
                titleField.requestFocus();
            }
            return;
        }
        guardUnsavedThen(
                () -> {
                    isNewDraft = false;
                    forceDraftOnlyOnSave = false;
                    pendingAiCitationCount = -1;
                    showEditorPane();
                    editorSubPanel.openWithTransition(false, target.getTitle(), () -> {
                        loadIntoEditor(target);
                        if (focusEditor) {
                            titleField.requestFocus();
                        }
                    });
                },
                () -> restoreListSelection(fallbackSelection)
        );
    }

    private VBox buildEditorBody() {
        VBox box = new VBox(10);
        box.setPadding(new Insets(4, 2, 2, 2));

        GridPane grid = new GridPane();
        grid.setHgap(8);
        grid.setVgap(8);

        titleField.setPromptText("例如：订单服务 2.4.0 生产升级手册");
        appNameField.setPromptText("例如：order-service");
        serverTagsField.setPromptText("多个服务器标签用逗号分隔，例如：prod-01, prod-02");
        versionField.setPromptText("例如：2.4.0（可留空）");
        notesField.setPromptText("可选备注");

        statusCombo.setCellFactory(cb -> new ListCell<>() {
            @Override
            protected void updateItem(KnowledgeStatus item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? null : item.getDisplayName());
            }
        });
        statusCombo.setButtonCell(new ListCell<>() {
            @Override
            protected void updateItem(KnowledgeStatus item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? null : item.getDisplayName());
            }
        });

        grid.add(new Label("标题 *"), 0, 0);
        grid.add(titleField, 1, 0);
        grid.add(new Label("应用名 *"), 2, 0);
        grid.add(appNameField, 3, 0);

        grid.add(new Label("服务器标签"), 0, 1);
        grid.add(serverTagsField, 1, 1);
        grid.add(new Label("适用版本"), 2, 1);
        grid.add(versionField, 3, 1);

        grid.add(new Label("状态"), 0, 2);
        FrostedComboPopup.install(statusCombo);
        grid.add(statusCombo, 1, 2);
        grid.add(new Label("来源"), 2, 2);
        grid.add(sourceLabel, 3, 2);

        grid.add(new Label("备注"), 0, 3);
        grid.add(notesField, 1, 3, 3, 1);

        GridPane.setHgrow(titleField, Priority.ALWAYS);
        GridPane.setHgrow(appNameField, Priority.ALWAYS);
        GridPane.setHgrow(serverTagsField, Priority.ALWAYS);
        GridPane.setHgrow(versionField, Priority.ALWAYS);

        Button templateBtn = new Button("插入标准模板");
        templateBtn.getStyleClass().add("secondary-button");
        templateBtn.setOnAction(e -> {
            if (contentArea.getText().isBlank() || UiDialogs.showConfirm(getWindow(),
                    "插入模板", "当前正文非空，确定要替换为标准升级手册模板吗？", "")) {
                contentArea.setText(UpgradeTemplate.blankTemplate());
            }
        });

        previewScroll.setFitToWidth(true);
        previewScroll.setVisible(false);
        previewToggle.getStyleClass().add("secondary-button");
        previewToggle.selectedProperty().addListener((obs, o, isPreview) -> {
            if (isPreview) {
                previewView.setMarkdown(contentArea.getText());
            }
            contentArea.setVisible(!isPreview);
            previewScroll.setVisible(isPreview);
        });

        Button saveBtn = new Button("保存并更新索引");
        saveBtn.getStyleClass().add("primary-button");
        saveBtn.setOnAction(e -> saveCurrentEntry(null));

        HBox editorToolbar = new HBox(8, new Label("正文 Markdown："), templateBtn, previewToggle, saveBtn);
        editorToolbar.setAlignment(Pos.CENTER_LEFT);

        contentArea.setWrapText(true);
        contentArea.setStyle("-fx-font-family: 'Consolas', 'Microsoft YaHei UI', monospace; -fx-font-size: 13px;");

        StackPane editorStack = new StackPane(contentArea, previewScroll);
        VBox.setVgrow(editorStack, Priority.ALWAYS);

        box.getChildren().addAll(grid, editorToolbar, editorStack);
        return box;
    }

    private void guardUnsavedThen(Runnable onProceed, Runnable onCancelled) {
        if (!editorSubPanel.isOpen() || !dirty) {
            onProceed.run();
            return;
        }
        String label = titleField.getText().isBlank() ? "升级手册" : titleField.getText().trim();
        UiDialogs.UnsavedDecision decision = UiDialogs.askUnsavedChanges(getWindow(), label);
        if (decision == UiDialogs.UnsavedDecision.CANCEL) {
            if (onCancelled != null) onCancelled.run();
            return;
        }
        if (decision == UiDialogs.UnsavedDecision.SAVE_AND_CONTINUE) {
            boolean accepted = saveCurrentEntry(onProceed);
            if (!accepted && onCancelled != null) {
                onCancelled.run();
            }
            return;
        }
        clearDirty();
        onProceed.run();
    }

    private void restoreListSelection(KnowledgeEntry previous) {
        Platform.runLater(() -> {
            suppressListSelection = true;
            try {
                if (previous != null && !isNewDraft) {
                    entryListView.getSelectionModel().select(previous);
                } else {
                    entryListView.getSelectionModel().clearSelection();
                }
            } finally {
                suppressListSelection = false;
            }
        });
    }

    private void requestNewBlankEntry() {
        guardUnsavedThen(() -> {
            suppressListSelection = true;
            try {
                entryListView.getSelectionModel().clearSelection();
            } finally {
                suppressListSelection = false;
            }
            isNewDraft = true;
            forceDraftOnlyOnSave = false;
            pendingAiCitationCount = -1;
            KnowledgeEntry entry = new KnowledgeEntry();
            entry.setStatus(KnowledgeStatus.DRAFT);
            entry.setSource(KnowledgeSource.MANUAL);
            entry.setContentMarkdown(UpgradeTemplate.blankTemplate());
            showEditorPane();
            editorSubPanel.openWithTransition(true, "新建升级手册", () -> {
                loadIntoEditor(entry);
                statusLabel.setText("新建升级手册");
                titleField.requestFocus();
            });
        }, null);
    }

    private void requestCloseEditor() {
        guardUnsavedThen(() -> {
            suppressListSelection = true;
            try {
                entryListView.getSelectionModel().clearSelection();
                entryListView.refresh();
            } finally {
                suppressListSelection = false;
            }
            editingEntry = null;
            isNewDraft = false;
            forceDraftOnlyOnSave = false;
            pendingAiCitationCount = -1;
            clearDirty();
            editorSubPanel.closeWithTransition(this::hideEditorPane);
        }, null);
    }

    public void refreshEntries() {
        String kw = keywordField.getText();
        String app = appFilterField.getText();
        String srv = serverFilterField.getText();
        KnowledgeStatus st = statusFilterCombo.getValue();
        long seq = refreshSeq.incrementAndGet();

        ctx.getBackgroundExecutor().submit(() -> {
            List<KnowledgeEntry> found = ctx.getKnowledgeService().search(kw, app, srv, st);
            boolean needRebuild = ctx.getKnowledgeService().isIndexRebuildRequired();
            Platform.runLater(() -> {
                if (refreshSeq.get() != seq) return;
                suppressListSelection = true;
                try {
                    String activeId = (!isNewDraft && editingEntry != null) ? editingEntry.getId() : null;
                    entryItems.setAll(found);
                    if (activeId != null && editorSubPanel.isOpen()) {
                        for (KnowledgeEntry item : found) {
                            if (activeId.equals(item.getId())) {
                                entryListView.getSelectionModel().select(item);
                                break;
                            }
                        }
                    }
                } finally {
                    suppressListSelection = false;
                }
                rebuildBanner.setVisible(needRebuild);
                rebuildBanner.setManaged(needRebuild);
            });
        });
    }

    public void checkRebuildStatus() {
        ctx.getBackgroundExecutor().submit(() -> {
            boolean needRebuild = ctx.getKnowledgeService().isIndexRebuildRequired();
            Platform.runLater(() -> {
                rebuildBanner.setVisible(needRebuild);
                rebuildBanner.setManaged(needRebuild);
            });
        });
    }

    public void openEntryById(String entryId) {
        String kw = keywordField.getText();
        String app = appFilterField.getText();
        String srv = serverFilterField.getText();
        KnowledgeStatus st = statusFilterCombo.getValue();
        long seq = refreshSeq.incrementAndGet();

        ctx.getBackgroundExecutor().submit(() -> {
            List<KnowledgeEntry> found = ctx.getKnowledgeService().search(kw, app, srv, st);
            Optional<KnowledgeEntry> targetOpt = ctx.getKnowledgeService().findById(entryId);
            boolean needRebuild = ctx.getKnowledgeService().isIndexRebuildRequired();
            Platform.runLater(() -> {
                if (refreshSeq.get() != seq) return;
                suppressListSelection = true;
                try {
                    entryItems.setAll(found);
                } finally {
                    suppressListSelection = false;
                }
                rebuildBanner.setVisible(needRebuild);
                rebuildBanner.setManaged(needRebuild);
                targetOpt.ifPresent(entry -> guardUnsavedThen(() -> {
                    isNewDraft = false;
                    forceDraftOnlyOnSave = false;
                    suppressListSelection = true;
                    try {
                        for (KnowledgeEntry item : entryItems) {
                            if (item.getId().equals(entryId)) {
                                entryListView.getSelectionModel().select(item);
                                break;
                            }
                        }
                    } finally {
                        suppressListSelection = false;
                    }
                    showEditorPane();
                    editorSubPanel.openWithTransition(false, entry.getTitle(), () -> loadIntoEditor(entry));
                }, null));
            });
        });
    }

    public void startPrefilledFromAi(String question, String aiAnswerMarkdown) {
        startPrefilledFromAi(question, aiAnswerMarkdown, null, true, 0);
    }

    public void startPrefilledFromAi(String question,
                                     String aiAnswerMarkdown,
                                     String validationMetadataNote,
                                     boolean requireDraftOnly) {
        startPrefilledFromAi(question, aiAnswerMarkdown, validationMetadataNote, requireDraftOnly, 0);
    }

    public void startPrefilledFromAi(String question,
                                     String aiAnswerMarkdown,
                                     String validationMetadataNote,
                                     boolean requireDraftOnly,
                                     int providedCitationCount) {
        guardUnsavedThen(() -> {
            suppressListSelection = true;
            try {
                entryListView.getSelectionModel().clearSelection();
            } finally {
                suppressListSelection = false;
            }
            isNewDraft = true;
            forceDraftOnlyOnSave = requireDraftOnly;
            pendingAiCitationCount = providedCitationCount;
            KnowledgeEntry draft = new KnowledgeEntry();
            draft.setTitle(question.length() > 36 ? question.substring(0, 36) : question);
            draft.setAppName("");
            draft.setStatus(KnowledgeStatus.DRAFT);
            draft.setSource(KnowledgeSource.AI_REFINED);
            if (validationMetadataNote != null && !validationMetadataNote.isBlank()) {
                draft.setNotes(validationMetadataNote);
            }
            draft.setContentMarkdown(UpgradeTemplate.prefillFromAiAnswer(question, aiAnswerMarkdown));
            showEditorPane();
            editorSubPanel.openWithTransition(true, "新建升级手册（AI 预填草稿）", () -> {
                loadIntoEditor(draft);
                markDirty();
                String tip = requireDraftOnly
                        ? "已从 AI 回答预填为草稿（引用未完全通过校验或含未验证来源，无法直接通过切换状态保存为已验证）。"
                        : "已从 AI 回答预填草稿，请补充应用名与实际验证结果后再保存。";
                statusLabel.setText(tip);
            });
        }, null);
    }

    /**
     * Deterministic re-validation gate preventing bypass of citation validation by simply flipping the status dropdown (R2-REQ-004).
     *
     * @return empty if VERIFIED save is allowed, or a user-facing rejection explanation if blocked
     */
    public static Optional<String> validateVerifiedPromotionForAiDraft(boolean forceDraftOnly,
                                                                       int providedCitationCount,
                                                                       String contentMarkdown) {
        if (!forceDraftOnly) {
            return Optional.empty();
        }
        if (providedCitationCount <= 0) {
            return Optional.of("该内容未基于本机已验证知识库引用来源，首次保存必须保持“草稿”状态；请在真实服务器验证后再手动升级为“已验证”。");
        }
        CitationValidationResult recheck = CitationValidator.validate(contentMarkdown, providedCitationCount, true);
        if (!recheck.isValid()) {
            return Optional.of("重新执行确定性引用校验仍未通过（" + recheck.status().getDisplayName() + "）：\n"
                    + String.join("\n", recheck.warnings())
                    + "\n\n不能仅通过修改状态下拉框绕过校验，请补全缺失操作章节的有效 [REF-n] 引用后重试，或保持“草稿”保存。");
        }
        return Optional.empty();
    }

    private void loadIntoEditor(KnowledgeEntry entry) {
        loadingForm = true;
        try {
            editingEntry = entry;
            titleField.setText(entry.getTitle() == null ? "" : entry.getTitle());
            appNameField.setText(entry.getAppName() == null ? "" : entry.getAppName());
            serverTagsField.setText(String.join(", ", entry.getServerTags()));
            versionField.setText(entry.getApplicableVersion() == null ? "" : entry.getApplicableVersion());
            statusCombo.setValue(entry.getStatus());
            sourceLabel.setText(entry.getSource().getDisplayName());
            notesField.setText(entry.getNotes() == null ? "" : entry.getNotes());
            contentArea.setText(entry.getContentMarkdown() == null ? "" : entry.getContentMarkdown());
            if (previewToggle.isSelected()) {
                previewView.setMarkdown(contentArea.getText());
            }
            clearDirty();
        } finally {
            loadingForm = false;
        }
    }

    private boolean saveCurrentEntry(Runnable onSavedSuccess) {
        if (editingEntry == null) {
            editingEntry = new KnowledgeEntry();
        }
        String title = titleField.getText().trim();
        String appName = appNameField.getText().trim();
        if (title.isEmpty() || appName.isEmpty()) {
            UiDialogs.showError(getWindow(), "必填项缺失", "保存前必须确认并填写“标题”和“应用名”。", null);
            return false;
        }

        KnowledgeStatus chosenStatus = statusCombo.getValue() == null ? KnowledgeStatus.DRAFT : statusCombo.getValue();
        if (chosenStatus == KnowledgeStatus.VERIFIED) {
            Optional<String> blockedReason = validateVerifiedPromotionForAiDraft(
                    forceDraftOnlyOnSave, pendingAiCitationCount, contentArea.getText());
            if (blockedReason.isPresent()) {
                UiDialogs.showError(getWindow(), "禁止绕过引用校验保存为“已验证”",
                        "当前内容尚未通过确定性引用校验，仅允许保存为“草稿”状态。",
                        blockedReason.get());
                statusCombo.setValue(KnowledgeStatus.DRAFT);
                return false;
            }
        }
        if (chosenStatus == KnowledgeStatus.VERIFIED && editingEntry.getStatus() != KnowledgeStatus.VERIFIED) {
            boolean confirmed = UiDialogs.showConfirm(getWindow(),
                    "确认标记为“已验证”",
                    "请确认本手册中的升级步骤与命令已经过实际验证",
                    "标记为“已验证”后，知识助手将优先信任并引用本手册。");
            if (!confirmed) {
                return false;
            }
            editingEntry.setLastVerifiedAt(Instant.now());
        }

        editingEntry.setTitle(title);
        editingEntry.setAppName(appName);
        List<String> tags = Arrays.stream(serverTagsField.getText().split("[,，\\s]+"))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
        editingEntry.setServerTags(tags);
        editingEntry.setApplicableVersion(versionField.getText().trim());
        editingEntry.setStatus(chosenStatus);
        editingEntry.setNotes(notesField.getText().trim());
        editingEntry.setContentMarkdown(contentArea.getText());

        KnowledgeEntry toSave = editingEntry;
        statusLabel.setText("正在保存手册并切分/建立索引...");

        ctx.getBackgroundExecutor().submit(() -> {
            try {
                KnowledgeService.SaveResult res = ctx.getKnowledgeService().saveEntry(toSave);
                Platform.runLater(() -> {
                    isNewDraft = false;
                    forceDraftOnlyOnSave = false;
                    pendingAiCitationCount = -1;
                    clearDirty();
                    editorSubPanel.updateHeader(false, res.entry().getTitle());
                    refreshEntries();
                    String msg = "已保存手册 [" + res.entry().getTitle() + "]，共生成 " + res.chunkCount() + " 个分块"
                            + (res.embedded() ? "（已完成向量化）。" : "。");
                    if (res.embeddingWarning() != null && !res.embeddingWarning().isBlank()) {
                        msg += " " + res.embeddingWarning();
                    }
                    statusLabel.setText(msg);
                    if (onSavedSuccess != null) {
                        onSavedSuccess.run();
                    }
                });
            } catch (Exception e) {
                Platform.runLater(() -> {
                    statusLabel.setText("保存失败：" + e.getMessage());
                    UiDialogs.showError(getWindow(), "保存失败", e.getMessage(), e.toString());
                });
            }
        });
        return true;
    }

    private void archiveSelected() {
        KnowledgeEntry sel = entryListView.getSelectionModel().getSelectedItem();
        if (sel == null) return;
        ctx.getKnowledgeService().archiveEntry(sel.getId());
        refreshEntries();
        statusLabel.setText("已归档手册：" + sel.getTitle());
    }

    private void deleteSelected() {
        KnowledgeEntry sel = entryListView.getSelectionModel().getSelectedItem();
        if (sel == null) return;
        if (UiDialogs.showConfirm(getWindow(), "删除升级手册",
                "确定要永久删除手册 [" + sel.getTitle() + "] 吗？",
                "删除后该手册正文及对应的检索分块和向量将一并移除，无法撤销。")) {
            ctx.getKnowledgeService().deleteEntry(sel.getId());
            if (editingEntry != null && editingEntry.getId().equals(sel.getId())) {
                editingEntry = null;
                isNewDraft = false;
                forceDraftOnlyOnSave = false;
                clearDirty();
                editorSubPanel.closeWithTransition(this::hideEditorPane);
            }
            refreshEntries();
            statusLabel.setText("已删除手册：" + sel.getTitle());
        }
    }

    private void runRebuildIndex() {
        statusLabel.setText("正在重建全部知识库向量索引...");
        ctx.getBackgroundExecutor().submit(() -> {
            KnowledgeService.RebuildResult res = ctx.getKnowledgeService().rebuildAllIndexes();
            Platform.runLater(() -> {
                checkRebuildStatus();
                statusLabel.setText(res.message());
                if (res.success()) {
                    UiDialogs.showInfo(getWindow(), "索引重建完成", res.message(), "");
                } else {
                    UiDialogs.showError(getWindow(), "索引重建失败", res.message(), null);
                }
            });
        });
    }

    private void installFileDropImport() {
        setOnDragOver(event -> {
            Dragboard db = event.getDragboard();
            if (db.hasFiles() && db.getFiles().stream().anyMatch(f -> DocumentParser.isSupportedFile(f.toPath()))) {
                event.acceptTransferModes(TransferMode.COPY);
            }
            event.consume();
        });
        setOnDragDropped(event -> {
            Dragboard db = event.getDragboard();
            boolean handled = false;
            if (db.hasFiles()) {
                List<Path> supported = new ArrayList<>();
                for (File f : db.getFiles()) {
                    if (DocumentParser.isSupportedFile(f.toPath())) {
                        supported.add(f.toPath());
                    }
                }
                if (!supported.isEmpty()) {
                    handled = true;
                    Platform.runLater(() -> showImportDialog(supported));
                } else {
                    statusLabel.setText("拖入的文件格式暂不支持，支持 md / doc / docx / txt / pdf 及常见文本配置。");
                }
            }
            event.setDropCompleted(handled);
            event.consume();
        });
    }

    private void chooseAndImportFiles() {
        FileChooser chooser = new FileChooser();
        chooser.setTitle("选择要解析导入知识库的文件（支持多选）");
        chooser.getExtensionFilters().addAll(
                new FileChooser.ExtensionFilter("支持的文档 (*.md, *.doc, *.docx, *.txt, *.pdf)",
                        "*.md", "*.markdown", "*.doc", "*.docx", "*.txt", "*.pdf",
                        "*.log", "*.yml", "*.yaml", "*.conf", "*.ini", "*.sh", "*.json", "*.xml", "*.properties"),
                new FileChooser.ExtensionFilter("Word 文档 (*.docx, *.doc)", "*.docx", "*.doc"),
                new FileChooser.ExtensionFilter("Markdown 与纯文本 (*.md, *.txt)", "*.md", "*.markdown", "*.txt"),
                new FileChooser.ExtensionFilter("PDF 文档 (*.pdf)", "*.pdf"),
                new FileChooser.ExtensionFilter("所有文件 (*.*)", "*.*")
        );
        List<File> files = chooser.showOpenMultipleDialog(getWindow());
        if (files != null && !files.isEmpty()) {
            showImportDialog(files.stream().map(File::toPath).toList());
        }
    }

    private record ImportOptions(boolean directSave, String defaultAppName, List<String> serverTags, KnowledgeStatus status) {}

    private void showImportDialog(List<Path> files) {
        Dialog<ImportOptions> dialog = new Dialog<>();
        dialog.initOwner(getWindow());
        UiDialogs.applyTheme(dialog.getDialogPane());
        dialog.setTitle("上传文件解析生成知识库");
        dialog.setHeaderText("已选择 " + files.size() + " 个文件（支持 md / doc / docx / txt / pdf 等）");

        ButtonType importNowBtn = new ButtonType("直接解析并入库", ButtonBar.ButtonData.OK_DONE);
        ButtonType previewBtn = new ButtonType("解析到编辑器预览", ButtonBar.ButtonData.OTHER);
        ButtonType cancelBtn = new ButtonType("取消", ButtonBar.ButtonData.CANCEL_CLOSE);
        if (files.size() == 1) {
            dialog.getDialogPane().getButtonTypes().setAll(importNowBtn, previewBtn, cancelBtn);
        } else {
            dialog.getDialogPane().getButtonTypes().setAll(importNowBtn, cancelBtn);
        }

        VBox content = new VBox(10);
        content.setPadding(new Insets(10));
        content.setPrefWidth(460);

        StringBuilder fileListText = new StringBuilder();
        for (int i = 0; i < Math.min(8, files.size()); i++) {
            fileListText.append("• ").append(files.get(i).getFileName()).append('\n');
        }
        if (files.size() > 8) {
            fileListText.append("... 共 ").append(files.size()).append(" 个文件");
        }
        Label filesLabel = new Label(fileListText.toString().trim());
        filesLabel.getStyleClass().add("muted-text");
        filesLabel.setWrapText(true);

        TextField defaultAppField = new TextField();
        defaultAppField.setPromptText("默认应用名（未自动识别时使用，如 order-service，留空则记为“通用文档”）");

        TextField defaultTagsField = new TextField();
        defaultTagsField.setPromptText("可选：统一附加服务器标签，逗号分隔，如 prod-01, prod-02");

        ComboBox<KnowledgeStatus> initStatusCombo = new ComboBox<>(
                FXCollections.observableArrayList(KnowledgeStatus.DRAFT, KnowledgeStatus.VERIFIED));
        initStatusCombo.setValue(KnowledgeStatus.DRAFT);
        FrostedComboPopup.install(initStatusCombo);
        initStatusCombo.setCellFactory(cb -> new ListCell<>() {
            @Override
            protected void updateItem(KnowledgeStatus item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? null : item.getDisplayName());
            }
        });
        initStatusCombo.setButtonCell(new ListCell<>() {
            @Override
            protected void updateItem(KnowledgeStatus item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? null : item.getDisplayName());
            }
        });

        GridPane grid = new GridPane();
        grid.setHgap(8);
        grid.setVgap(8);
        grid.add(new Label("默认应用名："), 0, 0);
        grid.add(defaultAppField, 1, 0);
        grid.add(new Label("服务器标签："), 0, 1);
        grid.add(defaultTagsField, 1, 1);
        grid.add(new Label("初始状态："), 0, 2);
        grid.add(initStatusCombo, 1, 2);
        GridPane.setHgrow(defaultAppField, Priority.ALWAYS);
        GridPane.setHgrow(defaultTagsField, Priority.ALWAYS);

        Label tip = new Label("提示：解析后的内容会自动转为 Markdown、切分并建立本地索引；也可以直接把文件拖拽到知识库页面。");
        tip.getStyleClass().add("muted-text");
        tip.setWrapText(true);

        content.getChildren().addAll(filesLabel, grid, tip);
        dialog.getDialogPane().setContent(content);

        dialog.setResultConverter(btn -> {
            if (btn == cancelBtn || btn == null) return null;
            List<String> tags = Arrays.stream(defaultTagsField.getText().split("[,，\\s]+"))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
            return new ImportOptions(
                    btn == importNowBtn,
                    defaultAppField.getText().trim(),
                    tags,
                    initStatusCombo.getValue());
        });

        Optional<ImportOptions> opt = dialog.showAndWait();
        if (opt.isEmpty()) return;
        ImportOptions chosen = opt.get();

        if (chosen.directSave() && chosen.status() == KnowledgeStatus.VERIFIED) {
            boolean confirmed = UiDialogs.showConfirm(getWindow(),
                    "确认直接标记为“已验证”",
                    "确定要将导入的 " + files.size() + " 份文档直接标记为“已验证”吗？",
                    "建议先以“草稿”导入并核对解析结果，确认无误后再改为“已验证”。");
            if (!confirmed) return;
        }

        if (chosen.directSave()) {
            runBatchImport(files, chosen);
        } else {
            runPreviewParse(files.get(0), chosen);
        }
    }

    private void runPreviewParse(Path file, ImportOptions opts) {
        statusLabel.setText("正在解析文件 " + file.getFileName() + " ...");
        ctx.getBackgroundExecutor().submit(() -> {
            try {
                ParsedDocument parsed = ctx.getKnowledgeService().parseDocument(file);
                Platform.runLater(() -> guardUnsavedThen(() -> {
                    suppressListSelection = true;
                    try {
                        entryListView.getSelectionModel().clearSelection();
                    } finally {
                        suppressListSelection = false;
                    }
                    isNewDraft = true;
                    forceDraftOnlyOnSave = false;
                    KnowledgeEntry draft = new KnowledgeEntry();
                    draft.setTitle(parsed.suggestedTitle().isBlank() ? file.getFileName().toString() : parsed.suggestedTitle());
                    draft.setAppName(!parsed.suggestedAppName().isBlank() ? parsed.suggestedAppName() : opts.defaultAppName());
                    draft.setApplicableVersion(parsed.suggestedVersion());
                    List<String> tags = new ArrayList<>(opts.serverTags());
                    for (String t : parsed.suggestedServerTags()) {
                        if (!tags.contains(t)) tags.add(t);
                    }
                    draft.setServerTags(tags);
                    draft.setStatus(KnowledgeStatus.DRAFT);
                    draft.setSource(KnowledgeSource.IMPORTED);
                    draft.setNotes("由本地文件解析导入：" + parsed.originalFileName() + "（" + parsed.detectedFormat() + "）");
                    draft.setContentMarkdown(parsed.contentMarkdown());

                    showEditorPane();
                    editorSubPanel.openWithTransition(true, "新建升级手册（导入预览）", () -> {
                        loadIntoEditor(draft);
                        markDirty();
                        String warnText = parsed.warnings().isEmpty() ? "" : " 注意：" + String.join("；", parsed.warnings());
                        statusLabel.setText("文件已解析到编辑器（格式：" + parsed.detectedFormat() + "），核对后请点击“保存并更新索引”。" + warnText);
                    });
                }, null));
            } catch (Exception e) {
                Platform.runLater(() -> {
                    statusLabel.setText("解析失败：" + e.getMessage());
                    UiDialogs.showError(getWindow(), "文档解析失败", e.getMessage(), e.toString());
                });
            }
        });
    }

    private void runBatchImport(List<Path> files, ImportOptions opts) {
        statusLabel.setText("正在解析并导入 " + files.size() + " 个文件，请稍候...");
        ctx.getBackgroundExecutor().submit(() -> {
            KnowledgeService.BatchImportResult res = ctx.getKnowledgeService().importDocuments(
                    files, opts.defaultAppName(), opts.serverTags(), opts.status());
            Platform.runLater(() -> {
                refreshEntries();
                StringBuilder summary = new StringBuilder();
                summary.append("共选择 ").append(res.totalFiles()).append(" 个文件，成功导入 ")
                        .append(res.succeeded()).append(" 个，失败 ").append(res.failed()).append(" 个。\n\n");
                KnowledgeEntry firstImported = null;
                for (KnowledgeService.ImportItemResult item : res.items()) {
                    if (item.success()) {
                        if (firstImported == null) firstImported = item.entry();
                        summary.append("✓ ").append(item.fileName())
                                .append(" → 标题：").append(item.entry().getTitle())
                                .append("（").append(item.chunkCount()).append(" 个分块")
                                .append(item.embedded() ? "，已向量化" : "").append("）");
                        if (!item.warnings().isEmpty()) {
                            summary.append(" [提示：").append(String.join("；", item.warnings())).append("]");
                        }
                        summary.append('\n');
                    } else {
                        summary.append("✗ ").append(item.fileName())
                                .append(" → 失败：").append(item.errorMessage()).append('\n');
                    }
                }
                if (firstImported != null) {
                    openEntryById(firstImported.getId());
                }
                statusLabel.setText("导入完成：成功 " + res.succeeded() + " / " + res.totalFiles() + " 个文件。");
                UiDialogs.showInfo(getWindow(), "文档导入完成",
                        "成功导入 " + res.succeeded() + " 个，失败 " + res.failed() + " 个",
                        summary.toString().trim());
            });
        });
    }

    private Window getWindow() {
        return getScene() == null ? null : getScene().getWindow();
    }
}
