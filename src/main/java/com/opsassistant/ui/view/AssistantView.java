package com.opsassistant.ui.view;

import com.opsassistant.app.AppContext;
import com.opsassistant.application.RagService;
import com.opsassistant.application.ServerDirectoryDiscoveryService;
import com.opsassistant.domain.ai.AiProviderProfile;
import com.opsassistant.domain.ai.Citation;
import com.opsassistant.domain.ai.CitationValidationResult;
import com.opsassistant.domain.ai.CitationValidationStatus;
import com.opsassistant.domain.ai.ConversationTurn;
import com.opsassistant.domain.ai.FeedbackType;
import com.opsassistant.domain.ai.RagAnswer;
import com.opsassistant.domain.ai.RagMissedQueryRecord;
import com.opsassistant.domain.ai.RagQueryRequest;
import com.opsassistant.domain.ai.RagSearchMode;
import com.opsassistant.domain.knowledge.KnowledgeEntry;
import com.opsassistant.domain.knowledge.KnowledgeStatus;
import com.opsassistant.domain.knowledge.UpgradeTemplate;
import com.opsassistant.domain.server.ConnectionState;
import com.opsassistant.domain.server.ServerProfile;
import com.opsassistant.infrastructure.ai.AiException;
import com.opsassistant.infrastructure.browser.ChromeAppLauncher;
import com.opsassistant.infrastructure.sftp.SftpException;
import com.opsassistant.ui.component.FrostedComboPopup;
import com.opsassistant.ui.component.MarkdownView;
import com.opsassistant.ui.component.UiDialogs;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Spinner;
import javafx.scene.control.SplitPane;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.control.TextInputDialog;
import javafx.scene.control.Tooltip;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import javafx.stage.Window;

import java.io.File;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public class AssistantView extends VBox {
    @FunctionalInterface
    public interface SaveManualCallback {
        void accept(String question, String answerMarkdown, String validationMetadataNote,
                    boolean requireDraftOnly, int providedCitationCount);
    }

    private final AppContext ctx;
    private final Consumer<String> onOpenEntryById;
    private final SaveManualCallback onSaveAsManual;

    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    private final ComboBox<AiProviderProfile> chatProviderCombo = new ComboBox<>();
    private final Label modelSummaryLabel = new Label();
    private final Button missedQueriesBtn = new Button("未命中问题");
    private final TextField appFilterField = new TextField();
    private final TextField serverFilterField = new TextField();
    private final TextField versionFilterField = new TextField();
    private final CheckBox includeDraftsCheck = new CheckBox("包含草稿（默认仅检索已验证手册）");
    private final CheckBox includeOutdatedCheck = new CheckBox("包含已过时（回答将显示强警告）");
    private final HBox conversationContextBanner = new HBox(8);
    private final Label conversationContextLabel = new Label();
    private final Button newTopicBtn = new Button("新话题");
    private final TextArea questionArea = new TextArea();
    private final Button scanServerBtn = new Button("扫描当前服务器目录并入库");
    private final Button openGeminiContextBtn = new Button("✦ 带知识库上下文打开 Gemini");
    private final Button openGeminiPlainBtn = new Button("仅打开 Gemini");
    private final Button followUpBtn = new Button("继续追问");
    private final Button sendBtn = new Button("发送提问");
    private final Button cancelBtn = new Button("取消");

    private final VBox modeBannerBox = new VBox(6);
    private final MarkdownView answerView = new MarkdownView();
    private final VBox citationsBox = new VBox(8);
    private final List<Button> feedbackButtons = new ArrayList<>();
    private final Label feedbackStatusLabel = new Label();
    private final Button saveManualBtn = new Button("保存为升级手册");
    private final Label statusLabel = new Label();

    private final List<ConversationTurn> conversationHistory = new ArrayList<>();
    private boolean continuingConversation = false;
    private RagAnswer lastAnswer;
    private String lastStandaloneQuestion;
    private String lastStandaloneMarkdown;
    private Future<?> activeFuture;
    private AtomicBoolean activeCancelFlag;
    private boolean updatingCombo = false;

    public AssistantView(AppContext ctx,
                         Consumer<String> onOpenEntryById,
                         SaveManualCallback onSaveAsManual) {
        this.ctx = ctx;
        this.onOpenEntryById = onOpenEntryById;
        this.onSaveAsManual = onSaveAsManual;

        setSpacing(10);
        setPadding(new Insets(16));

        Label safetyBanner = new Label("⚠ 模型输出可能有误，请先在测试环境验证。本应用不提供服务器命令一键执行能力。");
        safetyBanner.getStyleClass().add("banner-safety");
        safetyBanner.setMaxWidth(Double.MAX_VALUE);

        HBox modelBar = buildModelBar();
        VBox queryCard = buildQueryCard();

        SplitPane split = new SplitPane();
        VBox.setVgrow(split, Priority.ALWAYS);

        VBox answerCard = buildAnswerCard();
        VBox citationCard = buildCitationCard();
        split.getItems().addAll(answerCard, citationCard);
        split.setDividerPositions(0.68);

        statusLabel.getStyleClass().add("muted-text");

        getChildren().addAll(safetyBanner, modelBar, queryCard, split, statusLabel);
        ctx.getServerConnectionService().addStateListener((srv, state) ->
                Platform.runLater(this::updateScanButtonState));
        refreshProviders();
        updateScanButtonState();
    }

    private HBox buildModelBar() {
        HBox bar = new HBox(10);
        bar.setAlignment(Pos.CENTER_LEFT);
        bar.getStyleClass().add("card");

        Label lbl = new Label("当前聊天服务：");
        lbl.setStyle("-fx-font-weight: bold;");

        chatProviderCombo.setPrefWidth(260);
        FrostedComboPopup.install(chatProviderCombo);
        chatProviderCombo.setCellFactory(lv -> new ListCell<>() {
            @Override
            protected void updateItem(AiProviderProfile item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? null : item.getName() + " (" + item.getChatModel() + ")");
            }
        });
        chatProviderCombo.setButtonCell(new ListCell<>() {
            @Override
            protected void updateItem(AiProviderProfile item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? "未选择聊天服务" : item.getName() + " (" + item.getChatModel() + ")");
            }
        });
        chatProviderCombo.valueProperty().addListener((obs, o, n) -> {
            if (!updatingCombo && n != null) {
                try {
                    ctx.getAiProviderService().setActiveChatProvider(n.getId());
                    updateModelSummary();
                } catch (Exception e) {
                    UiDialogs.showError(getWindow(), "切换聊天服务失败", e.getMessage(), null);
                }
            }
        });

        modelSummaryLabel.getStyleClass().add("muted-text");
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        missedQueriesBtn.getStyleClass().add("secondary-button");
        missedQueriesBtn.setMinWidth(Region.USE_PREF_SIZE);
        missedQueriesBtn.setTooltip(new Tooltip("查看本机知识库未命中记录，支持一键新建升级手册草稿"));
        missedQueriesBtn.setOnAction(e -> showMissedQueriesDialog());

        bar.getChildren().addAll(lbl, chatProviderCombo, spacer, modelSummaryLabel, missedQueriesBtn);
        return bar;
    }

    private VBox buildQueryCard() {
        VBox card = new VBox(8);
        card.getStyleClass().add("card");

        appFilterField.setPromptText("可选：筛选应用名（如 order-service）");
        serverFilterField.setPromptText("可选：服务器标签（如 prod-01）");
        versionFilterField.setPromptText("可选：目标版本（如 2.4.0）");
        HBox.setHgrow(appFilterField, Priority.ALWAYS);
        HBox.setHgrow(serverFilterField, Priority.ALWAYS);
        HBox.setHgrow(versionFilterField, Priority.ALWAYS);
        HBox filters = new HBox(8, appFilterField, serverFilterField, versionFilterField);

        includeDraftsCheck.setSelected(false);
        includeDraftsCheck.setTooltip(new Tooltip("默认仅检索“已验证”手册；勾选后可将未验证草稿纳入参考，但不会被标记为已验证依据"));
        includeOutdatedCheck.setSelected(false);
        includeOutdatedCheck.setTooltip(new Tooltip("默认排除“已过时”记录；勾选后允许参考，并在回答顶部持续显示强警告"));
        HBox scopeOptions = new HBox(14, includeDraftsCheck, includeOutdatedCheck);
        scopeOptions.setAlignment(Pos.CENTER_LEFT);

        questionArea.setPromptText("输入升级问题，例如：如何把订单服务升级到 2.4.0？（对话仅在当前会话保留，不会自动写入知识库）");
        questionArea.setPrefRowCount(3);
        questionArea.setWrapText(true);

        // P3-3: Persistent multi-turn context banner + New Topic button
        conversationContextBanner.getStyleClass().add("banner-info");
        conversationContextBanner.setAlignment(Pos.CENTER_LEFT);
        conversationContextLabel.setWrapText(true);
        HBox.setHgrow(conversationContextLabel, Priority.ALWAYS);
        newTopicBtn.getStyleClass().add("secondary-button");
        newTopicBtn.setMinWidth(Region.USE_PREF_SIZE);
        newTopicBtn.setOnAction(e -> startNewTopic());
        conversationContextBanner.getChildren().addAll(conversationContextLabel, newTopicBtn);
        conversationContextBanner.setVisible(false);
        conversationContextBanner.setManaged(false);

        scanServerBtn.getStyleClass().add("secondary-button");
        scanServerBtn.setMinWidth(Region.USE_PREF_SIZE);
        scanServerBtn.setOnAction(e -> openServerDirectoryScanDialog());

        openGeminiContextBtn.getStyleClass().add("secondary-button");
        openGeminiContextBtn.setMinWidth(Region.USE_PREF_SIZE);
        openGeminiContextBtn.setDisable(true);
        openGeminiContextBtn.setTooltip(new Tooltip("请先在上方输入问题，再将检索到的本机知识库上下文复制到剪贴板并打开 Gemini"));
        openGeminiContextBtn.setOnAction(e -> openGeminiWithKnowledgeContext());

        openGeminiPlainBtn.getStyleClass().add("secondary-button");
        openGeminiPlainBtn.setMinWidth(Region.USE_PREF_SIZE);
        openGeminiPlainBtn.setTooltip(new Tooltip("直接打开空白 Gemini 网页独立窗口（不读取、不复制任何知识库内容）"));
        openGeminiPlainBtn.setOnAction(e -> openPlainGeminiWindow());

        questionArea.textProperty().addListener((obs, o, n) -> updateGeminiContextButtonState());

        followUpBtn.getStyleClass().add("secondary-button");
        followUpBtn.setMinWidth(Region.USE_PREF_SIZE);
        followUpBtn.setDisable(true);
        followUpBtn.setTooltip(new Tooltip("基于当前问答上下文继续追问（完整保留关键命令代码块，仍严格遵守当前草稿/已过时状态规则）"));
        followUpBtn.setOnAction(e -> handleFollowUpAction());

        sendBtn.getStyleClass().add("primary-button");
        sendBtn.setMinWidth(Region.USE_PREF_SIZE);
        sendBtn.setOnAction(e -> submitQuestion(false, includeDraftsCheck.isSelected(), includeOutdatedCheck.isSelected()));

        cancelBtn.getStyleClass().add("secondary-button");
        cancelBtn.setMinWidth(Region.USE_PREF_SIZE);
        cancelBtn.setDisable(true);
        cancelBtn.setOnAction(e -> {
            if (activeCancelFlag != null) {
                activeCancelFlag.set(true);
            }
            if (activeFuture != null) {
                activeFuture.cancel(true);
            }
        });

        Region actionSpacer = new Region();
        HBox.setHgrow(actionSpacer, Priority.ALWAYS);

        HBox actions = new HBox(8, scanServerBtn, openGeminiContextBtn, openGeminiPlainBtn, actionSpacer, followUpBtn, sendBtn, cancelBtn);
        actions.setAlignment(Pos.CENTER_LEFT);

        card.getChildren().addAll(filters, scopeOptions, conversationContextBanner, questionArea, actions);
        return card;
    }

    private VBox buildAnswerCard() {
        VBox card = new VBox(8);
        card.getStyleClass().add("card");

        Label lbl = new Label("AI 回答");
        lbl.getStyleClass().add("section-title");

        ScrollPane scroll = new ScrollPane(answerView);
        scroll.setFitToWidth(true);
        scroll.setStyle("-fx-background-color: transparent;");
        VBox.setVgrow(scroll, Priority.ALWAYS);

        // P3-3: Local-only feedback bar
        FlowPane feedbackBar = new FlowPane(6, 4);
        feedbackBar.setAlignment(Pos.CENTER_LEFT);
        Label fbLabel = new Label("本地反馈（仅存本机）：");
        fbLabel.getStyleClass().add("muted-text");
        feedbackBar.getChildren().add(fbLabel);

        feedbackButtons.clear();
        for (FeedbackType type : FeedbackType.values()) {
            Button fbBtn = new Button(type.getDisplayName());
            fbBtn.getStyleClass().add("secondary-button");
            fbBtn.setMinWidth(Region.USE_PREF_SIZE);
            fbBtn.setDisable(true);
            fbBtn.setOnAction(e -> recordLocalFeedback(type));
            feedbackButtons.add(fbBtn);
            feedbackBar.getChildren().add(fbBtn);
        }

        Button exportFeedbackBtn = new Button("导出本地反馈");
        exportFeedbackBtn.getStyleClass().add("secondary-button");
        exportFeedbackBtn.setMinWidth(Region.USE_PREF_SIZE);
        exportFeedbackBtn.setOnAction(e -> exportLocalFeedback());
        feedbackBar.getChildren().add(exportFeedbackBtn);

        feedbackStatusLabel.getStyleClass().add("muted-text");
        feedbackBar.getChildren().add(feedbackStatusLabel);

        Button saveFromClipboardBtn = new Button("从剪贴板保存为升级手册");
        saveFromClipboardBtn.getStyleClass().add("secondary-button");
        saveFromClipboardBtn.setMinWidth(Region.USE_PREF_SIZE);
        saveFromClipboardBtn.setOnAction(e -> saveManualFromClipboard());

        saveManualBtn.getStyleClass().add("primary-button");
        saveManualBtn.setMinWidth(Region.USE_PREF_SIZE);
        saveManualBtn.setDisable(true);
        saveManualBtn.setOnAction(e -> {
            if (onSaveAsManual == null) return;
            if (lastAnswer != null) {
                String validationNote = lastAnswer.citationValidation().toMetadataNote();
                boolean requireDraftOnly = !lastAnswer.canSaveAsVerified();
                int citationCount = lastAnswer.citations() == null ? 0 : lastAnswer.citations().size();
                onSaveAsManual.accept(lastAnswer.question(), lastAnswer.answerMarkdown(),
                        validationNote, requireDraftOnly, citationCount);
            } else if (lastStandaloneMarkdown != null) {
                onSaveAsManual.accept(lastStandaloneQuestion, lastStandaloneMarkdown,
                        "[来源：目录扫描/独立整理，默认保存为草稿]", true, 0);
            }
        });

        HBox footer = new HBox(8, saveFromClipboardBtn, saveManualBtn);
        footer.setAlignment(Pos.CENTER_RIGHT);

        card.getChildren().addAll(lbl, modeBannerBox, scroll, feedbackBar, footer);
        return card;
    }

    private VBox buildCitationCard() {
        VBox card = new VBox(8);
        card.getStyleClass().add("card");

        Label lbl = new Label("引用来源（点击打开对应手册）");
        lbl.getStyleClass().add("section-title");

        ScrollPane scroll = new ScrollPane(citationsBox);
        scroll.setFitToWidth(true);
        scroll.setStyle("-fx-background-color: transparent;");
        VBox.setVgrow(scroll, Priority.ALWAYS);

        Label emptyHint = new Label("提问命中本地升级手册后，将在此处列出可跳转的引用来源。");
        emptyHint.getStyleClass().add("muted-text");
        emptyHint.setWrapText(true);
        citationsBox.getChildren().add(emptyHint);

        card.getChildren().addAll(lbl, scroll);
        return card;
    }

    private final java.util.concurrent.atomic.AtomicLong refreshSeq = new java.util.concurrent.atomic.AtomicLong(0);

    public void refreshProviders() {
        updateScanButtonState();
        long seq = refreshSeq.incrementAndGet();
        ctx.getBackgroundExecutor().submit(() -> {
            List<AiProviderProfile> chatProviders = ctx.getAiProviderService().listProviders().stream()
                    .filter(AiProviderProfile::isChatEnabled)
                    .toList();
            Optional<AiProviderProfile> activeChat = ctx.getAiProviderService().getActiveChatProvider();
            String embInfo = ctx.getAiProviderService().getActiveEmbeddingProvider()
                    .map(p -> "向量服务：" + p.getName() + " / " + p.getEmbeddingModel())
                    .orElse("向量服务：未启用（将使用关键词检索）");
            int missedCount = ctx.getRagService().listMissedQueries(100).size();

            Platform.runLater(() -> {
                if (refreshSeq.get() != seq) return;
                updatingCombo = true;
                try {
                    chatProviderCombo.setItems(FXCollections.observableArrayList(chatProviders));
                    activeChat.ifPresent(active -> {
                        for (AiProviderProfile p : chatProviders) {
                            if (p.getId().equals(active.getId())) {
                                chatProviderCombo.setValue(p);
                                break;
                            }
                        }
                    });
                    modelSummaryLabel.setText(embInfo);
                    updateMissedQueriesButtonText(missedCount);
                } finally {
                    updatingCombo = false;
                }
            });
        });
    }

    private void updateModelSummary() {
        ctx.getBackgroundExecutor().submit(() -> {
            String embInfo = ctx.getAiProviderService().getActiveEmbeddingProvider()
                    .map(p -> "向量服务：" + p.getName() + " / " + p.getEmbeddingModel())
                    .orElse("向量服务：未启用（将使用关键词检索）");
            Platform.runLater(() -> modelSummaryLabel.setText(embInfo));
        });
    }

    private void submitQuestion(boolean allowGeneralAdvice, boolean includeDrafts, boolean includeOutdated) {
        String q = questionArea.getText().trim();
        if (q.isEmpty()) {
            UiDialogs.showError(getWindow(), "请输入问题", "请先输入您想查询的升级问题。", null);
            return;
        }

        List<ConversationTurn> historyToSend = (continuingConversation && !conversationHistory.isEmpty())
                ? List.copyOf(conversationHistory)
                : List.of();

        RagQueryRequest req = new RagQueryRequest(
                q,
                appFilterField.getText().trim(),
                serverFilterField.getText().trim(),
                versionFilterField.getText().trim(),
                allowGeneralAdvice,
                includeDrafts,
                includeOutdated,
                historyToSend
        );

        String busyTip = allowGeneralAdvice
                ? "正在请求模型通用建议..."
                : (historyToSend.isEmpty() ? "正在检索本机知识库并生成回答..."
                : "正在结合前文上下文（" + historyToSend.size() + " 轮）检索本机知识库并生成追问回答...");
        setBusy(true, busyTip);
        activeFuture = ctx.getBackgroundExecutor().submit(() -> {
            try {
                RagAnswer ans = ctx.getRagService().ask(req);
                int missedCount = ctx.getRagService().listMissedQueries(100).size();
                Platform.runLater(() -> {
                    setBusy(false, "完成 — 聊天：" + ans.chatProviderName() + " (" + ans.chatModelName() + ")");
                    renderAnswer(ans);
                    updateMissedQueriesButtonText(missedCount);
                });
            } catch (AiException e) {
                Platform.runLater(() -> {
                    setBusy(false, "请求失败：" + e.getUserMessage());
                    UiDialogs.showError(getWindow(), "AI 请求失败", e.getUserMessage(), e.getTechnicalDetail());
                });
            } catch (Exception e) {
                Platform.runLater(() -> {
                    setBusy(false, "请求失败：" + e.getMessage());
                    UiDialogs.showError(getWindow(), "AI 请求失败", e.getMessage(), e.toString());
                });
            }
        });
    }

    private void handleFollowUpAction() {
        if (conversationHistory.isEmpty()) return;
        continuingConversation = true;
        refreshConversationContextBanner();
        String typed = questionArea.getText() == null ? "" : questionArea.getText().trim();
        String lastQ = lastAnswer == null ? "" : lastAnswer.question();
        if (!typed.isEmpty() && !typed.equals(lastQ)) {
            submitQuestion(false, includeDraftsCheck.isSelected(), includeOutdatedCheck.isSelected());
        } else {
            questionArea.clear();
            questionArea.setPromptText("输入追问内容（正在继续当前上下文，保留完整命令代码块并遵守当前状态策略）...");
            questionArea.requestFocus();
            statusLabel.setText("已进入追问模式：输入问题后按“发送提问”或“继续追问”，点“新话题”可清除上下文。");
        }
    }

    private void startNewTopic() {
        conversationHistory.clear();
        continuingConversation = false;
        refreshConversationContextBanner();
        questionArea.clear();
        questionArea.setPromptText("输入升级问题，例如：如何把订单服务升级到 2.4.0？（对话仅在当前会话保留，不会自动写入知识库）");
        questionArea.requestFocus();
        statusLabel.setText("已开启新话题，当前提问不会携带之前的对话上下文。");
    }

    private void refreshConversationContextBanner() {
        boolean active = continuingConversation && !conversationHistory.isEmpty();
        conversationContextBanner.setVisible(active);
        conversationContextBanner.setManaged(active);
        followUpBtn.setDisable(conversationHistory.isEmpty() || sendBtn.isDisabled());
        if (active) {
            String firstQ = conversationHistory.get(0).question();
            String topicPreview = firstQ.length() > 30 ? firstQ.substring(0, 30) + "..." : firstQ;
            conversationContextLabel.setText("正在继续当前问答上下文（主题：“" + topicPreview + "” · 已包含 "
                    + conversationHistory.size() + " 轮对话 · 保留原始问题与完整命令块，仍严格遵守当前知识状态与引用校验策略）");
        }
    }

    private void updateMissedQueriesButtonText(int count) {
        missedQueriesBtn.setText(count > 0 ? "未命中问题 (" + count + ")" : "未命中问题");
    }

    private void setFeedbackControlsEnabled(boolean enabled) {
        for (Button b : feedbackButtons) {
            b.setDisable(!enabled);
        }
    }

    private void recordLocalFeedback(FeedbackType type) {
        if (lastAnswer == null) return;
        String comment = "";
        if (type == FeedbackType.OTHER) {
            TextInputDialog dlg = new TextInputDialog();
            dlg.initOwner(getWindow());
            UiDialogs.applyTheme(dlg.getDialogPane());
            dlg.setTitle("其他本地反馈");
            dlg.setHeaderText("记录对本次回答的改进说明（仅保存于本机 SQLite，绝不上传）");
            dlg.setContentText("反馈说明：");
            Optional<String> input = dlg.showAndWait();
            if (input.isEmpty()) return;
            comment = input.get().trim();
        }
        final String finalComment = comment;
        final RagAnswer targetAnswer = lastAnswer;
        ctx.getBackgroundExecutor().submit(() -> {
            try {
                ctx.getRagService().submitFeedback(targetAnswer, type, finalComment);
                Platform.runLater(() -> feedbackStatusLabel.setText("✓ 已记录本机反馈：" + type.getDisplayName()));
            } catch (Exception ex) {
                Platform.runLater(() -> UiDialogs.showError(getWindow(), "记录反馈失败", ex.getMessage(), ex.toString()));
            }
        });
    }

    private void exportLocalFeedback() {
        FileChooser chooser = new FileChooser();
        chooser.setTitle("导出本机问答反馈记录 (Markdown)");
        chooser.setInitialFileName("servermanage-rag-feedback-"
                + DateTimeFormatter.ofPattern("yyyyMMdd-HHmm").withZone(ZoneId.systemDefault()).format(Instant.now()) + ".md");
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("Markdown 文件 (*.md)", "*.md"));
        File file = chooser.showSaveDialog(getWindow());
        if (file == null) return;
        ctx.getBackgroundExecutor().submit(() -> {
            try {
                int count = ctx.getRagService().exportLocalFeedback(file.toPath());
                Platform.runLater(() -> UiDialogs.showInfo(getWindow(), "本地反馈已导出",
                        "已导出 " + count + " 条本机反馈记录", file.getAbsolutePath()));
            } catch (Exception ex) {
                Platform.runLater(() -> UiDialogs.showError(getWindow(), "导出反馈失败", ex.getMessage(), ex.toString()));
            }
        });
    }

    private void showMissedQueriesDialog() {
        List<RagMissedQueryRecord> missed = ctx.getRagService().listMissedQueries(100);
        Dialog<Void> dialog = new Dialog<>();
        dialog.initOwner(getWindow());
        UiDialogs.applyTheme(dialog.getDialogPane());
        dialog.setTitle("未命中问题列表（仅本机记录）");
        dialog.setHeaderText("共 " + missed.size() + " 条未命中已验证知识的问题，可直接转化为升级手册草稿");
        dialog.getDialogPane().getButtonTypes().setAll(ButtonType.CLOSE);

        VBox content = new VBox(10);
        content.setPadding(new Insets(10));
        content.setPrefWidth(680);
        content.setPrefHeight(420);

        ListView<RagMissedQueryRecord> list = new ListView<>(FXCollections.observableArrayList(missed));
        list.setPlaceholder(new Label("当前没有待补充的未命中问题。"));
        list.setCellFactory(lv -> new ListCell<>() {
            @Override
            protected void updateItem(RagMissedQueryRecord item, boolean empty) {
                super.updateItem(item, empty);
                if (empty || item == null) {
                    setText(null);
                } else {
                    StringBuilder filters = new StringBuilder();
                    if (!item.appFilter().isBlank()) filters.append(" 应用:").append(item.appFilter());
                    if (!item.serverFilter().isBlank()) filters.append(" 服务器:").append(item.serverFilter());
                    if (!item.versionFilter().isBlank()) filters.append(" 版本:").append(item.versionFilter());
                    String t = item.lastAskedAt() == null ? "-" : TIME_FMT.format(item.lastAskedAt());
                    setText(item.question() + "\n未命中 " + item.hitCount() + " 次 · 最近提问：" + t
                            + (filters.isEmpty() ? "" : " ·" + filters));
                }
            }
        });
        VBox.setVgrow(list, Priority.ALWAYS);

        Button createDraftBtn = new Button("以此新建手册草稿");
        createDraftBtn.getStyleClass().add("primary-button");
        createDraftBtn.setMinWidth(Region.USE_PREF_SIZE);
        createDraftBtn.setDisable(true);

        Button resolveBtn = new Button("标记已处理");
        resolveBtn.getStyleClass().add("secondary-button");
        resolveBtn.setMinWidth(Region.USE_PREF_SIZE);
        resolveBtn.setDisable(true);

        list.getSelectionModel().selectedItemProperty().addListener((obs, o, sel) -> {
            createDraftBtn.setDisable(sel == null);
            resolveBtn.setDisable(sel == null);
        });

        createDraftBtn.setOnAction(e -> {
            RagMissedQueryRecord sel = list.getSelectionModel().getSelectedItem();
            if (sel == null) return;
            ctx.getRagService().markMissedQueryResolved(sel.id(), "DRAFT_STARTED");
            updateMissedQueriesButtonText(ctx.getRagService().listMissedQueries(100).size());
            dialog.close();
            if (onSaveAsManual != null) {
                String template = UpgradeTemplate.blankTemplate();
                onSaveAsManual.accept(sel.question(), template,
                        "[来源：未命中问题补充 · 累计提问 " + sel.hitCount() + " 次]", true, 0);
            }
        });

        resolveBtn.setOnAction(e -> {
            RagMissedQueryRecord sel = list.getSelectionModel().getSelectedItem();
            if (sel == null) return;
            ctx.getRagService().markMissedQueryResolved(sel.id(), "DISMISSED");
            List<RagMissedQueryRecord> remaining = ctx.getRagService().listMissedQueries(100);
            list.getItems().setAll(remaining);
            updateMissedQueriesButtonText(remaining.size());
        });

        HBox bar = new HBox(8, createDraftBtn, resolveBtn);
        bar.setAlignment(Pos.CENTER_LEFT);
        content.getChildren().addAll(list, bar);
        dialog.getDialogPane().setContent(content);
        dialog.setResizable(true);
        dialog.showAndWait();
    }

    private void renderAnswer(RagAnswer ans) {
        this.lastAnswer = ans;
        feedbackStatusLabel.setText("");
        setFeedbackControlsEnabled(ans != null);
        if (ans != null && ans.searchMode() != RagSearchMode.NO_KNOWLEDGE) {
            conversationHistory.add(ConversationTurn.fromAnswer(ans));
            continuingConversation = true;
            refreshConversationContextBanner();
        }
        modeBannerBox.getChildren().clear();
        citationsBox.getChildren().clear();

        if (ans.searchMode() == RagSearchMode.NO_KNOWLEDGE) {
            VBox warnBox = new VBox(8);
            warnBox.getStyleClass().add("banner-warning");

            List<Citation> draftHits = ans.hiddenDraftCandidates();
            List<Citation> outdatedHits = ans.hiddenOutdatedCandidates();
            String bannerText;
            if (!draftHits.isEmpty()) {
                bannerText = "⚠ 未检索到已验证知识：发现 " + draftHits.size() + " 篇相关草稿（未经人工确认，默认不作为已验证依据）。";
            } else if (!outdatedHits.isEmpty()) {
                bannerText = "⚠ 未检索到已验证知识：仅发现 " + outdatedHits.size() + " 篇已过时记录，建议先人工复核后再使用。";
            } else {
                bannerText = "⚠ 未检索到已验证知识：本机知识库中没有与此问题相关的已验证记录，不会伪造引用。";
            }
            Label msg = new Label(bannerText);
            msg.setWrapText(true);
            msg.getStyleClass().add("warning-strong-text");

            HBox actionRow = new HBox(8);
            actionRow.setAlignment(Pos.CENTER_LEFT);
            if (!draftHits.isEmpty()) {
                Button viewDraftBtn = new Button("查看草稿");
                viewDraftBtn.getStyleClass().add("secondary-button");
                viewDraftBtn.setOnAction(e -> {
                    if (onOpenEntryById != null) {
                        onOpenEntryById.accept(draftHits.get(0).entryId());
                    }
                });
                Button continueDraftBtn = new Button("以草稿为参考继续");
                continueDraftBtn.getStyleClass().add("primary-button");
                continueDraftBtn.setOnAction(e -> {
                    includeDraftsCheck.setSelected(true);
                    submitQuestion(false, true, includeOutdatedCheck.isSelected());
                });
                actionRow.getChildren().addAll(viewDraftBtn, continueDraftBtn);
            }
            if (!outdatedHits.isEmpty()) {
                Button viewOutdatedBtn = new Button("查看已过时记录");
                viewOutdatedBtn.getStyleClass().add("secondary-button");
                viewOutdatedBtn.setOnAction(e -> {
                    if (onOpenEntryById != null) {
                        onOpenEntryById.accept(outdatedHits.get(0).entryId());
                    }
                });
                Button continueOutdatedBtn = new Button("包含已过时继续");
                continueOutdatedBtn.getStyleClass().add("secondary-button");
                continueOutdatedBtn.setOnAction(e -> {
                    includeOutdatedCheck.setSelected(true);
                    submitQuestion(false, includeDraftsCheck.isSelected(), true);
                });
                actionRow.getChildren().addAll(viewOutdatedBtn, continueOutdatedBtn);
            }
            Button askGeneralBtn = new Button("确认切换为“模型通用建议”");
            askGeneralBtn.getStyleClass().add("secondary-button");
            askGeneralBtn.setOnAction(e -> submitQuestion(true, includeDraftsCheck.isSelected(), includeOutdatedCheck.isSelected()));
            actionRow.getChildren().add(askGeneralBtn);

            warnBox.getChildren().addAll(msg, actionRow);
            modeBannerBox.getChildren().add(warnBox);
            saveManualBtn.setText("保存为升级手册");
            saveManualBtn.setDisable(true);
        } else if (ans.searchMode() == RagSearchMode.GENERAL_ADVICE) {
            HBox warnBox = new HBox(8);
            warnBox.getStyleClass().add("banner-warning");
            warnBox.setAlignment(Pos.CENTER_LEFT);
            Label badge = new Label("未经本机知识库验证");
            badge.getStyleClass().addAll("badge", "badge-warning");
            Label msg = new Label("当前为模型通用建议，无本机手册引用。操作验证后可先保存为草稿手册。");
            msg.setWrapText(true);
            warnBox.getChildren().addAll(badge, msg);
            modeBannerBox.getChildren().add(warnBox);
            saveManualBtn.setText("保存为草稿手册");
            saveManualBtn.setDisable(false);
        } else {
            // 1. Outdated knowledge strong persistent alert
            if (ans.includesOutdatedKnowledge()) {
                HBox outdatedBox = new HBox(8);
                outdatedBox.getStyleClass().add("banner-danger");
                outdatedBox.setAlignment(Pos.CENTER_LEFT);
                Label ob = new Label("⚠ 包含已过时知识");
                ob.getStyleClass().addAll("badge", "badge-error");
                Label om = new Label("本次回答参考了已标记为“已过时”的手册内容，请先在测试环境核实命令与路径后再使用。");
                om.setWrapText(true);
                outdatedBox.getChildren().addAll(ob, om);
                modeBannerBox.getChildren().add(outdatedBox);
            }

            // 2. Deterministic citation validation alert (independent banner on failure / missing)
            CitationValidationResult val = ans.citationValidation();
            if (val.status() == CitationValidationStatus.INVALID_REFERENCE) {
                HBox citeWarn = new HBox(8);
                citeWarn.getStyleClass().add("banner-danger");
                citeWarn.setAlignment(Pos.CENTER_LEFT);
                Label cb = new Label("引用校验失败");
                cb.getStyleClass().addAll("badge", "badge-error");
                Label cm = new Label(String.join(" ", val.warnings()));
                cm.setWrapText(true);
                citeWarn.getChildren().addAll(cb, cm);
                modeBannerBox.getChildren().add(citeWarn);
            } else if (val.status() == CitationValidationStatus.NO_CITATIONS) {
                HBox citeWarn = new HBox(8);
                citeWarn.getStyleClass().add("banner-warning");
                citeWarn.setAlignment(Pos.CENTER_LEFT);
                Label cb = new Label("正文未提供知识库引用");
                cb.getStyleClass().addAll("badge", "badge-warning");
                Label cm = new Label(String.join(" ", val.warnings()));
                cm.setWrapText(true);
                citeWarn.getChildren().addAll(cb, cm);
                modeBannerBox.getChildren().add(citeWarn);
            } else if (val.status() == CitationValidationStatus.INCOMPLETE_CITATIONS) {
                HBox citeWarn = new HBox(8);
                citeWarn.getStyleClass().add("banner-warning");
                citeWarn.setAlignment(Pos.CENTER_LEFT);
                Label cb = new Label("引用不完整（非已验证依据）");
                cb.getStyleClass().addAll("badge", "badge-warning");
                Label cm = new Label("缺失引用的关键章节：" + String.join("、", val.missingReferenceSections())
                        + "。不可标为已验证依据，仅允许保存为草稿。");
                cm.setWrapText(true);
                citeWarn.getChildren().addAll(cb, cm);
                modeBannerBox.getChildren().add(citeWarn);
            }

            // 3. Primary status banner — ONLY verified when verifiedKnowledgeUsed == true
            HBox statusBox = new HBox(8);
            statusBox.setAlignment(Pos.CENTER_LEFT);
            Label badge;
            if (ans.verifiedKnowledgeUsed()) {
                statusBox.getStyleClass().add(ans.searchMode() == RagSearchMode.HYBRID ? "banner-verified" : "banner-info");
                badge = new Label(ans.searchMode() == RagSearchMode.HYBRID
                        ? "本机已验证知识 · 混合检索"
                        : "本机已验证知识 · 关键词检索");
                badge.getStyleClass().addAll("badge", ans.searchMode() == RagSearchMode.HYBRID ? "badge-connected" : "badge-verified");
            } else if (val.status() == CitationValidationStatus.INCOMPLETE_CITATIONS) {
                statusBox.getStyleClass().add("banner-warning");
                badge = new Label("引用不完整（非已验证依据）");
                badge.getStyleClass().addAll("badge", "badge-warning");
            } else if (ans.includesDraftKnowledge()) {
                statusBox.getStyleClass().add("banner-warning");
                badge = new Label("未验证草稿参考（非已验证依据）");
                badge.getStyleClass().addAll("badge", "badge-warning");
            } else {
                statusBox.getStyleClass().add("banner-warning");
                badge = new Label("引用待核实（非已验证依据）");
                badge.getStyleClass().addAll("badge", "badge-warning");
            }
            Label msg = new Label((ans.noticeBanner() != null && !ans.noticeBanner().isBlank())
                    ? ans.noticeBanner()
                    : "已基于本机检索分块生成回答，右侧可查看各来源真实状态。");
            msg.setWrapText(true);
            statusBox.getChildren().addAll(badge, msg);
            modeBannerBox.getChildren().add(statusBox);

            // 4. Optional reminder when explicit general-advice sections exist alongside VALID citations
            if (val.isValid() && !val.explicitGeneralAdviceSections().isEmpty()) {
                HBox secHint = new HBox(8);
                secHint.getStyleClass().add("banner-warning");
                secHint.setAlignment(Pos.CENTER_LEFT);
                Label sb = new Label("含显式通用建议");
                sb.getStyleClass().addAll("badge", "badge-warning");
                Label sm = new Label("以下章节为显式标注的通用建议（未经本机知识库验证），请重点核对："
                        + String.join("、", val.explicitGeneralAdviceSections()));
                sm.setWrapText(true);
                secHint.getChildren().addAll(sb, sm);
                modeBannerBox.getChildren().add(secHint);
            }

            saveManualBtn.setText(ans.canSaveAsVerified() ? "保存为升级手册" : "保存为草稿手册");
            saveManualBtn.setDisable(false);
        }

        answerView.setMarkdown(ans.answerMarkdown());

        if (ans.citations().isEmpty()) {
            if (!ans.hiddenDraftCandidates().isEmpty() || !ans.hiddenOutdatedCandidates().isEmpty()) {
                Label hdr = new Label("默认未参与回答的相关记录（点击可直接打开核对）：");
                hdr.getStyleClass().add("muted-text");
                hdr.setWrapText(true);
                citationsBox.getChildren().add(hdr);
                for (Citation c : ans.hiddenDraftCandidates()) {
                    citationsBox.getChildren().add(buildCitationCard(c, 0, false));
                }
                for (Citation c : ans.hiddenOutdatedCandidates()) {
                    citationsBox.getChildren().add(buildCitationCard(c, 0, false));
                }
            } else {
                Label none = new Label(ans.generalAdviceOnly()
                        ? "无本机引用（当前为模型通用建议）"
                        : "未命中任何本机已验证升级手册");
                none.getStyleClass().add("muted-text");
                citationsBox.getChildren().add(none);
            }
        } else {
            Set<Integer> citedNums = new HashSet<>(ans.citationValidation().validReferenceNumbers());
            for (int i = 0; i < ans.citations().size(); i++) {
                Citation c = ans.citations().get(i);
                int refIndex = i + 1;
                citationsBox.getChildren().add(buildCitationCard(c, refIndex, citedNums.contains(refIndex)));
            }
        }
    }

    private VBox buildCitationCard(Citation c, int refIndex, boolean citedInBody) {
        VBox card = new VBox(5);
        card.getStyleClass().add("citation-card");

        HBox topRow = new HBox(6);
        topRow.setAlignment(Pos.CENTER_LEFT);
        String prefix = refIndex > 0 ? "[REF-" + refIndex + "] " : "";
        Label titleLbl = new Label(prefix + c.entryTitle());
        titleLbl.getStyleClass().add("citation-title");
        titleLbl.setWrapText(true);
        HBox.setHgrow(titleLbl, Priority.ALWAYS);

        Label statusBadge = new Label(formatCitationStatusLabel(c.entryStatus()));
        statusBadge.getStyleClass().addAll("badge", statusBadgeStyleClass(c.entryStatus()));
        statusBadge.setMinWidth(Region.USE_PREF_SIZE);
        topRow.getChildren().addAll(titleLbl, statusBadge);

        String citedTag = refIndex > 0 ? (citedInBody ? "  |  ✓ 正文已引用" : "  |  未在正文直接引用") : "";
        Label metaLbl = new Label("应用：" + c.appName()
                + "  |  章节：" + c.sectionTitle()
                + citedTag);
        metaLbl.getStyleClass().add("muted-text");
        metaLbl.setWrapText(true);

        String snippet = c.snippet().length() > 140 ? c.snippet().substring(0, 140) + "..." : c.snippet();
        Label snippetLbl = new Label(snippet);
        snippetLbl.setWrapText(true);
        snippetLbl.getStyleClass().add("citation-snippet");

        card.getChildren().addAll(topRow, metaLbl, snippetLbl);
        card.setOnMouseClicked(e -> {
            if (onOpenEntryById != null) {
                onOpenEntryById.accept(c.entryId());
            }
        });
        return card;
    }

    private String formatCitationStatusLabel(KnowledgeStatus status) {
        if (status == null) return "未知";
        return switch (status) {
            case VERIFIED -> "已验证";
            case DRAFT -> "未验证草稿";
            case OUTDATED -> "已过时";
            case ARCHIVED -> "已归档";
        };
    }

    private String statusBadgeStyleClass(KnowledgeStatus status) {
        if (status == null) return "badge-disconnected";
        return switch (status) {
            case VERIFIED -> "badge-connected";
            case DRAFT -> "badge-warning";
            case OUTDATED -> "badge-error";
            case ARCHIVED -> "badge-disconnected";
        };
    }

    private void setBusy(boolean busy, String message) {
        sendBtn.setDisable(busy);
        followUpBtn.setDisable(busy || conversationHistory.isEmpty());
        scanServerBtn.setDisable(busy || !ctx.getServerConnectionService().isConnected());
        cancelBtn.setDisable(!busy);
        updateGeminiContextButtonState();
        statusLabel.setText(message);
    }

    private void updateScanButtonState() {
        ServerProfile srv = ctx.getServerConnectionService().getActiveServer();
        boolean connected = ctx.getServerConnectionService().isConnected() && srv != null;
        if (connected) {
            scanServerBtn.setText("扫描 [" + srv.getName() + "] 目录并整理入库");
            scanServerBtn.setDisable(sendBtn.isDisabled());
        } else {
            scanServerBtn.setText("扫描当前服务器目录并入库（未连接）");
            scanServerBtn.setDisable(true);
        }
    }

    private void openServerDirectoryScanDialog() {
        ServerProfile srv = ctx.getServerConnectionService().getActiveServer();
        if (!ctx.getServerConnectionService().isConnected() || srv == null) {
            UiDialogs.showError(getWindow(), "未连接服务器", "请先在“服务器”页面连接目标 Linux 服务器。", null);
            return;
        }

        Dialog<ServerDirectoryDiscoveryService.ScanRequest> dialog = new Dialog<>();
        dialog.initOwner(getWindow());
        UiDialogs.applyTheme(dialog.getDialogPane());
        dialog.setTitle("扫描服务器目录并自动整理作用");
        dialog.setHeaderText("目标服务器：[" + srv.getName() + "]（" + srv.getUsername() + "@" + srv.getHost() + "）");

        ButtonType startBtn = new ButtonType("开始扫描并整理", ButtonBar.ButtonData.OK_DONE);
        ButtonType closeBtn = new ButtonType("取消", ButtonBar.ButtonData.CANCEL_CLOSE);
        dialog.getDialogPane().getButtonTypes().setAll(startBtn, closeBtn);

        VBox content = new VBox(10);
        content.setPadding(new Insets(10));
        content.setPrefWidth(480);

        String defaultPath = ctx.getServerConnectionService().getCurrentRemoteDir();
        if (defaultPath == null || defaultPath.isBlank()) {
            defaultPath = "/";
        }
        TextField rootPathField = new TextField(defaultPath);
        rootPathField.setPromptText("例如：/opt 或 /home/deploy 或 /");

        Spinner<Integer> depthSpinner = new Spinner<>(1, 5, 3);
        depthSpinner.setEditable(true);
        depthSpinner.setPrefWidth(90);

        TextField appCategoryField = new TextField("服务器目录总览");
        appCategoryField.setPromptText("知识条目归属应用/分类名");

        CheckBox autoSaveCheck = new CheckBox("整理完成后自动保存到知识库（草稿状态，自动打上标签：" + srv.getName() + "）");
        autoSaveCheck.setSelected(true);
        autoSaveCheck.setWrapText(true);

        GridPane grid = new GridPane();
        grid.setHgap(8);
        grid.setVgap(8);
        grid.add(new Label("起始扫描路径："), 0, 0);
        grid.add(rootPathField, 1, 0);
        grid.add(new Label("扫描目录深度："), 0, 1);
        grid.add(depthSpinner, 1, 1);
        grid.add(new Label("知识分类名称："), 0, 2);
        grid.add(appCategoryField, 1, 2);
        GridPane.setHgrow(rootPathField, Priority.ALWAYS);
        GridPane.setHgrow(appCategoryField, Priority.ALWAYS);

        Label privacyNote = new Label(
                "安全说明：仅通过 SFTP 只读列出所选路径下的目录名与文件名，绝不读取文件内容、密码或私钥；"
                        + "自动跳过 /proc、/sys、/dev、.git、node_modules 等噪声目录。");
        privacyNote.getStyleClass().add("muted-text");
        privacyNote.setWrapText(true);

        content.getChildren().addAll(grid, autoSaveCheck, privacyNote);
        dialog.getDialogPane().setContent(content);

        dialog.setResultConverter(btn -> {
            if (btn != startBtn) return null;
            return new ServerDirectoryDiscoveryService.ScanRequest(
                    rootPathField.getText().trim().isEmpty() ? "/" : rootPathField.getText().trim(),
                    depthSpinner.getValue(),
                    30,
                    220,
                    appCategoryField.getText().trim(),
                    autoSaveCheck.isSelected()
            );
        });

        Optional<ServerDirectoryDiscoveryService.ScanRequest> opt = dialog.showAndWait();
        opt.ifPresent(this::runServerDirectoryDiscovery);
    }

    private void runServerDirectoryDiscovery(ServerDirectoryDiscoveryService.ScanRequest req) {
        AtomicBoolean cancelFlag = new AtomicBoolean(false);
        this.activeCancelFlag = cancelFlag;
        setBusy(true, "准备扫描服务器目录 " + req.rootPath() + " ...");

        activeFuture = ctx.getBackgroundExecutor().submit(() -> {
            try {
                ServerDirectoryDiscoveryService.DiscoveryResult res =
                        ctx.getServerDirectoryDiscoveryService().scanAndOrganize(
                                req,
                                cancelFlag,
                                msg -> Platform.runLater(() -> statusLabel.setText(msg)));
                Platform.runLater(() -> {
                    setBusy(false, "目录整理完成（" + res.chatProviderName() + " / " + res.chatModelName() + "）");
                    renderDirectoryDiscoveryResult(res);
                });
            } catch (CancellationException e) {
                Platform.runLater(() -> setBusy(false, "已取消服务器目录扫描。"));
            } catch (AiException e) {
                Platform.runLater(() -> {
                    setBusy(false, "AI 整理失败：" + e.getUserMessage());
                    UiDialogs.showError(getWindow(), "AI 目录整理失败", e.getUserMessage(), e.getTechnicalDetail());
                });
            } catch (SftpException e) {
                Platform.runLater(() -> {
                    setBusy(false, "SFTP 扫描失败：" + e.getUserMessage());
                    UiDialogs.showError(getWindow(), "SFTP 目录扫描失败", e.getUserMessage(), e.getTechnicalDetail());
                });
            } catch (Exception e) {
                Platform.runLater(() -> {
                    setBusy(false, "处理失败：" + e.getMessage());
                    UiDialogs.showError(getWindow(), "服务器目录整理失败", e.getMessage(), e.toString());
                });
            } finally {
                this.activeCancelFlag = null;
            }
        });
    }

    private void renderDirectoryDiscoveryResult(ServerDirectoryDiscoveryService.DiscoveryResult res) {
        this.lastAnswer = null;
        setFeedbackControlsEnabled(false);
        feedbackStatusLabel.setText("");
        this.lastStandaloneQuestion = "[" + res.snapshot().serverName() + "] 目录结构整理 (" + res.snapshot().rootPath() + ")";
        this.lastStandaloneMarkdown = res.markdownContent();

        modeBannerBox.getChildren().clear();
        citationsBox.getChildren().clear();

        HBox banner = new HBox(8);
        banner.getStyleClass().add(res.savedToKnowledgeBase() ? "banner-verified" : "banner-info");
        banner.setAlignment(Pos.CENTER_LEFT);
        Label badge = new Label(res.savedToKnowledgeBase() ? "已自动入库 · 标签：" + res.snapshot().serverName() : "目录扫描整理结果");
        badge.getStyleClass().addAll("badge", res.savedToKnowledgeBase() ? "badge-connected" : "badge-verified");

        String desc = "已扫描 " + res.snapshot().rootPath() + "（" + res.snapshot().scannedDirs() + " 个目录 / "
                + res.snapshot().scannedFiles() + " 个文件）";
        if (res.savedToKnowledgeBase() && res.savedEntry() != null) {
            desc += "，已保存为草稿手册并生成 " + res.chunkCount() + " 个检索分块"
                    + (res.embedded() ? "（已向量化）" : "") + "。";
            if (res.embeddingWarning() != null && !res.embeddingWarning().isBlank()) {
                desc += " " + res.embeddingWarning();
            }
        }
        Label msg = new Label(desc);
        msg.setWrapText(true);
        banner.getChildren().addAll(badge, msg);
        modeBannerBox.getChildren().add(banner);

        answerView.setMarkdown(res.markdownContent());
        saveManualBtn.setDisable(res.savedToKnowledgeBase());

        if (res.savedToKnowledgeBase() && res.savedEntry() != null) {
            KnowledgeEntry entry = res.savedEntry();
            VBox card = new VBox(5);
            card.getStyleClass().add("citation-card");

            Label titleLbl = new Label("[已入库手册] " + entry.getTitle());
            titleLbl.getStyleClass().add("citation-title");
            titleLbl.setWrapText(true);

            Label metaLbl = new Label("服务器标签：" + String.join(", ", entry.getServerTags())
                    + "  |  分类：" + entry.getAppName()
                    + "  |  状态：" + entry.getStatus().getDisplayName());
            metaLbl.getStyleClass().add("muted-text");
            metaLbl.setWrapText(true);

            Label tipLbl = new Label("点击此卡片立即在“知识库”页面打开、核对并编辑该目录文档。");
            tipLbl.setWrapText(true);
            tipLbl.getStyleClass().add("citation-snippet");

            card.getChildren().addAll(titleLbl, metaLbl, tipLbl);
            card.setOnMouseClicked(e -> {
                if (onOpenEntryById != null) {
                    onOpenEntryById.accept(entry.getId());
                }
            });
            citationsBox.getChildren().add(card);
        } else {
            Label hint = new Label("本次仅生成预览，未自动保存；可点击下方“保存为升级手册”手动入库。");
            hint.getStyleClass().add("muted-text");
            hint.setWrapText(true);
            citationsBox.getChildren().add(hint);
        }
    }

    private void updateGeminiContextButtonState() {
        boolean hasQuestion = questionArea.getText() != null && !questionArea.getText().trim().isEmpty();
        boolean busy = sendBtn.isDisabled();
        openGeminiContextBtn.setDisable(!hasQuestion || busy);
        openGeminiContextBtn.setTooltip(new Tooltip(hasQuestion
                ? "检索本机知识库并将上下文复制到剪贴板，然后打开 Gemini 独立窗口供您手动粘贴提问"
                : "请先在上方输入问题，再使用“带知识库上下文打开 Gemini”（或点击右侧“仅打开 Gemini”）"));
    }

    private void openPlainGeminiWindow() {
        statusLabel.setText("正在通过独立应用窗口打开 Gemini 网页版...");
        ctx.getBackgroundExecutor().submit(() -> {
            ChromeAppLauncher.LaunchResult res = ctx.getChromeAppLauncher().openGeminiAppWindow();
            Platform.runLater(() -> {
                statusLabel.setText(res.message());
                if (!res.success()) {
                    UiDialogs.showError(getWindow(), "打开 Gemini 失败", res.message(), null);
                }
            });
        });
    }

    private void openGeminiWithKnowledgeContext() {
        String q = questionArea.getText() == null ? "" : questionArea.getText().trim();
        if (q.isEmpty()) {
            updateGeminiContextButtonState();
            return;
        }

        boolean confirmed = UiDialogs.showConfirm(
                getWindow(),
                "确认复制知识库上下文到剪贴板",
                "即将检索本机知识库并将提问上下文复制到系统剪贴板",
                "安全与隐私提示：\n"
                        + "1. 检索到的本机知识库片段与您的问题将被写入系统剪贴板。\n"
                        + "2. 应用仅负责打开 Gemini 网页窗口，绝不自动粘贴或自动提交。\n"
                        + "3. 当您在网页中按 Ctrl+V 粘贴并发送时，所粘贴内容会发送给外部网页服务，请先确认不含敏感凭据。\n\n"
                        + "确定继续准备上下文并打开 Gemini 吗？");
        if (!confirmed) {
            return;
        }

        RagQueryRequest req = new RagQueryRequest(
                q,
                appFilterField.getText().trim(),
                serverFilterField.getText().trim(),
                versionFilterField.getText().trim(),
                false,
                includeDraftsCheck.isSelected(),
                includeOutdatedCheck.isSelected()
        );

        openGeminiContextBtn.setDisable(true);
        statusLabel.setText("正在检索本机知识库并准备 Gemini 提问上下文...");

        ctx.getBackgroundExecutor().submit(() -> {
            try {
                RagService.ExternalPromptPackage pkg = ctx.getRagService().buildExternalPromptPackage(req);
                ChromeAppLauncher.LaunchResult launch = ctx.getChromeAppLauncher().openGeminiAppWindow();

                Platform.runLater(() -> {
                    updateGeminiContextButtonState();
                    ClipboardContent cc = new ClipboardContent();
                    cc.putString(pkg.promptText());
                    Clipboard.getSystemClipboard().setContent(cc);

                    renderExternalGeminiPackage(pkg, launch);
                    statusLabel.setText(pkg.noticeBanner() + " " + launch.message());
                    if (!launch.success()) {
                        UiDialogs.showError(getWindow(), "打开 Gemini 失败", launch.message(), null);
                    }
                });
            } catch (Exception e) {
                Platform.runLater(() -> {
                    updateGeminiContextButtonState();
                    statusLabel.setText("准备上下文失败：" + e.getMessage());
                    UiDialogs.showError(getWindow(), "准备知识库上下文失败", e.getMessage(), e.toString());
                });
            }
        });
    }

    private void renderExternalGeminiPackage(RagService.ExternalPromptPackage pkg,
                                             ChromeAppLauncher.LaunchResult launch) {
        this.lastAnswer = null;
        setFeedbackControlsEnabled(false);
        feedbackStatusLabel.setText("");
        this.lastStandaloneQuestion = pkg.question();
        this.lastStandaloneMarkdown = null;

        modeBannerBox.getChildren().clear();
        citationsBox.getChildren().clear();

        HBox banner = new HBox(8);
        banner.getStyleClass().add(pkg.citations().isEmpty() ? "banner-warning" : "banner-verified");
        banner.setAlignment(Pos.CENTER_LEFT);
        Label badge = new Label("已复制到剪贴板 · Gemini 独立窗口");
        badge.getStyleClass().addAll("badge", pkg.citations().isEmpty() ? "badge-warning" : "badge-connected");
        Label msg = new Label(pkg.noticeBanner() + "\n请在弹出的 Chrome Gemini 窗口中直接按 Ctrl+V 粘贴提问；获得回答后复制回答，再点击下方“从剪贴板保存为升级手册”。");
        msg.setWrapText(true);
        banner.getChildren().addAll(badge, msg);
        modeBannerBox.getChildren().add(banner);

        answerView.setMarkdown("## 已准备好的 Gemini 提问内容（已自动复制到剪贴板）\n\n" + pkg.promptText());
        saveManualBtn.setDisable(true);

        if (pkg.citations().isEmpty()) {
            Label none = new Label("未命中本机已验证升级手册（已在提示词中要求 Gemini 按通用建议输出并提示测试验证）。");
            none.getStyleClass().add("muted-text");
            none.setWrapText(true);
            citationsBox.getChildren().add(none);
        } else {
            for (int i = 0; i < pkg.citations().size(); i++) {
                citationsBox.getChildren().add(buildCitationCard(pkg.citations().get(i), i + 1, false));
            }
        }
    }

    private void saveManualFromClipboard() {
        String text = Clipboard.getSystemClipboard().getString();
        if (text == null || text.isBlank()) {
            UiDialogs.showError(getWindow(), "剪贴板为空",
                    "请先在 Gemini 网页窗口中复制满意的回答内容，再点击此按钮保存为升级手册。", null);
            return;
        }
        String q = questionArea.getText().trim();
        if (q.isEmpty()) {
            q = (lastStandaloneQuestion != null && !lastStandaloneQuestion.isBlank())
                    ? lastStandaloneQuestion
                    : "来自 Gemini 网页对话的升级记录";
        }
        if (onSaveAsManual != null) {
            onSaveAsManual.accept(q, text, "[来源：剪贴板保存，默认保存为草稿]", true, 0);
        }
    }

    private Window getWindow() {
        return getScene() == null ? null : getScene().getWindow();
    }
}
