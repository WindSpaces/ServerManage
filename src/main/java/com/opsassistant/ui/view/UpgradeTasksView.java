package com.opsassistant.ui.view;

import com.opsassistant.app.AppContext;
import com.opsassistant.domain.knowledge.KnowledgeEntry;
import com.opsassistant.domain.knowledge.KnowledgeStatus;
import com.opsassistant.domain.server.ServerProfile;
import com.opsassistant.domain.transfer.UploadJobRecord;
import com.opsassistant.domain.transfer.UploadTask;
import com.opsassistant.domain.upgrade.UpgradeChecklistItem;
import com.opsassistant.domain.upgrade.UpgradeTask;
import com.opsassistant.domain.upgrade.UpgradeTaskStatus;
import com.opsassistant.ui.component.FrostedComboPopup;
import com.opsassistant.ui.component.UiDialogs;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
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
import javafx.scene.control.SplitPane;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.control.TextInputDialog;
import javafx.scene.control.Tooltip;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import javafx.stage.Window;

import java.io.File;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * P3-1 Upgrade Task Workflow workspace.
 * Connects manuals (immutable snapshot), target servers, SFTP upload jobs, and human-verified checklists.
 * Strictly organizational — NEVER invokes AI or executes remote commands automatically.
 */
public class UpgradeTasksView extends VBox {
    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    private final AppContext ctx;
    private final Runnable onNavigateToUpload;
    private final Runnable onManualMetadataUpdated;

    private final ObservableList<UpgradeTask> taskItems = FXCollections.observableArrayList();
    private final ListView<UpgradeTask> taskListView = new ListView<>(taskItems);

    private final VBox detailPlaceholder = new VBox(10);
    private final ScrollPane detailScroll = new ScrollPane();
    private final VBox detailBody = new VBox(12);

    private final HBox draftWarningBanner = new HBox(8);
    private final HBox newerManualBanner = new HBox(8);
    private final Label newerManualLabel = new Label();
    private final Label detailTitleLabel = new Label();
    private final Label detailStatusBadge = new Label();
    private final Label detailMetaLabel = new Label();
    private final TextField remoteDirField = new TextField();
    private final VBox linkedUploadsBox = new VBox(6);
    private final VBox checklistBox = new VBox(8);
    private final TextArea rollbackArea = new TextArea();
    private final TextArea notesArea = new TextArea();
    private final Label evidenceLabel = new Label("暂无附加证据文件");
    private final Label failureReasonDisplay = new Label();
    private final Label statusLabel = new Label("升级任务仅用于人工组织、核对与留痕，绝不自动在服务器执行任何命令。");

    private final Button uploadForTaskBtn = new Button("选择文件安全上传到此任务");
    private final Button bindManualBtn = new Button("绑定手册快照...");
    private final Button saveProgressBtn = new Button("保存进度");
    private final Button markSuccessBtn = new Button("标记成功...");
    private final Button markFailedBtn = new Button("标记失败...");
    private final Button markRollbackBtn = new Button("标记已回滚...");
    private final Button markCancelBtn = new Button("取消任务");

    private UpgradeTask currentTask;
    private final List<ChecklistRowBinding> activeChecklistBindings = new ArrayList<>();

    private record ChecklistRowBinding(UpgradeChecklistItem original, CheckBox checkBox, TextField resultField) {}

    public UpgradeTasksView(AppContext ctx, Runnable onNavigateToUpload, Runnable onManualMetadataUpdated) {
        this.ctx = ctx;
        this.onNavigateToUpload = onNavigateToUpload;
        this.onManualMetadataUpdated = onManualMetadataUpdated;

        setSpacing(10);
        setPadding(new Insets(16));

        Label pageTitle = new Label("升级任务 · 人工执行与验证留痕");
        pageTitle.getStyleClass().add("page-title");

        SplitPane split = new SplitPane();
        VBox.setVgrow(split, Priority.ALWAYS);

        VBox leftPane = buildTaskListPane();
        leftPane.setMinWidth(295);

        VBox rightPane = buildDetailPane();
        rightPane.setMinWidth(480);

        split.getItems().addAll(leftPane, rightPane);
        split.setDividerPositions(0.33);

        statusLabel.getStyleClass().add("muted-text");
        getChildren().addAll(pageTitle, split, statusLabel);

        ctx.getServerConnectionService().addStateListener((srv, state) ->
                Platform.runLater(this::syncTaskActionStates));
        ctx.getFileUploadService().addHistoryListener(() ->
                Platform.runLater(() -> {
                    if (currentTask != null) {
                        refreshLinkedUploads(currentTask);
                    }
                }));

        refreshTasks();
    }

    private VBox buildTaskListPane() {
        VBox box = new VBox(8);
        box.setPadding(new Insets(10));
        box.getStyleClass().add("card");

        Button newFromManualBtn = new Button("+ 从手册新建");
        newFromManualBtn.getStyleClass().add("primary-button");
        newFromManualBtn.setMinWidth(Region.USE_PREF_SIZE);
        newFromManualBtn.setOnAction(e -> openCreateTaskDialog(null));

        Button newBlankBtn = new Button("+ 手动新建");
        newBlankBtn.getStyleClass().add("secondary-button");
        newBlankBtn.setMinWidth(Region.USE_PREF_SIZE);
        newBlankBtn.setOnAction(e -> openCreateManualBlankTaskDialog());

        Button deleteBtn = new Button("删除");
        deleteBtn.getStyleClass().add("danger-button");
        deleteBtn.setMinWidth(Region.USE_PREF_SIZE);
        deleteBtn.setOnAction(e -> deleteSelectedTask());

        HBox actions = new HBox(6, newFromManualBtn, newBlankBtn, deleteBtn);
        actions.setAlignment(Pos.CENTER_LEFT);

        taskListView.setPlaceholder(new Label("暂无升级任务，可从知识库手册快速创建"));
        taskListView.setCellFactory(lv -> new ListCell<>() {
            private final VBox card = new VBox(3);
            private final Label title = new Label();
            private final Label stBadge = new Label();
            private final Label draftBadge = new Label("未验证草稿");
            private final Label meta = new Label();

            {
                card.setPadding(new Insets(5, 4, 5, 4));
                title.setStyle("-fx-font-weight: bold;");
                title.setMinWidth(0);
                HBox.setHgrow(title, Priority.ALWAYS);
                stBadge.getStyleClass().add("badge");
                stBadge.setMinWidth(Region.USE_PREF_SIZE);
                draftBadge.getStyleClass().addAll("badge", "badge-warning");
                draftBadge.setMinWidth(Region.USE_PREF_SIZE);
                HBox top = new HBox(6, title, draftBadge, stBadge);
                top.setAlignment(Pos.CENTER_LEFT);
                meta.getStyleClass().add("muted-text");
                card.getChildren().addAll(top, meta);
            }

            @Override
            protected void updateItem(UpgradeTask item, boolean empty) {
                super.updateItem(item, empty);
                if (empty || item == null) {
                    setGraphic(null);
                    setText(null);
                    return;
                }
                String ver = (item.getSourceVersion().isBlank() && item.getTargetVersion().isBlank())
                        ? ""
                        : " (" + (item.getSourceVersion().isBlank() ? "?" : item.getSourceVersion())
                        + " → " + (item.getTargetVersion().isBlank() ? "?" : item.getTargetVersion()) + ")";
                title.setText(item.getAppName() + ver);

                draftBadge.setVisible(item.isBasedOnDraftManual());
                draftBadge.setManaged(item.isBasedOnDraftManual());

                stBadge.setText(item.getStatus().getDisplayName());
                stBadge.getStyleClass().removeAll("badge-connected", "badge-warning", "badge-error", "badge-disconnected");
                stBadge.getStyleClass().add(switch (item.getStatus()) {
                    case SUCCEEDED -> "badge-connected";
                    case IN_PROGRESS -> "badge-warning";
                    case FAILED, ROLLED_BACK -> "badge-error";
                    case CANCELLED -> "badge-disconnected";
                });

                String time = item.getUpdatedAt() == null ? "-" : TIME_FMT.format(item.getUpdatedAt());
                meta.setText("服务器：" + item.getServerNameSnapshot() + " · " + time);
                setGraphic(card);
            }
        });
        taskListView.getSelectionModel().selectedItemProperty().addListener((obs, o, n) -> loadTaskDetail(n));
        VBox.setVgrow(taskListView, Priority.ALWAYS);

        box.getChildren().addAll(actions, taskListView);
        return box;
    }

    private VBox buildDetailPane() {
        VBox wrapper = new VBox(8);
        wrapper.setPadding(new Insets(10));
        wrapper.getStyleClass().add("card");

        detailPlaceholder.setAlignment(Pos.CENTER);
        Label phTitle = new Label("未选中升级任务");
        phTitle.getStyleClass().add("section-title");
        Label phDesc = new Label("从左侧选择一个升级任务，或点击“+ 从手册新建”基于已验证手册创建带步骤清单与可复制命令的升级任务。");
        phDesc.getStyleClass().add("muted-text");
        phDesc.setWrapText(true);
        detailPlaceholder.getChildren().addAll(phTitle, phDesc);
        VBox.setVgrow(detailPlaceholder, Priority.ALWAYS);

        // Banners
        draftWarningBanner.getStyleClass().add("banner-danger");
        draftWarningBanner.setAlignment(Pos.CENTER_LEFT);
        Label draftLbl = new Label("⚠ 依据为未验证草稿：本任务关联的手册快照处于“草稿”状态，请务必人工核验所有路径与命令后再执行！");
        draftLbl.setWrapText(true);
        draftWarningBanner.getChildren().add(draftLbl);
        draftWarningBanner.setVisible(false);
        draftWarningBanner.setManaged(false);

        newerManualBanner.getStyleClass().add("banner-info");
        newerManualBanner.setAlignment(Pos.CENTER_LEFT);
        newerManualLabel.setWrapText(true);
        HBox.setHgrow(newerManualLabel, Priority.ALWAYS);
        Button diffLatestBtn = new Button("对比最新手册差异");
        diffLatestBtn.getStyleClass().add("secondary-button");
        diffLatestBtn.setMinWidth(Region.USE_PREF_SIZE);
        diffLatestBtn.setOnAction(e -> showDiffWithLatestManual());
        newerManualBanner.getChildren().addAll(newerManualLabel, diffLatestBtn);
        newerManualBanner.setVisible(false);
        newerManualBanner.setManaged(false);

        // Header
        detailTitleLabel.getStyleClass().add("section-title");
        detailStatusBadge.getStyleClass().add("badge");
        Button viewSnapshotBtn = new Button("查看锁定快照");
        viewSnapshotBtn.getStyleClass().add("secondary-button");
        viewSnapshotBtn.setMinWidth(Region.USE_PREF_SIZE);
        viewSnapshotBtn.setOnAction(e -> showLockedManualSnapshot());
        bindManualBtn.getStyleClass().add("secondary-button");
        bindManualBtn.setMinWidth(Region.USE_PREF_SIZE);
        bindManualBtn.setOnAction(e -> bindManualToCurrentTask());

        Region hdrSpacer = new Region();
        HBox.setHgrow(hdrSpacer, Priority.ALWAYS);
        HBox headerRow = new HBox(8, detailTitleLabel, detailStatusBadge, hdrSpacer, bindManualBtn, viewSnapshotBtn);
        headerRow.setAlignment(Pos.CENTER_LEFT);

        detailMetaLabel.getStyleClass().add("muted-text");
        detailMetaLabel.setWrapText(true);

        failureReasonDisplay.getStyleClass().add("upload-error-text");
        failureReasonDisplay.setWrapText(true);
        failureReasonDisplay.setVisible(false);
        failureReasonDisplay.setManaged(false);

        // Upload & target directory section
        Label uploadSecTitle = new Label("1. 升级包文件与上传校验关联");
        uploadSecTitle.getStyleClass().add("section-title");
        remoteDirField.setPromptText("远端目标目录，例如 /opt/app/releases");
        HBox.setHgrow(remoteDirField, Priority.ALWAYS);
        uploadForTaskBtn.getStyleClass().add("primary-button");
        uploadForTaskBtn.setMinWidth(Region.USE_PREF_SIZE);
        uploadForTaskBtn.setOnAction(e -> chooseAndUploadFilesForTask());

        Button linkHistoryBtn = new Button("关联上传历史...");
        linkHistoryBtn.getStyleClass().add("secondary-button");
        linkHistoryBtn.setMinWidth(Region.USE_PREF_SIZE);
        linkHistoryBtn.setOnAction(e -> linkRecentUploadHistory());

        Button openUploadPageBtn = new Button("前往文件管理 →");
        openUploadPageBtn.getStyleClass().add("secondary-button");
        openUploadPageBtn.setMinWidth(Region.USE_PREF_SIZE);
        openUploadPageBtn.setOnAction(e -> {
            if (onNavigateToUpload != null) onNavigateToUpload.run();
        });

        HBox uploadBar = new HBox(8, new Label("远端目录："), remoteDirField, uploadForTaskBtn, linkHistoryBtn, openUploadPageBtn);
        uploadBar.setAlignment(Pos.CENTER_LEFT);

        // Checklist section
        Label checkSecTitle = new Label("2. 升级前检查 / 人工执行步骤 / 升级后验证（仅人工勾选，不自动执行命令）");
        checkSecTitle.getStyleClass().add("section-title");
        Button addCheckItemBtn = new Button("+ 添加自定义检查项");
        addCheckItemBtn.getStyleClass().add("secondary-button");
        addCheckItemBtn.setOnAction(e -> addCustomChecklistItem());
        HBox checkHeader = new HBox(8, checkSecTitle, addCheckItemBtn);
        checkHeader.setAlignment(Pos.CENTER_LEFT);

        // Rollback & Notes & Evidence
        Label rollbackTitle = new Label("3. 回滚说明（来自手册快照）");
        rollbackTitle.getStyleClass().add("section-title");
        rollbackArea.setPrefRowCount(3);
        rollbackArea.setWrapText(true);

        Label notesTitle = new Label("4. 升级备注与证据文件");
        notesTitle.getStyleClass().add("section-title");
        notesArea.setPrefRowCount(3);
        notesArea.setWrapText(true);
        notesArea.setPromptText("记录本次升级实际观察结果、耗时、异常与备注...");

        Button attachEvidenceBtn = new Button("附加证据文件...");
        attachEvidenceBtn.getStyleClass().add("secondary-button");
        attachEvidenceBtn.setOnAction(e -> attachEvidenceFiles());
        evidenceLabel.getStyleClass().add("muted-text");
        evidenceLabel.setWrapText(true);
        HBox evidenceRow = new HBox(8, attachEvidenceBtn, evidenceLabel);
        evidenceRow.setAlignment(Pos.CENTER_LEFT);

        // Action bar
        saveProgressBtn.getStyleClass().add("secondary-button");
        saveProgressBtn.setMinWidth(Region.USE_PREF_SIZE);
        saveProgressBtn.setOnAction(e -> saveCurrentProgress(true));

        markSuccessBtn.getStyleClass().add("primary-button");
        markSuccessBtn.setMinWidth(Region.USE_PREF_SIZE);
        markSuccessBtn.setOnAction(e -> finishTaskAsSucceeded());

        markFailedBtn.getStyleClass().add("danger-button");
        markFailedBtn.setMinWidth(Region.USE_PREF_SIZE);
        markFailedBtn.setOnAction(e -> finishTaskWithFailure(UpgradeTaskStatus.FAILED));

        markRollbackBtn.getStyleClass().add("danger-button");
        markRollbackBtn.setMinWidth(Region.USE_PREF_SIZE);
        markRollbackBtn.setOnAction(e -> finishTaskWithFailure(UpgradeTaskStatus.ROLLED_BACK));

        markCancelBtn.getStyleClass().add("secondary-button");
        markCancelBtn.setMinWidth(Region.USE_PREF_SIZE);
        markCancelBtn.setOnAction(e -> finishTaskAsCancelled());

        HBox footerActions = new HBox(8, saveProgressBtn, markSuccessBtn, markFailedBtn, markRollbackBtn, markCancelBtn);
        footerActions.setAlignment(Pos.CENTER_LEFT);

        detailBody.setPadding(new Insets(4, 8, 8, 4));
        detailBody.getChildren().addAll(
                draftWarningBanner, newerManualBanner, headerRow, detailMetaLabel, failureReasonDisplay,
                uploadSecTitle, uploadBar, linkedUploadsBox,
                checkHeader, checklistBox,
                rollbackTitle, rollbackArea,
                notesTitle, notesArea, evidenceRow,
                footerActions
        );

        detailScroll.setContent(detailBody);
        detailScroll.setFitToWidth(true);
        detailScroll.setVisible(false);
        detailScroll.setManaged(false);
        VBox.setVgrow(detailScroll, Priority.ALWAYS);

        wrapper.getChildren().addAll(detailPlaceholder, detailScroll);
        return wrapper;
    }

    public void refreshTasks() {
        String selectedId = currentTask == null ? null : currentTask.getId();
        ctx.getBackgroundExecutor().submit(() -> {
            List<UpgradeTask> all = ctx.getUpgradeTaskService().listAll();
            Platform.runLater(() -> {
                taskItems.setAll(all);
                if (selectedId != null) {
                    for (UpgradeTask t : all) {
                        if (selectedId.equals(t.getId())) {
                            taskListView.getSelectionModel().select(t);
                            return;
                        }
                    }
                }
                if (currentTask == null && !all.isEmpty()) {
                    taskListView.getSelectionModel().selectFirst();
                } else if (all.isEmpty()) {
                    loadTaskDetail(null);
                }
            });
        });
    }

    /**
     * Public entry point called from KnowledgeBaseView ("以此手册创建升级任务").
     */
    public void openCreateTaskForManual(KnowledgeEntry manual) {
        openCreateTaskDialog(manual);
    }

    private void loadTaskDetail(UpgradeTask task) {
        currentTask = task;
        boolean hasTask = task != null;
        detailPlaceholder.setVisible(!hasTask);
        detailPlaceholder.setManaged(!hasTask);
        detailScroll.setVisible(hasTask);
        detailScroll.setManaged(hasTask);
        if (!hasTask) return;

        draftWarningBanner.setVisible(task.isBasedOnDraftManual());
        draftWarningBanner.setManaged(task.isBasedOnDraftManual());

        boolean hasNewer = ctx.getUpgradeTaskService().hasNewerManualVersion(task);
        newerManualBanner.setVisible(hasNewer);
        newerManualBanner.setManaged(hasNewer);
        if (hasNewer) {
            newerManualLabel.setText("提示：原知识库手册 [" + task.getManualTitleSnapshot()
                    + "] 已更新为新版本；当前任务继续使用创建时锁定的 v" + task.getManualVersion() + " 快照。");
        }

        String verText = (task.getSourceVersion().isBlank() && task.getTargetVersion().isBlank())
                ? "" : "（" + task.getSourceVersion() + " → " + task.getTargetVersion() + "）";
        detailTitleLabel.setText(task.getAppName() + verText);
        detailStatusBadge.setText(task.getStatus().getDisplayName());
        detailStatusBadge.getStyleClass().removeAll("badge-connected", "badge-warning", "badge-error", "badge-disconnected");
        detailStatusBadge.getStyleClass().add(switch (task.getStatus()) {
            case SUCCEEDED -> "badge-connected";
            case IN_PROGRESS -> "badge-warning";
            case FAILED, ROLLED_BACK -> "badge-error";
            case CANCELLED -> "badge-disconnected";
        });

        String snapTime = task.getManualSnapshotAt() == null ? "未绑定手册" : TIME_FMT.format(task.getManualSnapshotAt());
        String manualDesc = (task.getManualId() == null || task.getManualId().isBlank())
                ? "未绑定手册"
                : task.getManualTitleSnapshot() + " (v" + task.getManualVersion()
                + " · " + task.getManualStatusSnapshot().getDisplayName() + " · 快照时间 " + snapTime + ")";
        detailMetaLabel.setText("目标服务器：" + task.getServerNameSnapshot()
                + "  |  操作人：" + task.getOperatorName()
                + "  |  人工验证确认：" + (task.isManuallyVerified() ? "已确认" : "未确认")
                + "\n关联手册快照：" + manualDesc);

        boolean hasFailure = !task.getFailureReason().isBlank();
        failureReasonDisplay.setVisible(hasFailure);
        failureReasonDisplay.setManaged(hasFailure);
        if (hasFailure) {
            failureReasonDisplay.setText("失败 / 回滚原因：" + task.getFailureReason());
        }

        remoteDirField.setText(task.getRemoteDirectory());
        rollbackArea.setText(task.getRollbackNotes());
        notesArea.setText(task.getNotes());
        updateEvidenceLabel(task);

        rebuildChecklistUi(task);
        refreshLinkedUploads(task);
        syncTaskActionStates();
    }

    private void rebuildChecklistUi(UpgradeTask task) {
        checklistBox.getChildren().clear();
        activeChecklistBindings.clear();

        for (UpgradeChecklistItem.Category cat : UpgradeChecklistItem.Category.values()) {
            List<UpgradeChecklistItem> group = task.getChecklistItems().stream()
                    .filter(i -> i.category() == cat)
                    .toList();
            if (group.isEmpty()) continue;

            Label catHeader = new Label("▸ " + cat.getDisplayName());
            catHeader.setStyle("-fx-font-weight: bold;");
            checklistBox.getChildren().add(catHeader);

            for (UpgradeChecklistItem item : group) {
                VBox rowCard = new VBox(5);
                rowCard.setPadding(new Insets(6, 8, 6, 8));
                rowCard.getStyleClass().add("citation-card");

                CheckBox cb = new CheckBox(item.title());
                cb.setSelected(item.checked());
                cb.setWrapText(true);
                rowCard.getChildren().add(cb);

                if (item.command() != null && !item.command().isBlank()) {
                    TextArea cmdBox = new TextArea(item.command());
                    cmdBox.setEditable(false);
                    cmdBox.setWrapText(true);
                    int lineCount = Math.min(6, Math.max(1, item.command().split("\\R").length));
                    cmdBox.setPrefRowCount(lineCount);
                    cmdBox.setStyle("-fx-font-family: 'Consolas', monospace; -fx-font-size: 12px;");
                    HBox.setHgrow(cmdBox, Priority.ALWAYS);

                    Button copyBtn = new Button("复制命令");
                    copyBtn.getStyleClass().add("secondary-button");
                    copyBtn.setMinWidth(Region.USE_PREF_SIZE);
                    copyBtn.setTooltip(new Tooltip("仅复制到剪贴板，由您在终端核对后手动执行"));
                    copyBtn.setOnAction(e -> {
                        ClipboardContent cc = new ClipboardContent();
                        cc.putString(item.command());
                        Clipboard.getSystemClipboard().setContent(cc);
                        statusLabel.setText("已复制命令到剪贴板（请人工核对后在终端执行）："
                                + item.command().split("\\R")[0]);
                    });

                    HBox cmdRow = new HBox(8, cmdBox, copyBtn);
                    cmdRow.setAlignment(Pos.TOP_LEFT);
                    rowCard.getChildren().add(cmdRow);
                }

                TextField resultField = new TextField(item.actualResult());
                resultField.setPromptText("填写本步实际执行结果 / 输出核对情况（可选）");
                rowCard.getChildren().add(resultField);

                activeChecklistBindings.add(new ChecklistRowBinding(item, cb, resultField));
                checklistBox.getChildren().add(rowCard);
            }
        }
    }

    private void refreshLinkedUploads(UpgradeTask task) {
        linkedUploadsBox.getChildren().clear();
        List<UploadJobRecord> jobs = ctx.getUpgradeTaskService().listLinkedUploadJobs(task);
        if (jobs.isEmpty()) {
            Label empty = new Label("暂未关联上传记录。可直接点击上方“选择文件安全上传到此任务”或“关联上传历史”。");
            empty.getStyleClass().add("muted-text");
            linkedUploadsBox.getChildren().add(empty);
            return;
        }
        for (UploadJobRecord job : jobs) {
            Label l = new Label("• [" + job.status() + "] " + job.targetFullPath()
                    + " · 校验：" + job.verificationStatus().getDisplayName()
                    + "（" + job.verificationMethod().getDisplayName() + "）"
                    + (job.localSha256() != null && !job.localSha256().isBlank()
                    ? " · sha256:" + job.localSha256().substring(0, Math.min(12, job.localSha256().length())) + "…" : ""));
            l.setWrapText(true);
            linkedUploadsBox.getChildren().add(l);
        }
    }

    private void syncTaskActionStates() {
        boolean hasTask = currentTask != null;
        boolean connected = ctx.getServerConnectionService().isConnected();
        boolean terminal = hasTask && currentTask.getStatus().isTerminal();

        uploadForTaskBtn.setDisable(!hasTask || !connected || terminal);
        uploadForTaskBtn.setTooltip(connected
                ? new Tooltip("通过 P0/P2 安全上传通道上传到本任务指定的远端目录并自动关联")
                : new Tooltip("当前未连接服务器，请先连接目标服务器后再上传"));

        bindManualBtn.setVisible(hasTask && (currentTask.getManualId() == null || currentTask.getManualId().isBlank()));
        bindManualBtn.setManaged(hasTask && (currentTask.getManualId() == null || currentTask.getManualId().isBlank()));

        markSuccessBtn.setDisable(!hasTask || terminal);
        markFailedBtn.setDisable(!hasTask || terminal);
        markRollbackBtn.setDisable(!hasTask || terminal);
        markCancelBtn.setDisable(!hasTask || terminal);
    }

    private void saveCurrentProgress(boolean showStatus) {
        if (currentTask == null) return;
        currentTask.setRemoteDirectory(remoteDirField.getText().trim());
        currentTask.setRollbackNotes(rollbackArea.getText());
        currentTask.setNotes(notesArea.getText());
        List<UpgradeChecklistItem> updated = new ArrayList<>();
        for (ChecklistRowBinding b : activeChecklistBindings) {
            updated.add(b.original().withCheckedAndResult(b.checkBox().isSelected(), b.resultField().getText().trim()));
        }
        currentTask.setChecklistItems(updated);
        ctx.getUpgradeTaskService().saveProgress(currentTask);
        if (showStatus) {
            statusLabel.setText("已保存升级任务进度：" + currentTask.getAppName());
        }
    }

    private void chooseAndUploadFilesForTask() {
        if (currentTask == null || !ctx.getServerConnectionService().isConnected()) return;
        saveCurrentProgress(false);
        FileChooser chooser = new FileChooser();
        chooser.setTitle("选择本次升级需要安全上传的本地文件");
        List<File> files = chooser.showOpenMultipleDialog(getWindow());
        if (files == null || files.isEmpty()) return;

        List<Path> paths = files.stream().map(File::toPath).toList();
        String targetDir = currentTask.getRemoteDirectory();
        List<UploadTask> enqueued = ctx.getFileUploadService().enqueueFiles(paths, targetDir);
        List<String> ids = enqueued.stream().map(UploadTask::getId).toList();
        List<String> localPaths = new ArrayList<>(currentTask.getLocalFiles());
        paths.forEach(p -> localPaths.add(p.toAbsolutePath().toString()));
        currentTask.setLocalFiles(localPaths);
        currentTask = ctx.getUpgradeTaskService().linkUploadJobs(currentTask.getId(), ids);
        refreshLinkedUploads(currentTask);
        statusLabel.setText("已将 " + enqueued.size() + " 个文件提交到安全上传队列并关联至当前任务（目标：" + targetDir + "）。");
    }

    private void linkRecentUploadHistory() {
        if (currentTask == null) return;
        List<UploadJobRecord> recent = ctx.getFileUploadService().listUploadHistory(30);
        if (recent.isEmpty()) {
            UiDialogs.showInfo(getWindow(), "暂无上传历史", "当前没有可关联的上传历史记录。", "");
            return;
        }
        Dialog<UploadJobRecord> dlg = new Dialog<>();
        dlg.initOwner(getWindow());
        UiDialogs.applyTheme(dlg.getDialogPane());
        dlg.setTitle("关联已有上传历史记录");
        dlg.setHeaderText("选择一条已上传的文件记录绑定到当前升级任务");

        ButtonType ok = new ButtonType("绑定此上传记录", ButtonBar.ButtonData.OK_DONE);
        ButtonType cancel = new ButtonType("取消", ButtonBar.ButtonData.CANCEL_CLOSE);
        dlg.getDialogPane().getButtonTypes().setAll(ok, cancel);

        ComboBox<UploadJobRecord> combo = new ComboBox<>(FXCollections.observableArrayList(recent));
        combo.setMaxWidth(Double.MAX_VALUE);
        combo.setPrefWidth(480);
        FrostedComboPopup.install(combo);
        combo.setCellFactory(lv -> new ListCell<>() {
            @Override protected void updateItem(UploadJobRecord item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? null
                        : "[" + item.serverNameSnapshot() + "] " + item.targetFullPath() + " (" + item.status() + ")");
            }
        });
        combo.setButtonCell(new ListCell<>() {
            @Override protected void updateItem(UploadJobRecord item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? "请选择上传记录"
                        : "[" + item.serverNameSnapshot() + "] " + item.targetFullPath() + " (" + item.status() + ")");
            }
        });
        combo.getSelectionModel().selectFirst();
        dlg.getDialogPane().setContent(new VBox(8, new Label("最近上传记录："), combo));
        dlg.setResultConverter(b -> b == ok ? combo.getValue() : null);

        dlg.showAndWait().ifPresent(rec -> {
            currentTask = ctx.getUpgradeTaskService().linkUploadJobs(currentTask.getId(), List.of(rec.id()));
            refreshLinkedUploads(currentTask);
            statusLabel.setText("已将上传记录 " + rec.targetFullPath() + " 关联至当前升级任务。");
        });
    }

    private void addCustomChecklistItem() {
        if (currentTask == null) return;
        TextInputDialog dlg = new TextInputDialog();
        dlg.initOwner(getWindow());
        UiDialogs.applyTheme(dlg.getDialogPane());
        dlg.setTitle("添加自定义检查项");
        dlg.setHeaderText("向当前升级任务添加一条人工核对项");
        dlg.setContentText("检查项描述：");
        dlg.showAndWait().ifPresent(text -> {
            if (text.isBlank()) return;
            saveCurrentProgress(false);
            List<UpgradeChecklistItem> items = new ArrayList<>(currentTask.getChecklistItems());
            items.add(new UpgradeChecklistItem(
                    UUID.randomUUID().toString(), UpgradeChecklistItem.Category.VERIFY, text.trim(), "", false, ""));
            currentTask.setChecklistItems(items);
            ctx.getUpgradeTaskService().saveProgress(currentTask);
            rebuildChecklistUi(currentTask);
        });
    }

    private void attachEvidenceFiles() {
        if (currentTask == null) return;
        FileChooser fc = new FileChooser();
        fc.setTitle("选择本次升级的证据文件（日志/截图/报告，可选）");
        List<File> files = fc.showOpenMultipleDialog(getWindow());
        if (files == null || files.isEmpty()) return;
        List<String> paths = new ArrayList<>(currentTask.getEvidencePaths());
        for (File f : files) {
            String abs = f.getAbsolutePath();
            if (!paths.contains(abs)) paths.add(abs);
        }
        currentTask.setEvidencePaths(paths);
        saveCurrentProgress(false);
        updateEvidenceLabel(currentTask);
    }

    private void updateEvidenceLabel(UpgradeTask task) {
        if (task.getEvidencePaths().isEmpty()) {
            evidenceLabel.setText("暂无附加证据文件");
        } else {
            evidenceLabel.setText("已附加 " + task.getEvidencePaths().size() + " 个证据文件："
                    + String.join("；", task.getEvidencePaths()));
        }
    }

    private void finishTaskAsSucceeded() {
        if (currentTask == null) return;
        saveCurrentProgress(false);

        Dialog<ButtonType> dlg = new Dialog<>();
        dlg.initOwner(getWindow());
        UiDialogs.applyTheme(dlg.getDialogPane());
        dlg.setTitle("确认完成升级任务（成功）");
        dlg.setHeaderText("完成任务：" + currentTask.getAppName() + "（目标服务器：" + currentTask.getServerNameSnapshot() + "）");

        ButtonType okBtn = new ButtonType("确认标记为成功", ButtonBar.ButtonData.OK_DONE);
        ButtonType cancelBtn = new ButtonType("取消", ButtonBar.ButtonData.CANCEL_CLOSE);
        dlg.getDialogPane().getButtonTypes().setAll(okBtn, cancelBtn);

        CheckBox humanVerifiedCheck = new CheckBox("我已在目标服务器人工验证升级步骤与业务状态均正常（勾选清单不代表自动验证）");
        humanVerifiedCheck.setWrapText(true);

        boolean canUpdateManual = currentTask.getManualId() != null && !currentTask.getManualId().isBlank()
                && !currentTask.isBasedOnDraftManual();
        CheckBox updateManualMetaCheck = new CheckBox("同时更新原已验证手册的“最近验证时间”及适用服务器标签");
        updateManualMetaCheck.setWrapText(true);
        updateManualMetaCheck.setDisable(true);
        humanVerifiedCheck.selectedProperty().addListener((o, ov, nv) ->
                updateManualMetaCheck.setDisable(!canUpdateManual || !Boolean.TRUE.equals(nv)));

        VBox box = new VBox(10, humanVerifiedCheck, updateManualMetaCheck);
        if (currentTask.isBasedOnDraftManual()) {
            Label draftNote = new Label("提示：本任务基于草稿手册创建，完成后不会自动将草稿提升为“已验证”，请按需在知识库中人工审定。");
            draftNote.getStyleClass().add("warning-strong-text");
            draftNote.setWrapText(true);
            box.getChildren().add(draftNote);
        }
        box.setPadding(new Insets(10));
        box.setPrefWidth(480);
        dlg.getDialogPane().setContent(box);

        if (dlg.showAndWait().orElse(cancelBtn) != okBtn) return;

        currentTask = ctx.getUpgradeTaskService().completeTask(
                currentTask.getId(),
                UpgradeTaskStatus.SUCCEEDED,
                null,
                humanVerifiedCheck.isSelected(),
                updateManualMetaCheck.isSelected());
        loadTaskDetail(currentTask);
        refreshTasks();
        if (onManualMetadataUpdated != null && updateManualMetaCheck.isSelected()) {
            onManualMetadataUpdated.run();
        }
        statusLabel.setText("升级任务已标记为“成功”。");
    }

    private void finishTaskWithFailure(UpgradeTaskStatus status) {
        if (currentTask == null) return;
        saveCurrentProgress(false);
        TextInputDialog dlg = new TextInputDialog(currentTask.getFailureReason());
        dlg.initOwner(getWindow());
        UiDialogs.applyTheme(dlg.getDialogPane());
        dlg.setTitle("记录升级任务" + status.getDisplayName());
        dlg.setHeaderText("将任务标记为“" + status.getDisplayName() + "”（不会将手册更新为已验证）");
        dlg.setContentText("必须填写失败/回滚原因：");
        dlg.showAndWait().ifPresent(reason -> {
            if (reason.isBlank()) {
                UiDialogs.showError(getWindow(), "缺少原因说明", "失败或回滚任务必须填写原因以便复盘。", null);
                return;
            }
            currentTask = ctx.getUpgradeTaskService().completeTask(
                    currentTask.getId(), status, reason.trim(), false, false);
            loadTaskDetail(currentTask);
            refreshTasks();
            statusLabel.setText("升级任务已标记为“" + status.getDisplayName() + "”，失败原因已持久化留痕。");
        });
    }

    private void finishTaskAsCancelled() {
        if (currentTask == null) return;
        if (!UiDialogs.showConfirm(getWindow(), "取消升级任务", "确认将当前升级任务标记为“已取消”？",
                "取消后任务记录仍会保留用于审计。")) {
            return;
        }
        saveCurrentProgress(false);
        currentTask = ctx.getUpgradeTaskService().completeTask(
                currentTask.getId(), UpgradeTaskStatus.CANCELLED, null, false, false);
        loadTaskDetail(currentTask);
        refreshTasks();
        statusLabel.setText("升级任务已标记为“已取消”。");
    }

    private void showLockedManualSnapshot() {
        if (currentTask == null || currentTask.getManualSnapshot().isBlank()) {
            UiDialogs.showInfo(getWindow(), "无手册快照", "当前升级任务尚未绑定知识库手册。", "");
            return;
        }
        Dialog<Void> dlg = new Dialog<>();
        dlg.initOwner(getWindow());
        UiDialogs.applyTheme(dlg.getDialogPane());
        dlg.setTitle("锁定的手册快照 — v" + currentTask.getManualVersion());
        dlg.setHeaderText(currentTask.getManualTitleSnapshot() + "（状态：" + currentTask.getManualStatusSnapshot().getDisplayName() + "）");
        dlg.getDialogPane().getButtonTypes().setAll(ButtonType.CLOSE);
        TextArea area = new TextArea(currentTask.getManualSnapshot());
        area.setEditable(false);
        area.setWrapText(true);
        area.setPrefSize(660, 440);
        dlg.getDialogPane().setContent(area);
        dlg.showAndWait();
    }

    private void showDiffWithLatestManual() {
        if (currentTask == null) return;
        try {
            String diff = ctx.getUpgradeTaskService().diffTaskSnapshotWithLatestManual(currentTask);
            Dialog<Void> dlg = new Dialog<>();
            dlg.initOwner(getWindow());
            UiDialogs.applyTheme(dlg.getDialogPane());
            dlg.setTitle("任务快照与最新手册差异对比");
            dlg.setHeaderText("当前任务继续保留创建时快照（v" + currentTask.getManualVersion() + "），下方为与最新版本的行级差异：");
            dlg.getDialogPane().getButtonTypes().setAll(ButtonType.CLOSE);
            TextArea area = new TextArea(diff);
            area.setEditable(false);
            area.setStyle("-fx-font-family: 'Consolas', monospace; -fx-font-size: 12px;");
            area.setPrefSize(720, 460);
            dlg.getDialogPane().setContent(area);
            dlg.showAndWait();
        } catch (Exception ex) {
            UiDialogs.showError(getWindow(), "对比失败", ex.getMessage(), null);
        }
    }

    private void openCreateTaskDialog(KnowledgeEntry preselectedManual) {
        List<KnowledgeEntry> manuals = ctx.getKnowledgeService().listAll().stream()
                .filter(e -> e.getStatus() != KnowledgeStatus.ARCHIVED)
                .toList();
        if (manuals.isEmpty()) {
            UiDialogs.showError(getWindow(), "暂无可用手册", "请先在知识库中创建升级手册，或使用“+ 手动新建”创建任务。", null);
            return;
        }
        List<ServerProfile> servers = ctx.getServerConnectionService().listProfiles();

        Dialog<UpgradeTask> dlg = new Dialog<>();
        dlg.initOwner(getWindow());
        UiDialogs.applyTheme(dlg.getDialogPane());
        dlg.setTitle("从手册创建升级任务");
        dlg.setHeaderText("选择升级手册与目标服务器（创建后将锁定当前手册版本快照）");

        ButtonType createBtn = new ButtonType("创建升级任务", ButtonBar.ButtonData.OK_DONE);
        ButtonType cancelBtn = new ButtonType("取消", ButtonBar.ButtonData.CANCEL_CLOSE);
        dlg.getDialogPane().getButtonTypes().setAll(createBtn, cancelBtn);

        ComboBox<KnowledgeEntry> manualCombo = new ComboBox<>(FXCollections.observableArrayList(manuals));
        manualCombo.setMaxWidth(Double.MAX_VALUE);
        FrostedComboPopup.install(manualCombo);
        manualCombo.setCellFactory(lv -> new ListCell<>() {
            @Override protected void updateItem(KnowledgeEntry item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? null
                        : "[" + item.getStatus().getDisplayName() + "] " + item.getTitle() + " (v" + item.getCurrentVersion() + ")");
            }
        });
        manualCombo.setButtonCell(new ListCell<>() {
            @Override protected void updateItem(KnowledgeEntry item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? "请选择升级手册"
                        : "[" + item.getStatus().getDisplayName() + "] " + item.getTitle() + " (v" + item.getCurrentVersion() + ")");
            }
        });
        if (preselectedManual != null) {
            manuals.stream().filter(m -> m.getId().equals(preselectedManual.getId())).findFirst()
                    .ifPresent(manualCombo::setValue);
        }
        if (manualCombo.getValue() == null) {
            manuals.stream().filter(m -> m.getStatus() == KnowledgeStatus.VERIFIED).findFirst()
                    .or(() -> Optional.of(manuals.get(0)))
                    .ifPresent(manualCombo::setValue);
        }

        ComboBox<ServerProfile> serverCombo = new ComboBox<>(FXCollections.observableArrayList(servers));
        serverCombo.setMaxWidth(Double.MAX_VALUE);
        FrostedComboPopup.install(serverCombo);
        serverCombo.setCellFactory(lv -> new ListCell<>() {
            @Override protected void updateItem(ServerProfile item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? null : item.getName() + " (" + item.getHost() + ")");
            }
        });
        serverCombo.setButtonCell(new ListCell<>() {
            @Override protected void updateItem(ServerProfile item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? "未指定服务器" : item.getName() + " (" + item.getHost() + ")");
            }
        });
        ServerProfile activeSrv = ctx.getServerConnectionService().getActiveServer();
        if (activeSrv != null) {
            servers.stream().filter(s -> s.getId().equals(activeSrv.getId())).findFirst().ifPresent(serverCombo::setValue);
        } else if (!servers.isEmpty()) {
            serverCombo.setValue(servers.get(0));
        }

        TextField srcVerField = new TextField();
        srcVerField.setPromptText("当前线上版本，例如 2.3.0");
        TextField dstVerField = new TextField(manualCombo.getValue() == null ? "" : manualCombo.getValue().getApplicableVersion());
        dstVerField.setPromptText("目标升级版本，例如 2.4.0");
        TextField dirField = new TextField(serverCombo.getValue() != null && serverCombo.getValue().getDefaultRemoteDir() != null
                ? serverCombo.getValue().getDefaultRemoteDir() : "/");
        TextField opField = new TextField(System.getProperty("user.name", "ops"));

        Label draftHint = new Label();
        draftHint.getStyleClass().add("warning-strong-text");
        draftHint.setWrapText(true);
        Runnable syncDraftHint = () -> {
            KnowledgeEntry sel = manualCombo.getValue();
            if (sel != null && sel.getStatus() == KnowledgeStatus.DRAFT) {
                draftHint.setText("⚠ 注意：所选手册为“草稿”状态，创建后的任务将持续显示“依据为未验证草稿”。");
            } else if (sel != null && sel.getStatus() == KnowledgeStatus.OUTDATED) {
                draftHint.setText("⚠ 注意：所选手册已标记为“已过时”，请务必核实后再操作。");
            } else {
                draftHint.setText("");
            }
        };
        manualCombo.valueProperty().addListener((o, ov, nv) -> {
            if (nv != null && dstVerField.getText().isBlank()) {
                dstVerField.setText(nv.getApplicableVersion());
            }
            syncDraftHint.run();
        });
        syncDraftHint.run();

        GridPane grid = new GridPane();
        grid.setHgap(10);
        grid.setVgap(8);
        grid.setPadding(new Insets(10));
        grid.setPrefWidth(520);
        grid.addRow(0, new Label("升级手册："), manualCombo);
        grid.addRow(1, new Label("目标服务器："), serverCombo);
        grid.addRow(2, new Label("源版本："), srcVerField);
        grid.addRow(3, new Label("目标版本："), dstVerField);
        grid.addRow(4, new Label("远端目录："), dirField);
        grid.addRow(5, new Label("操作人："), opField);
        GridPane.setHgrow(manualCombo, Priority.ALWAYS);
        GridPane.setHgrow(serverCombo, Priority.ALWAYS);
        GridPane.setHgrow(srcVerField, Priority.ALWAYS);
        GridPane.setHgrow(dstVerField, Priority.ALWAYS);
        GridPane.setHgrow(dirField, Priority.ALWAYS);
        GridPane.setHgrow(opField, Priority.ALWAYS);

        VBox content = new VBox(8, grid, draftHint);
        dlg.getDialogPane().setContent(content);
        dlg.setResultConverter(btn -> {
            if (btn != createBtn || manualCombo.getValue() == null) return null;
            return ctx.getUpgradeTaskService().createFromManual(
                    manualCombo.getValue().getId(),
                    serverCombo.getValue(),
                    srcVerField.getText().trim(),
                    dstVerField.getText().trim(),
                    dirField.getText().trim(),
                    opField.getText().trim());
        });

        dlg.showAndWait().ifPresent(created -> {
            refreshTasks();
            loadTaskDetail(created);
            statusLabel.setText("已创建升级任务：" + created.getAppName() + "（已锁定手册 v" + created.getManualVersion() + " 快照）。");
        });
    }

    private void openCreateManualBlankTaskDialog() {
        List<ServerProfile> servers = ctx.getServerConnectionService().listProfiles();
        Dialog<UpgradeTask> dlg = new Dialog<>();
        dlg.initOwner(getWindow());
        UiDialogs.applyTheme(dlg.getDialogPane());
        dlg.setTitle("手动新建升级任务");
        dlg.setHeaderText("创建空白升级任务，后续可随时绑定知识库手册快照");

        ButtonType createBtn = new ButtonType("创建", ButtonBar.ButtonData.OK_DONE);
        ButtonType cancelBtn = new ButtonType("取消", ButtonBar.ButtonData.CANCEL_CLOSE);
        dlg.getDialogPane().getButtonTypes().setAll(createBtn, cancelBtn);

        TextField appField = new TextField();
        appField.setPromptText("例如：order-service");
        ComboBox<ServerProfile> serverCombo = new ComboBox<>(FXCollections.observableArrayList(servers));
        serverCombo.setMaxWidth(Double.MAX_VALUE);
        FrostedComboPopup.install(serverCombo);
        serverCombo.setCellFactory(lv -> new ListCell<>() {
            @Override protected void updateItem(ServerProfile item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? null : item.getName());
            }
        });
        serverCombo.setButtonCell(new ListCell<>() {
            @Override protected void updateItem(ServerProfile item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? "未指定服务器" : item.getName());
            }
        });
        if (!servers.isEmpty()) serverCombo.setValue(servers.get(0));

        TextField srcField = new TextField();
        TextField dstField = new TextField();
        TextField dirField = new TextField("/");

        GridPane grid = new GridPane();
        grid.setHgap(10);
        grid.setVgap(8);
        grid.setPadding(new Insets(10));
        grid.setPrefWidth(460);
        grid.addRow(0, new Label("应用名："), appField);
        grid.addRow(1, new Label("目标服务器："), serverCombo);
        grid.addRow(2, new Label("源版本："), srcField);
        grid.addRow(3, new Label("目标版本："), dstField);
        grid.addRow(4, new Label("远端目录："), dirField);
        GridPane.setHgrow(appField, Priority.ALWAYS);
        GridPane.setHgrow(serverCombo, Priority.ALWAYS);
        dlg.getDialogPane().setContent(grid);

        dlg.setResultConverter(btn -> {
            if (btn != createBtn || appField.getText().isBlank()) return null;
            return ctx.getUpgradeTaskService().createManualTask(
                    appField.getText().trim(), serverCombo.getValue(),
                    srcField.getText().trim(), dstField.getText().trim(),
                    dirField.getText().trim(), System.getProperty("user.name", "ops"));
        });
        dlg.showAndWait().ifPresent(created -> {
            refreshTasks();
            loadTaskDetail(created);
            statusLabel.setText("已手动创建升级任务：" + created.getAppName());
        });
    }

    private void bindManualToCurrentTask() {
        if (currentTask == null) return;
        List<KnowledgeEntry> manuals = ctx.getKnowledgeService().listAll().stream()
                .filter(e -> e.getStatus() != KnowledgeStatus.ARCHIVED)
                .toList();
        if (manuals.isEmpty()) {
            UiDialogs.showInfo(getWindow(), "暂无可绑定手册", "知识库中暂无可用手册。", "");
            return;
        }
        Dialog<KnowledgeEntry> dlg = new Dialog<>();
        dlg.initOwner(getWindow());
        UiDialogs.applyTheme(dlg.getDialogPane());
        dlg.setTitle("绑定升级手册快照");
        dlg.setHeaderText("为任务 [" + currentTask.getAppName() + "] 绑定一篇知识库手册并提取清单");
        ButtonType ok = new ButtonType("绑定", ButtonBar.ButtonData.OK_DONE);
        ButtonType cancel = new ButtonType("取消", ButtonBar.ButtonData.CANCEL_CLOSE);
        dlg.getDialogPane().getButtonTypes().setAll(ok, cancel);

        ComboBox<KnowledgeEntry> combo = new ComboBox<>(FXCollections.observableArrayList(manuals));
        combo.setPrefWidth(460);
        FrostedComboPopup.install(combo);
        combo.setCellFactory(lv -> new ListCell<>() {
            @Override protected void updateItem(KnowledgeEntry item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? null
                        : "[" + item.getStatus().getDisplayName() + "] " + item.getTitle() + " (v" + item.getCurrentVersion() + ")");
            }
        });
        combo.setButtonCell(new ListCell<>() {
            @Override protected void updateItem(KnowledgeEntry item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? "请选择手册"
                        : "[" + item.getStatus().getDisplayName() + "] " + item.getTitle() + " (v" + item.getCurrentVersion() + ")");
            }
        });
        combo.getSelectionModel().selectFirst();
        dlg.getDialogPane().setContent(new VBox(8, new Label("选择手册："), combo));
        dlg.setResultConverter(b -> b == ok ? combo.getValue() : null);
        dlg.showAndWait().ifPresent(manual -> {
            currentTask = ctx.getUpgradeTaskService().bindManualToTask(currentTask.getId(), manual.getId());
            loadTaskDetail(currentTask);
            refreshTasks();
            statusLabel.setText("已绑定手册快照：" + manual.getTitle() + " (v" + manual.getCurrentVersion() + ")");
        });
    }

    private void deleteSelectedTask() {
        UpgradeTask sel = taskListView.getSelectionModel().getSelectedItem();
        if (sel == null) return;
        if (!UiDialogs.showConfirm(getWindow(), "删除升级任务",
                "确定永久删除升级任务 [" + sel.getAppName() + "]？",
                "删除仅移除本任务记录，不会影响知识库手册或远程服务器文件。")) {
            return;
        }
        ctx.getUpgradeTaskService().deleteTask(sel.getId());
        if (currentTask != null && currentTask.getId().equals(sel.getId())) {
            currentTask = null;
        }
        refreshTasks();
        statusLabel.setText("已删除升级任务：" + sel.getAppName());
    }

    private Window getWindow() {
        return getScene() == null ? null : getScene().getWindow();
    }
}
