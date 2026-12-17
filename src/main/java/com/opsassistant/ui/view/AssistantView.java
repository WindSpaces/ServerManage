package com.opsassistant.ui.view;

import com.opsassistant.app.AppContext;
import com.opsassistant.application.RagService;
import com.opsassistant.application.ServerDirectoryDiscoveryService;
import com.opsassistant.domain.ai.AiProviderProfile;
import com.opsassistant.domain.ai.Citation;
import com.opsassistant.domain.ai.RagAnswer;
import com.opsassistant.domain.ai.RagQueryRequest;
import com.opsassistant.domain.ai.RagSearchMode;
import com.opsassistant.domain.knowledge.KnowledgeEntry;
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
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Spinner;
import javafx.scene.control.SplitPane;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.Window;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

public class AssistantView extends VBox {
    private final AppContext ctx;
    private final Consumer<String> onOpenEntryById;
    private final BiConsumer<String, String> onSaveAsManual;

    private final ComboBox<AiProviderProfile> chatProviderCombo = new ComboBox<>();
    private final Label modelSummaryLabel = new Label();
    private final TextField appFilterField = new TextField();
    private final TextField serverFilterField = new TextField();
    private final TextField versionFilterField = new TextField();
    private final TextArea questionArea = new TextArea();
    private final Button scanServerBtn = new Button("扫描当前服务器目录并入库");
    private final Button openGeminiContextBtn = new Button("✦ 带知识库上下文打开 Gemini");
    private final Button sendBtn = new Button("发送提问");
    private final Button cancelBtn = new Button("取消");

    private final VBox modeBannerBox = new VBox(6);
    private final MarkdownView answerView = new MarkdownView();
    private final VBox citationsBox = new VBox(8);
    private final Button saveManualBtn = new Button("保存为升级手册");
    private final Label statusLabel = new Label();

    private RagAnswer lastAnswer;
    private String lastStandaloneQuestion;
    private String lastStandaloneMarkdown;
    private Future<?> activeFuture;
    private AtomicBoolean activeCancelFlag;
    private boolean updatingCombo = false;

    public AssistantView(AppContext ctx,
                         Consumer<String> onOpenEntryById,
                         BiConsumer<String, String> onSaveAsManual) {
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

        bar.getChildren().addAll(lbl, chatProviderCombo, spacer, modelSummaryLabel);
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

        questionArea.setPromptText("输入升级问题，例如：如何把订单服务升级到 2.4.0？（对话仅在当前会话保留，不会自动写入知识库）");
        questionArea.setPrefRowCount(3);
        questionArea.setWrapText(true);

        scanServerBtn.getStyleClass().add("secondary-button");
        scanServerBtn.setOnAction(e -> openServerDirectoryScanDialog());

        openGeminiContextBtn.getStyleClass().add("secondary-button");
        openGeminiContextBtn.setOnAction(e -> openGeminiWithKnowledgeContext());

        sendBtn.getStyleClass().add("primary-button");
        sendBtn.setOnAction(e -> submitQuestion(false));

        cancelBtn.getStyleClass().add("secondary-button");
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

        HBox actions = new HBox(8, scanServerBtn, openGeminiContextBtn, actionSpacer, sendBtn, cancelBtn);
        actions.setAlignment(Pos.CENTER_LEFT);

        card.getChildren().addAll(filters, questionArea, actions);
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

        Button saveFromClipboardBtn = new Button("从剪贴板保存为升级手册");
        saveFromClipboardBtn.getStyleClass().add("secondary-button");
        saveFromClipboardBtn.setOnAction(e -> saveManualFromClipboard());

        saveManualBtn.getStyleClass().add("primary-button");
        saveManualBtn.setDisable(true);
        saveManualBtn.setOnAction(e -> {
            if (onSaveAsManual == null) return;
            if (lastAnswer != null) {
                onSaveAsManual.accept(lastAnswer.question(), lastAnswer.answerMarkdown());
            } else if (lastStandaloneMarkdown != null) {
                onSaveAsManual.accept(lastStandaloneQuestion, lastStandaloneMarkdown);
            }
        });

        HBox footer = new HBox(8, saveFromClipboardBtn, saveManualBtn);
        footer.setAlignment(Pos.CENTER_RIGHT);

        card.getChildren().addAll(lbl, modeBannerBox, scroll, footer);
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

    private void submitQuestion(boolean allowGeneralAdvice) {
        String q = questionArea.getText().trim();
        if (q.isEmpty()) {
            UiDialogs.showError(getWindow(), "请输入问题", "请先输入您想查询的升级问题。", null);
            return;
        }

        RagQueryRequest req = new RagQueryRequest(
                q,
                appFilterField.getText().trim(),
                serverFilterField.getText().trim(),
                versionFilterField.getText().trim(),
                allowGeneralAdvice
        );

        setBusy(true, allowGeneralAdvice ? "正在请求模型通用建议..." : "正在检索本机知识库并生成回答...");
        activeFuture = ctx.getBackgroundExecutor().submit(() -> {
            try {
                RagAnswer ans = ctx.getRagService().ask(req);
                Platform.runLater(() -> {
                    setBusy(false, "完成 — 聊天：" + ans.chatProviderName() + " (" + ans.chatModelName() + ")");
                    renderAnswer(ans);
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

    private void renderAnswer(RagAnswer ans) {
        this.lastAnswer = ans;
        modeBannerBox.getChildren().clear();
        citationsBox.getChildren().clear();

        if (ans.searchMode() == RagSearchMode.NO_KNOWLEDGE) {
            VBox warnBox = new VBox(8);
            warnBox.getStyleClass().add("banner-warning");
            Label msg = new Label("⚠ 未检索到已验证知识：本机知识库中没有与此问题相关的记录，不会伪造引用。");
            msg.setWrapText(true);
            msg.getStyleClass().add("warning-strong-text");
            Button askGeneralBtn = new Button("确认切换为“模型通用建议”");
            askGeneralBtn.getStyleClass().add("secondary-button");
            askGeneralBtn.setOnAction(e -> submitQuestion(true));
            warnBox.getChildren().addAll(msg, askGeneralBtn);
            modeBannerBox.getChildren().add(warnBox);
            saveManualBtn.setDisable(true);
        } else if (ans.searchMode() == RagSearchMode.GENERAL_ADVICE) {
            HBox warnBox = new HBox(8);
            warnBox.getStyleClass().add("banner-warning");
            warnBox.setAlignment(Pos.CENTER_LEFT);
            Label badge = new Label("未经本机知识库验证");
            badge.getStyleClass().addAll("badge", "badge-warning");
            Label msg = new Label("当前为模型通用建议，无本机手册引用。操作验证后可点击下方按钮保存为个人升级手册。");
            msg.setWrapText(true);
            warnBox.getChildren().addAll(badge, msg);
            modeBannerBox.getChildren().add(warnBox);
            saveManualBtn.setDisable(false);
        } else {
            HBox okBox = new HBox(8);
            okBox.getStyleClass().add(ans.searchMode() == RagSearchMode.HYBRID ? "banner-verified" : "banner-info");
            okBox.setAlignment(Pos.CENTER_LEFT);
            Label badge = new Label(ans.searchMode() == RagSearchMode.HYBRID ? "本机知识库 · 混合检索" : "本机知识库 · 关键词检索");
            badge.getStyleClass().addAll("badge", ans.searchMode() == RagSearchMode.HYBRID ? "badge-connected" : "badge-verified");
            Label msg = new Label((ans.noticeBanner() != null && !ans.noticeBanner().isBlank())
                    ? ans.noticeBanner()
                    : "已基于本机知识库命中分块生成回答，右侧可查看并打开引用手册。");
            msg.setWrapText(true);
            okBox.getChildren().addAll(badge, msg);
            modeBannerBox.getChildren().add(okBox);
            saveManualBtn.setDisable(false);
        }

        answerView.setMarkdown(ans.answerMarkdown());

        if (ans.citations().isEmpty()) {
            Label none = new Label(ans.generalAdviceOnly()
                    ? "无本机引用（当前为模型通用建议）"
                    : "未命中任何本机升级手册");
            none.getStyleClass().add("muted-text");
            citationsBox.getChildren().add(none);
        } else {
            for (int i = 0; i < ans.citations().size(); i++) {
                Citation c = ans.citations().get(i);
                VBox card = new VBox(4);
                card.getStyleClass().add("citation-card");

                Label titleLbl = new Label("[REF-" + (i + 1) + "] [手册] " + c.entryTitle());
                titleLbl.getStyleClass().add("citation-title");
                titleLbl.setWrapText(true);

                Label metaLbl = new Label("应用：" + c.appName()
                        + "  |  章节：" + c.sectionTitle()
                        + "  |  状态：" + c.entryStatus().getDisplayName());
                metaLbl.getStyleClass().add("muted-text");
                metaLbl.setWrapText(true);

                String snippet = c.snippet().length() > 140 ? c.snippet().substring(0, 140) + "..." : c.snippet();
                Label snippetLbl = new Label(snippet);
                snippetLbl.setWrapText(true);
                snippetLbl.getStyleClass().add("citation-snippet");

                card.getChildren().addAll(titleLbl, metaLbl, snippetLbl);
                card.setOnMouseClicked(e -> {
                    if (onOpenEntryById != null) {
                        onOpenEntryById.accept(c.entryId());
                    }
                });
                citationsBox.getChildren().add(card);
            }
        }
    }

    private void setBusy(boolean busy, String message) {
        sendBtn.setDisable(busy);
        scanServerBtn.setDisable(busy || !ctx.getServerConnectionService().isConnected());
        cancelBtn.setDisable(!busy);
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

    private void openGeminiWithKnowledgeContext() {
        String q = questionArea.getText().trim();
        if (q.isEmpty()) {
            statusLabel.setText("正在通过 Chrome 独立应用窗口打开 Gemini 网页版...");
            ctx.getBackgroundExecutor().submit(() -> {
                ChromeAppLauncher.LaunchResult res = ctx.getChromeAppLauncher().openGeminiAppWindow();
                Platform.runLater(() -> {
                    statusLabel.setText(res.message());
                    if (!res.success()) {
                        UiDialogs.showError(getWindow(), "打开 Gemini 失败", res.message(), null);
                    }
                });
            });
            return;
        }

        RagQueryRequest req = new RagQueryRequest(
                q,
                appFilterField.getText().trim(),
                serverFilterField.getText().trim(),
                versionFilterField.getText().trim(),
                false
        );

        openGeminiContextBtn.setDisable(true);
        statusLabel.setText("正在检索本机知识库并准备 Gemini 提问上下文...");

        ctx.getBackgroundExecutor().submit(() -> {
            try {
                RagService.ExternalPromptPackage pkg = ctx.getRagService().buildExternalPromptPackage(req);
                ChromeAppLauncher.LaunchResult launch = ctx.getChromeAppLauncher().openGeminiAppWindow();

                Platform.runLater(() -> {
                    openGeminiContextBtn.setDisable(false);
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
                    openGeminiContextBtn.setDisable(false);
                    statusLabel.setText("准备上下文失败：" + e.getMessage());
                    UiDialogs.showError(getWindow(), "准备知识库上下文失败", e.getMessage(), e.toString());
                });
            }
        });
    }

    private void renderExternalGeminiPackage(RagService.ExternalPromptPackage pkg,
                                             ChromeAppLauncher.LaunchResult launch) {
        this.lastAnswer = null;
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
            Label none = new Label("未命中本机升级手册（已在提示词中要求 Gemini 按通用建议输出并提示测试验证）。");
            none.getStyleClass().add("muted-text");
            none.setWrapText(true);
            citationsBox.getChildren().add(none);
        } else {
            for (int i = 0; i < pkg.citations().size(); i++) {
                Citation c = pkg.citations().get(i);
                VBox card = new VBox(4);
                card.getStyleClass().add("citation-card");

                Label titleLbl = new Label("[REF-" + (i + 1) + "] [手册] " + c.entryTitle());
                titleLbl.getStyleClass().add("citation-title");
                titleLbl.setWrapText(true);

                Label metaLbl = new Label("应用：" + c.appName()
                        + "  |  章节：" + c.sectionTitle()
                        + "  |  状态：" + c.entryStatus().getDisplayName());
                metaLbl.getStyleClass().add("muted-text");
                metaLbl.setWrapText(true);

                String snippet = c.snippet().length() > 140 ? c.snippet().substring(0, 140) + "..." : c.snippet();
                Label snippetLbl = new Label(snippet);
                snippetLbl.setWrapText(true);
                snippetLbl.getStyleClass().add("citation-snippet");

                card.getChildren().addAll(titleLbl, metaLbl, snippetLbl);
                card.setOnMouseClicked(e -> {
                    if (onOpenEntryById != null) {
                        onOpenEntryById.accept(c.entryId());
                    }
                });
                citationsBox.getChildren().add(card);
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
            onSaveAsManual.accept(q, text);
        }
    }

    private Window getWindow() {
        return getScene() == null ? null : getScene().getWindow();
    }
}
