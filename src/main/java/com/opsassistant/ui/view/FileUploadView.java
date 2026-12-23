package com.opsassistant.ui.view;

import com.opsassistant.app.AppContext;
import com.opsassistant.application.FileUploadService;
import com.opsassistant.domain.server.ConnectionState;
import com.opsassistant.domain.server.RemoteFileEntry;
import com.opsassistant.domain.transfer.DirectoryUploadPlan;
import com.opsassistant.domain.transfer.DownloadStatus;
import com.opsassistant.domain.transfer.DownloadTask;
import com.opsassistant.domain.transfer.PublishPhase;
import com.opsassistant.domain.transfer.PublishRecoveryInspection;
import com.opsassistant.domain.transfer.ResumeMode;
import com.opsassistant.domain.transfer.SafeUploadResult;
import com.opsassistant.domain.transfer.UploadJobRecord;
import com.opsassistant.domain.transfer.UploadStatus;
import com.opsassistant.domain.transfer.UploadTask;
import com.opsassistant.domain.transfer.UploadVerificationMethod;
import com.opsassistant.domain.transfer.UploadVerificationStatus;
import com.opsassistant.infrastructure.sftp.RemoteTempBackupNaming;
import com.opsassistant.infrastructure.sftp.SftpException;
import com.opsassistant.ui.component.UiDialogs;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.MenuItem;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.SplitPane;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableRow;
import javafx.scene.control.TableView;
import javafx.scene.control.TextField;
import javafx.scene.control.TextInputDialog;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.control.Tooltip;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.input.Dragboard;
import javafx.scene.input.TransferMode;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.stage.DirectoryChooser;
import javafx.stage.FileChooser;
import javafx.stage.Window;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

public class FileUploadView extends VBox {
    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    /**
     * Pre-formatted view row so TableView scrolling & sorting never re-allocate formatted strings.
     */
    private static final class RemoteFileRow {
        final RemoteFileEntry entry;
        final ReadOnlyStringWrapper displayName;
        final ReadOnlyStringWrapper sizeText;
        final ReadOnlyStringWrapper permissionsText;
        final ReadOnlyStringWrapper modifiedText;

        RemoteFileRow(RemoteFileEntry entry) {
            this.entry = entry;
            this.displayName = new ReadOnlyStringWrapper((entry.directory() ? "📁 " : "📄 ") + entry.name());
            this.sizeText = new ReadOnlyStringWrapper(entry.directory() ? "-" : formatSize(entry.size()));
            this.permissionsText = new ReadOnlyStringWrapper(entry.permissions());
            this.modifiedText = new ReadOnlyStringWrapper(TIME_FMT.format(entry.modifiedAt()));
        }
    }

    private final AppContext ctx;
    private final Consumer<String> onRemoteDirChanged;
    private final Runnable onNavigateToServers;

    private final HBox connectionBanner = new HBox(10);
    private final Label connectionBannerLabel = new Label();
    private final Button goToServersBtn = new Button("前往服务器连接 →");

    private final Button upBtn = new Button("↑ 上级目录");
    private final Button refreshBtn = new Button("刷新");
    private final Button mkdirBtn = new Button("新建文件夹");
    private final Button chooseUploadBtn = new Button("选择文件上传");
    private final Button chooseUploadDirBtn = new Button("选择文件夹上传");
    private final Button goBtn = new Button("前往");
    private final Label dropHint = new Label("拖拽本地文件或文件夹到此处，安全上传到当前远程目录（文件夹将先弹出预览确认）");

    private final HBox breadcrumbBar = new HBox(4);
    private final TextField pathField = new TextField("/");
    private final CheckBox showHiddenCheck = new CheckBox("显示隐藏文件");
    private final Label statusLabel = new Label("请先连接服务器以浏览远程目录");

    private final ObservableList<RemoteFileRow> remoteRows = FXCollections.observableArrayList();
    private final TableView<RemoteFileRow> fileTable = new TableView<>(remoteRows);

    private final ObservableList<UploadTask> uploadItems = FXCollections.observableArrayList();
    private final ListView<UploadTask> uploadQueueList = new ListView<>(uploadItems);
    private final ObservableList<UploadJobRecord> attentionItems = FXCollections.observableArrayList();
    private final ListView<UploadJobRecord> attentionListView = new ListView<>(attentionItems);
    private final VBox attentionSection = new VBox(4);
    private final Label attentionHeaderLabel = new Label("需要处理（未决发布恢复 / 残留临时文件，不受保留期清理）");
    private final ObservableList<UploadJobRecord> historyItems = FXCollections.observableArrayList();
    private final ListView<UploadJobRecord> historyListView = new ListView<>(historyItems);
    private final VBox dropZone = new VBox(8);

    private final ToggleButton queueTabBtn = new ToggleButton("上传队列");
    private final ToggleButton historyTabBtn = new ToggleButton("上传历史");
    private final VBox queueContainer = new VBox(8);
    private final VBox historyContainer = new VBox(8);
    private final Label historySummaryLabel = new Label("最近上传记录（零明文凭据）");
    private final Label resumeCapabilityLabel = new Label("未启用内容校验，安全续传已禁用");
    private final Button historyRecoverBtn = new Button("核查并恢复");
    private final Button historyReuploadBtn = new Button("再次上传");
    private final Button historyCrossServerBtn = new Button("上传到当前服务器...");
    private final Button historyResumeBtn = new Button("安全续传");
    private final Button historySizeResumeBtn = new Button("仅按大小续传");
    private final Button historyCleanupTempBtn = new Button("清理临时文件");
    private volatile UploadVerificationMethod cachedServerSha256Cap = UploadVerificationMethod.SIZE_ONLY;
    private boolean syncingHistorySelection = false;

    private final Button downloadBtn = new Button("下载选中文件");
    private final Button deleteBtn = new Button("删除选中文件");
    private final Button cancelDownloadBtn = new Button("取消下载");
    private final HBox leftoverTempBanner = new HBox(10);
    private final Label leftoverTempLabel = new Label();
    private List<RemoteFileEntry> leftoverTempEntries = List.of();
    private final HBox interruptedJobsBanner = new HBox(10);
    private final Label interruptedJobsLabel = new Label();

    private final Map<String, List<RemoteFileRow>> dirCache = new ConcurrentHashMap<>();
    private final AtomicLong navigationSeq = new AtomicLong(0);
    private final AtomicBoolean queueRefreshScheduled = new AtomicBoolean(false);
    private final AtomicBoolean historyRefreshScheduled = new AtomicBoolean(false);
    private final AtomicBoolean dirRefreshPending = new AtomicBoolean(false);

    private String currentDir = "/";
    private String lastBreadcrumbPath = "";
    private List<RemoteFileRow> lastFetchedRows = List.of();
    private boolean hasLoadedOnce = false;

    public FileUploadView(AppContext ctx, Consumer<String> onRemoteDirChanged) {
        this(ctx, onRemoteDirChanged, null);
    }

    public FileUploadView(AppContext ctx, Consumer<String> onRemoteDirChanged, Runnable onNavigateToServers) {
        this.ctx = ctx;
        this.onRemoteDirChanged = onRemoteDirChanged;
        this.onNavigateToServers = onNavigateToServers;

        setSpacing(10);
        setPadding(new Insets(16));

        ctx.getFileUploadService().setConflictResolver((task, suggested) ->
                UiDialogs.askUploadConflict(getWindow(), task, suggested,
                        ctx.getFileUploadService().getBackupRetentionDays()));

        ctx.getFileUploadService().addTaskListener(task -> Platform.runLater(() -> {
            if (!uploadItems.contains(task)) {
                uploadItems.add(task);
            }
            scheduleQueueRefresh();
            if (task.getStatus() == UploadStatus.COMPLETED) {
                dirCache.remove(task.getRemoteDirectory());
                if (task.getRemoteDirectory().equals(currentDir)
                        || (task.getRemoteDirectory().startsWith(currentDir + "/")
                        && currentDir.equals("/") == false)) {
                    scheduleCurrentDirRefresh();
                } else if ("/".equals(currentDir)) {
                    scheduleCurrentDirRefresh();
                }
            }
        }));

        ctx.getFileUploadService().addHistoryListener(this::scheduleHistoryRefresh);

        ctx.getServerConnectionService().addStateListener((srv, state) -> {
            if (!state.isOperational()) {
                dirCache.clear();
                hasLoadedOnce = false;
                cachedServerSha256Cap = UploadVerificationMethod.SIZE_ONLY;
            } else {
                refreshServerSha256CapabilityAsync();
            }
            Platform.runLater(() -> {
                if (!state.isOperational()) {
                    lastFetchedRows = List.of();
                    leftoverTempEntries = List.of();
                    leftoverTempBanner.setVisible(false);
                    leftoverTempBanner.setManaged(false);
                    remoteRows.clear();
                }
                syncConnectionControls(state);
            });
        });

        HBox toolbar = buildToolbar();
        HBox pathBar = buildPathBar();
        buildConnectionBanner();

        SplitPane split = new SplitPane();
        VBox.setVgrow(split, Priority.ALWAYS);

        VBox leftPane = buildRemoteBrowserPane();
        VBox rightPane = buildUploadQueuePane();
        split.getItems().addAll(leftPane, rightPane);
        split.setDividerPositions(0.58);

        statusLabel.getStyleClass().add("muted-text");
        cancelDownloadBtn.getStyleClass().add("secondary-button");
        cancelDownloadBtn.setVisible(false);
        cancelDownloadBtn.setManaged(false);
        cancelDownloadBtn.setOnAction(e -> ctx.getFileDownloadService().cancelCurrent());
        HBox statusBar = new HBox(10, statusLabel, cancelDownloadBtn);
        statusBar.setAlignment(Pos.CENTER_LEFT);

        buildLeftoverTempBanner();
        buildInterruptedJobsBanner();
        getChildren().addAll(connectionBanner, toolbar, pathBar, interruptedJobsBanner, leftoverTempBanner, split, statusBar);
        syncConnectionControls(ctx.getServerConnectionService().getConnectionState());
        scheduleHistoryRefresh();
    }

    private void buildConnectionBanner() {
        connectionBanner.getStyleClass().add("banner-warning");
        connectionBanner.setAlignment(Pos.CENTER_LEFT);
        connectionBannerLabel.setWrapText(true);
        HBox.setHgrow(connectionBannerLabel, Priority.ALWAYS);

        goToServersBtn.getStyleClass().add("primary-button");
        goToServersBtn.setMinWidth(Region.USE_PREF_SIZE);
        goToServersBtn.setOnAction(e -> {
            if (onNavigateToServers != null) {
                onNavigateToServers.run();
            }
        });
        connectionBanner.getChildren().addAll(connectionBannerLabel, goToServersBtn);
    }

    private void syncConnectionControls(ConnectionState state) {
        boolean operational = state != null && state.isOperational() && ctx.getServerConnectionService().isConnected();
        boolean connecting = state == ConnectionState.CONNECTING;
        String disabledTipText = connecting
                ? "正在连接服务器，请稍候..."
                : "当前未连接服务器（" + (state == null ? "未连接" : state.getDisplayName()) + "），请先前往“服务器”页面建立连接";
        Tooltip disabledTip = operational ? null : new Tooltip(disabledTipText);

        upBtn.setDisable(!operational);
        upBtn.setTooltip(disabledTip);
        refreshBtn.setDisable(!operational);
        refreshBtn.setTooltip(disabledTip);
        mkdirBtn.setDisable(!operational);
        mkdirBtn.setTooltip(disabledTip);
        chooseUploadBtn.setDisable(!operational);
        chooseUploadBtn.setTooltip(disabledTip);
        chooseUploadDirBtn.setDisable(!operational);
        chooseUploadDirBtn.setTooltip(disabledTip);
        pathField.setDisable(!operational);
        goBtn.setDisable(!operational);
        goBtn.setTooltip(disabledTip);

        RemoteFileRow sel = fileTable.getSelectionModel().getSelectedItem();
        boolean canFileOp = operational && sel != null && !sel.entry.directory();
        downloadBtn.setDisable(!canFileOp);
        downloadBtn.setTooltip(operational ? null : disabledTip);
        deleteBtn.setDisable(!canFileOp);
        deleteBtn.setTooltip(operational ? null : disabledTip);

        syncHistoryActionButtons();

        dropZone.setOpacity(operational ? 1.0 : 0.55);
        dropHint.setText(operational
                ? "拖拽本地文件或文件夹到此处，安全上传到当前远程目录（文件夹将先弹出预览确认）"
                : (connecting ? "正在连接服务器，连接建立后即可拖拽上传文件或文件夹..." : "未连接服务器，连接后再拖拽本地文件或文件夹上传"));

        connectionBanner.getStyleClass().removeAll("banner-warning", "banner-danger", "banner-info");
        if (state == ConnectionState.CONNECTED && operational) {
            connectionBanner.setVisible(false);
            connectionBanner.setManaged(false);
        } else if (state == ConnectionState.UNSTABLE) {
            connectionBanner.getStyleClass().add("banner-warning");
            connectionBannerLabel.setText("⚠ 当前 SSH/SFTP 连接不稳定：" + ctx.getServerConnectionService().getLastStateDetail());
            goToServersBtn.setVisible(true);
            goToServersBtn.setManaged(true);
            connectionBanner.setVisible(true);
            connectionBanner.setManaged(true);
        } else if (connecting) {
            connectionBanner.getStyleClass().add("banner-info");
            connectionBannerLabel.setText("⏳ " + ctx.getServerConnectionService().getLastStateDetail());
            goToServersBtn.setVisible(false);
            goToServersBtn.setManaged(false);
            connectionBanner.setVisible(true);
            connectionBanner.setManaged(true);
        } else {
            boolean isAuthOrKey = state == ConnectionState.AUTH_FAILED || state == ConnectionState.HOST_KEY_MISMATCH;
            connectionBanner.getStyleClass().add(isAuthOrKey ? "banner-danger" : "banner-warning");
            String detail = ctx.getServerConnectionService().getLastStateDetail();
            String prefix = isAuthOrKey ? "⛔ " : "⚠ ";
            connectionBannerLabel.setText(prefix + "当前未连接服务器（" + (state == null ? "未连接" : state.getDisplayName())
                    + "）：远程目录与文件操作已禁用。" + (detail != null && !detail.isBlank() ? " 原因：" + detail : ""));
            goToServersBtn.setVisible(onNavigateToServers != null);
            goToServersBtn.setManaged(onNavigateToServers != null);
            connectionBanner.setVisible(true);
            connectionBanner.setManaged(true);
        }
    }

    private void buildLeftoverTempBanner() {
        leftoverTempBanner.getStyleClass().add("banner-warning");
        leftoverTempBanner.setAlignment(Pos.CENTER_LEFT);
        leftoverTempLabel.setWrapText(true);
        HBox.setHgrow(leftoverTempLabel, Priority.ALWAYS);

        Button cleanupTempBtn = new Button("查看并清理临时文件...");
        cleanupTempBtn.getStyleClass().add("secondary-button");
        cleanupTempBtn.setOnAction(e -> cleanupLeftoverTempFiles());

        leftoverTempBanner.getChildren().addAll(leftoverTempLabel, cleanupTempBtn);
        leftoverTempBanner.setVisible(false);
        leftoverTempBanner.setManaged(false);
    }

    private void buildInterruptedJobsBanner() {
        interruptedJobsBanner.getStyleClass().add("banner-warning");
        interruptedJobsBanner.setAlignment(Pos.CENTER_LEFT);
        interruptedJobsLabel.setWrapText(true);
        HBox.setHgrow(interruptedJobsLabel, Priority.ALWAYS);

        Button viewHistoryBtn = new Button("前往上传历史处理 →");
        viewHistoryBtn.getStyleClass().add("secondary-button");
        viewHistoryBtn.setMinWidth(Region.USE_PREF_SIZE);
        viewHistoryBtn.setOnAction(e -> switchRightPane(true));

        interruptedJobsBanner.getChildren().addAll(interruptedJobsLabel, viewHistoryBtn);
        interruptedJobsBanner.setVisible(false);
        interruptedJobsBanner.setManaged(false);
    }

    private void scheduleCurrentDirRefresh() {
        if (dirRefreshPending.compareAndSet(false, true)) {
            Platform.runLater(() -> {
                dirRefreshPending.set(false);
                if (ctx.getServerConnectionService().isConnected()) {
                    dirCache.remove(currentDir);
                    navigateTo(currentDir, true);
                }
            });
        }
    }

    private void refreshServerSha256CapabilityAsync() {
        ctx.getBackgroundExecutor().submit(() -> {
            UploadVerificationMethod cap = ctx.getFileUploadService().probeServerSha256Capability();
            cachedServerSha256Cap = cap;
            Platform.runLater(this::syncHistoryActionButtons);
        });
    }

    private void scheduleHistoryRefresh() {
        if (historyRefreshScheduled.compareAndSet(false, true)) {
            ctx.getBackgroundExecutor().submit(() -> {
                try {
                    List<UploadJobRecord> recent = ctx.getFileUploadService().listUploadHistory(120);
                    List<UploadJobRecord> unresolved = ctx.getFileUploadService().listUnresolvedRecoveryJobs();
                    int retentionDays = ctx.getFileUploadService().getUploadHistoryRetentionDays();
                    if (ctx.getServerConnectionService().isConnected()) {
                        cachedServerSha256Cap = ctx.getFileUploadService().probeServerSha256Capability();
                    } else {
                        cachedServerSha256Cap = UploadVerificationMethod.SIZE_ONLY;
                    }
                    Platform.runLater(() -> {
                        historyRefreshScheduled.set(false);
                        UploadJobRecord prevSelected = getSelectedHistoryRecord();
                        String selectedId = prevSelected == null ? null : prevSelected.id();
                        boolean wasAttention = attentionListView.getSelectionModel().getSelectedItem() != null;

                        syncingHistorySelection = true;
                        try {
                            attentionItems.setAll(unresolved);
                            historyItems.setAll(recent);
                            boolean hasAttention = !unresolved.isEmpty();
                            attentionSection.setVisible(hasAttention);
                            attentionSection.setManaged(hasAttention);
                            if (hasAttention) {
                                long publishRecoverCount = unresolved.stream().filter(UploadJobRecord::needsPublishRecovery).count();
                                attentionHeaderLabel.setText("需要处理（" + unresolved.size() + " 条"
                                        + (publishRecoverCount > 0 ? "，含 " + publishRecoverCount + " 条覆盖发布中断待恢复" : "")
                                        + "，不受保留期删除）");
                                attentionListView.setPrefHeight(Math.min(185, Math.max(76, unresolved.size() * 78)));
                            }
                            if (selectedId != null) {
                                if (wasAttention) {
                                    for (UploadJobRecord rec : unresolved) {
                                        if (selectedId.equals(rec.id())) {
                                            attentionListView.getSelectionModel().select(rec);
                                            break;
                                        }
                                    }
                                } else {
                                    for (UploadJobRecord rec : recent) {
                                        if (selectedId.equals(rec.id())) {
                                            historyListView.getSelectionModel().select(rec);
                                            break;
                                        }
                                    }
                                }
                            }
                        } finally {
                            syncingHistorySelection = false;
                        }

                        historySummaryLabel.setText("最近 " + recent.size() + " 条记录（保留 " + retentionDays + " 天，不存储任何密码/密钥）");
                        boolean hasUnresolved = !unresolved.isEmpty();
                        interruptedJobsBanner.setVisible(hasUnresolved);
                        interruptedJobsBanner.setManaged(hasUnresolved);
                        if (hasUnresolved) {
                            long publishRecoverCount = unresolved.stream().filter(UploadJobRecord::needsPublishRecovery).count();
                            if (publishRecoverCount > 0) {
                                interruptedJobsLabel.setText("⚠ 发现 " + publishRecoverCount
                                        + " 条覆盖发布未完成/需恢复任务（另有 " + (unresolved.size() - publishRecoverCount)
                                        + " 条残留临时文件任务），旧文件备份已受保护保留，请在“上传历史”优先核查恢复。");
                            } else {
                                interruptedJobsLabel.setText("发现 " + unresolved.size()
                                        + " 条上次未完成/中断的上传任务可能残留远程临时文件（.part）。系统不会自动续传，请在“上传历史”中确认后手动清理或按校验级别续传。");
                            }
                        }
                        syncHistoryActionButtons();
                    });
                } catch (Exception ex) {
                    Platform.runLater(() -> historyRefreshScheduled.set(false));
                }
            });
        }
    }

    private void cleanupLeftoverTempFiles() {
        if (!ctx.getServerConnectionService().isConnected() || leftoverTempEntries.isEmpty()) {
            return;
        }
        String dir = currentDir;
        List<RemoteFileEntry> targets = List.copyOf(leftoverTempEntries);
        if (!UiDialogs.confirmCleanupLeftoverTempFiles(getWindow(), dir, targets)) {
            return;
        }
        statusLabel.setText("正在清理 " + targets.size() + " 个遗留上传临时文件...");
        ctx.getBackgroundExecutor().submit(() -> {
            int cleaned = 0;
            StringBuilder errors = new StringBuilder();
            for (RemoteFileEntry entry : targets) {
                try {
                    ctx.getServerConnectionService().deleteManagedTempFile(entry.fullPath());
                    cleaned++;
                } catch (Exception ex) {
                    errors.append(entry.name()).append("：").append(ex.getMessage()).append('\n');
                }
            }
            int finalCleaned = cleaned;
            String errStr = errors.toString().trim();
            dirCache.remove(dir);
            Platform.runLater(() -> {
                navigateTo(dir, true);
                if (errStr.isEmpty()) {
                    statusLabel.setText("已安全清理 " + finalCleaned + " 个遗留上传临时文件。");
                } else {
                    statusLabel.setText("已清理 " + finalCleaned + " 个临时文件，部分清理失败。");
                    UiDialogs.showError(getWindow(), "部分临时文件清理失败",
                            "成功清理 " + finalCleaned + " 个，其余失败：", errStr);
                }
            });
        });
    }

    private void scheduleQueueRefresh() {
        if (queueRefreshScheduled.compareAndSet(false, true)) {
            Platform.runLater(() -> {
                queueRefreshScheduled.set(false);
                uploadQueueList.refresh();
            });
        }
    }

    private HBox buildToolbar() {
        HBox bar = new HBox(8);
        bar.setAlignment(Pos.CENTER_LEFT);

        upBtn.getStyleClass().add("secondary-button");
        upBtn.setMinWidth(Region.USE_PREF_SIZE);
        upBtn.setOnAction(e -> goParentDir());

        refreshBtn.getStyleClass().add("secondary-button");
        refreshBtn.setMinWidth(Region.USE_PREF_SIZE);
        refreshBtn.setOnAction(e -> refreshRemoteDirectory());

        mkdirBtn.getStyleClass().add("secondary-button");
        mkdirBtn.setMinWidth(Region.USE_PREF_SIZE);
        mkdirBtn.setOnAction(e -> createRemoteFolder());

        chooseUploadBtn.getStyleClass().add("primary-button");
        chooseUploadBtn.setMinWidth(Region.USE_PREF_SIZE);
        chooseUploadBtn.setOnAction(e -> chooseAndUploadFiles());

        chooseUploadDirBtn.getStyleClass().add("secondary-button");
        chooseUploadDirBtn.setMinWidth(Region.USE_PREF_SIZE);
        chooseUploadDirBtn.setOnAction(e -> chooseAndUploadDirectory());

        downloadBtn.getStyleClass().add("secondary-button");
        downloadBtn.setMinWidth(Region.USE_PREF_SIZE);
        downloadBtn.setDisable(true);
        downloadBtn.setOnAction(e -> downloadSelectedFile());

        deleteBtn.getStyleClass().add("danger-button");
        deleteBtn.setMinWidth(Region.USE_PREF_SIZE);
        deleteBtn.setDisable(true);
        deleteBtn.setOnAction(e -> deleteSelectedFile());

        showHiddenCheck.selectedProperty().addListener((obs, o, n) -> applyHiddenFilter());

        bar.getChildren().addAll(
                upBtn, refreshBtn, mkdirBtn, chooseUploadBtn, chooseUploadDirBtn, downloadBtn, deleteBtn, showHiddenCheck);
        return bar;
    }

    private HBox buildPathBar() {
        HBox bar = new HBox(8);
        bar.setAlignment(Pos.CENTER_LEFT);
        breadcrumbBar.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(pathField, Priority.ALWAYS);
        pathField.setOnAction(e -> navigateTo(pathField.getText().trim(), false));
        goBtn.getStyleClass().add("secondary-button");
        goBtn.setOnAction(e -> navigateTo(pathField.getText().trim(), false));
        bar.getChildren().addAll(new Label("远程路径："), breadcrumbBar, pathField, goBtn);
        return bar;
    }

    @SuppressWarnings("unchecked")
    private VBox buildRemoteBrowserPane() {
        VBox box = new VBox(8);
        box.setPadding(new Insets(10));
        box.getStyleClass().add("card");

        Label lbl = new Label("远程文件列表（双击进入目录，支持直接拖入本地文件或文件夹上传）");
        lbl.getStyleClass().add("section-title");

        TableColumn<RemoteFileRow, String> nameCol = new TableColumn<>("名称");
        nameCol.setCellValueFactory(c -> c.getValue().displayName);
        nameCol.setPrefWidth(260);

        TableColumn<RemoteFileRow, String> sizeCol = new TableColumn<>("大小");
        sizeCol.setCellValueFactory(c -> c.getValue().sizeText);
        sizeCol.setPrefWidth(95);

        TableColumn<RemoteFileRow, String> permCol = new TableColumn<>("权限");
        permCol.setCellValueFactory(c -> c.getValue().permissionsText);
        permCol.setPrefWidth(95);

        TableColumn<RemoteFileRow, String> timeCol = new TableColumn<>("修改时间");
        timeCol.setCellValueFactory(c -> c.getValue().modifiedText);
        timeCol.setPrefWidth(135);

        fileTable.getColumns().setAll(nameCol, sizeCol, permCol, timeCol);
        fileTable.setPlaceholder(new Label("未连接服务器或目录为空"));
        fileTable.getSelectionModel().selectedItemProperty().addListener((obs, o, sel) -> {
            boolean connected = ctx.getServerConnectionService().isConnected();
            boolean isRegularFile = connected && sel != null && !sel.entry.directory();
            downloadBtn.setDisable(!isRegularFile);
            deleteBtn.setDisable(!isRegularFile);
        });

        MenuItem downloadItem = new MenuItem("下载此文件...");
        downloadItem.setOnAction(e -> downloadSelectedFile());
        MenuItem deleteItem = new MenuItem("删除此文件...");
        deleteItem.setOnAction(e -> deleteSelectedFile());
        MenuItem refreshItem = new MenuItem("刷新目录");
        refreshItem.setOnAction(e -> refreshRemoteDirectory());
        ContextMenu contextMenu = new ContextMenu(downloadItem, deleteItem, refreshItem);
        contextMenu.setOnShowing(e -> {
            boolean connected = ctx.getServerConnectionService().isConnected();
            RemoteFileRow sel = fileTable.getSelectionModel().getSelectedItem();
            boolean isFile = connected && sel != null && !sel.entry.directory();
            downloadItem.setDisable(!isFile);
            deleteItem.setDisable(!isFile);
            refreshItem.setDisable(!connected);
        });
        fileTable.setContextMenu(contextMenu);

        fileTable.setRowFactory(tv -> {
            TableRow<RemoteFileRow> row = new TableRow<>();
            row.setOnMouseClicked(event -> {
                if (event.getClickCount() == 2 && !row.isEmpty()) {
                    RemoteFileEntry entry = row.getItem().entry;
                    if (entry.directory()) {
                        navigateTo(entry.fullPath(), false);
                    }
                }
            });
            return row;
        });
        installDropHandler(fileTable);
        VBox.setVgrow(fileTable, Priority.ALWAYS);

        box.getChildren().addAll(lbl, fileTable);
        return box;
    }

    private VBox buildUploadQueuePane() {
        VBox box = new VBox(10);
        box.setPadding(new Insets(10));
        box.getStyleClass().add("card");

        ToggleGroup tabGroup = new ToggleGroup();
        queueTabBtn.setToggleGroup(tabGroup);
        historyTabBtn.setToggleGroup(tabGroup);
        queueTabBtn.setSelected(true);
        queueTabBtn.setOnAction(e -> {
            if (!queueTabBtn.isSelected()) queueTabBtn.setSelected(true);
            switchRightPane(false);
        });
        historyTabBtn.setOnAction(e -> {
            if (!historyTabBtn.isSelected()) historyTabBtn.setSelected(true);
            switchRightPane(true);
        });

        HBox tabHeader = new HBox(8, queueTabBtn, historyTabBtn);
        tabHeader.setAlignment(Pos.CENTER_LEFT);

        // --- Tab 1: Upload Queue ---
        dropZone.getStyleClass().add("drop-zone");
        dropZone.setAlignment(Pos.CENTER);
        dropHint.getStyleClass().add("muted-text");
        dropHint.setWrapText(true);
        dropZone.getChildren().add(dropHint);
        installDropHandler(dropZone);

        uploadQueueList.setPlaceholder(new Label("暂无上传任务"));
        // Reuse child controls inside ListCell instead of recreating subtrees on every progress update
        uploadQueueList.setCellFactory(lv -> new ListCell<>() {
            private final VBox cellBox = new VBox(4);
            private final Label nameLbl = new Label();
            private final Label statusLbl = new Label();
            private final Label pathLbl = new Label();
            private final ProgressBar bar = new ProgressBar(0);
            private final Label errLbl = new Label();

            {
                cellBox.setPadding(new Insets(4));
                nameLbl.setStyle("-fx-font-weight: bold;");
                statusLbl.getStyleClass().add("badge");
                HBox top = new HBox(8, nameLbl, statusLbl);
                top.setAlignment(Pos.CENTER_LEFT);
                pathLbl.getStyleClass().add("muted-text");
                bar.setMaxWidth(Double.MAX_VALUE);
                bar.setPrefHeight(10);
                errLbl.setWrapText(true);
                cellBox.getChildren().addAll(top, pathLbl, bar, errLbl);
            }

            @Override
            protected void updateItem(UploadTask task, boolean empty) {
                super.updateItem(task, empty);
                if (empty || task == null) {
                    setGraphic(null);
                    setText(null);
                    setTooltip(null);
                    return;
                }
                String prefix = task.getBatchId() != null ? "📁 " : "";
                nameLbl.setText(prefix + task.getTargetFileName() + " (" + formatSize(task.getTotalBytes()) + ")");
                statusLbl.setText(task.getStatus().getDisplayName());
                statusLbl.getStyleClass().removeAll("badge-connected", "badge-error", "badge-warning", "badge-disconnected");
                if (task.getStatus() == UploadStatus.COMPLETED) {
                    statusLbl.getStyleClass().add("badge-connected");
                } else if (task.getStatus() == UploadStatus.FAILED) {
                    statusLbl.getStyleClass().add("badge-error");
                } else if (task.getStatus() == UploadStatus.CHECKING
                        || task.getStatus() == UploadStatus.CONFLICT_WAIT
                        || task.getStatus() == UploadStatus.UPLOADING
                        || task.getStatus() == UploadStatus.VERIFYING
                        || task.getStatus() == UploadStatus.REPLACING) {
                    statusLbl.getStyleClass().add("badge-warning");
                } else {
                    statusLbl.getStyleClass().add("badge-disconnected");
                }
                pathLbl.setText("目标：" + task.getTargetFullPath());
                bar.setProgress(task.getProgress());

                String detail = (task.getStatus() == UploadStatus.COMPLETED && task.getResultSummary() != null && !task.getResultSummary().isBlank())
                        ? task.getResultSummary()
                        : task.getErrorSummary();
                boolean hasDetail = detail != null && !detail.isBlank();
                errLbl.setVisible(hasDetail);
                errLbl.setManaged(hasDetail);
                if (hasDetail) {
                    errLbl.setText(detail);
                    errLbl.getStyleClass().removeAll("upload-error-text", "upload-muted-text");
                    errLbl.getStyleClass().add(task.getStatus() == UploadStatus.FAILED
                            ? "upload-error-text" : "upload-muted-text");
                }
                if (task.getLocalSha256() != null && !task.getLocalSha256().isBlank()) {
                    setTooltip(new Tooltip("本地 SHA-256: " + task.getLocalSha256()
                            + (task.getRemoteSha256() != null ? "\n远程 SHA-256: " + task.getRemoteSha256() : "")));
                } else {
                    setTooltip(null);
                }
                setGraphic(cellBox);
            }
        });
        VBox.setVgrow(uploadQueueList, Priority.ALWAYS);

        Button cancelCurrentBtn = new Button("取消当前");
        cancelCurrentBtn.getStyleClass().add("secondary-button");
        cancelCurrentBtn.setOnAction(e -> ctx.getFileUploadService().cancelCurrent());

        Button cancelAllBtn = new Button("取消全部");
        cancelAllBtn.getStyleClass().add("secondary-button");
        cancelAllBtn.setOnAction(e -> ctx.getFileUploadService().cancelAll());

        Button retryFailedBtn = new Button("重试失败项");
        retryFailedBtn.getStyleClass().add("secondary-button");
        retryFailedBtn.setOnAction(e -> {
            int retried = ctx.getFileUploadService().retryFailed();
            statusLabel.setText(retried > 0 ? "已重新加入 " + retried + " 个失败任务。" : "当前没有需要重试的失败项。");
        });

        Button clearBtn = new Button("清理已完成");
        clearBtn.getStyleClass().add("secondary-button");
        clearBtn.setOnAction(e -> {
            ctx.getFileUploadService().clearFinished();
            uploadItems.setAll(ctx.getFileUploadService().getTasks());
        });

        HBox queueActions = new HBox(8, cancelCurrentBtn, cancelAllBtn, retryFailedBtn, clearBtn);
        queueContainer.getChildren().setAll(dropZone, uploadQueueList, queueActions);
        VBox.setVgrow(queueContainer, Priority.ALWAYS);

        // --- Tab 2: Upload History (P2-3) ---
        buildHistoryContainer();

        StackPane tabBody = new StackPane(queueContainer, historyContainer);
        VBox.setVgrow(tabBody, Priority.ALWAYS);
        switchRightPane(false);

        box.getChildren().addAll(tabHeader, tabBody);
        return box;
    }

    private void switchRightPane(boolean showHistory) {
        queueTabBtn.setSelected(!showHistory);
        historyTabBtn.setSelected(showHistory);
        queueContainer.setVisible(!showHistory);
        queueContainer.setManaged(!showHistory);
        historyContainer.setVisible(showHistory);
        historyContainer.setManaged(showHistory);
        if (showHistory) {
            scheduleHistoryRefresh();
        }
    }

    private void buildHistoryContainer() {
        historySummaryLabel.getStyleClass().add("muted-text");
        HBox.setHgrow(historySummaryLabel, Priority.ALWAYS);

        Button refreshHistBtn = new Button("刷新历史");
        refreshHistBtn.getStyleClass().add("secondary-button");
        refreshHistBtn.setMinWidth(Region.USE_PREF_SIZE);
        refreshHistBtn.setOnAction(e -> scheduleHistoryRefresh());

        HBox histHeader = new HBox(8, historySummaryLabel, refreshHistBtn);
        histHeader.setAlignment(Pos.CENTER_LEFT);

        // Pinned "Needs Attention" group (R2-REQ-001 + R2-REQ-005): NEVER truncated by 120-row limit or retention
        attentionHeaderLabel.getStyleClass().add("warning-strong-text");
        attentionListView.setCellFactory(lv -> createHistoryCell());
        attentionListView.setMaxHeight(190);
        attentionListView.getSelectionModel().selectedItemProperty().addListener((obs, o, n) -> {
            if (syncingHistorySelection) return;
            if (n != null) {
                syncingHistorySelection = true;
                try {
                    historyListView.getSelectionModel().clearSelection();
                } finally {
                    syncingHistorySelection = false;
                }
            }
            syncHistoryActionButtons();
        });
        attentionSection.getChildren().setAll(attentionHeaderLabel, attentionListView);
        attentionSection.setVisible(false);
        attentionSection.setManaged(false);

        historyListView.setPlaceholder(new Label("暂无历史上传记录"));
        historyListView.setCellFactory(lv -> createHistoryCell());
        historyListView.getSelectionModel().selectedItemProperty().addListener((obs, o, n) -> {
            if (syncingHistorySelection) return;
            if (n != null) {
                syncingHistorySelection = true;
                try {
                    attentionListView.getSelectionModel().clearSelection();
                } finally {
                    syncingHistorySelection = false;
                }
            }
            syncHistoryActionButtons();
        });
        VBox.setVgrow(historyListView, Priority.ALWAYS);

        ContextMenu histMenu = buildHistoryContextMenu();
        historyListView.setContextMenu(histMenu);
        attentionListView.setContextMenu(histMenu);

        resumeCapabilityLabel.getStyleClass().add("muted-text");
        resumeCapabilityLabel.setWrapText(true);

        historyRecoverBtn.getStyleClass().add("danger-button");
        historyRecoverBtn.setMinWidth(Region.USE_PREF_SIZE);
        historyRecoverBtn.setOnAction(e -> recoverSelectedHistory());

        historyReuploadBtn.getStyleClass().add("primary-button");
        historyReuploadBtn.setMinWidth(Region.USE_PREF_SIZE);
        historyReuploadBtn.setOnAction(e -> reuploadSelectedHistory());

        historyCrossServerBtn.getStyleClass().add("secondary-button");
        historyCrossServerBtn.setMinWidth(Region.USE_PREF_SIZE);
        historyCrossServerBtn.setOnAction(e -> uploadSelectedHistoryToCurrentServer());

        historyResumeBtn.getStyleClass().add("secondary-button");
        historyResumeBtn.setMinWidth(Region.USE_PREF_SIZE);
        historyResumeBtn.setOnAction(e -> resumeSelectedHistory(ResumeMode.SHA256_VERIFIED));

        historySizeResumeBtn.getStyleClass().add("secondary-button");
        historySizeResumeBtn.setMinWidth(Region.USE_PREF_SIZE);
        historySizeResumeBtn.setTooltip(new Tooltip("仅校验总大小，不能证明内容一致（高风险）"));
        historySizeResumeBtn.setOnAction(e -> resumeSelectedHistory(ResumeMode.SIZE_ONLY));

        historyCleanupTempBtn.getStyleClass().add("danger-button");
        historyCleanupTempBtn.setMinWidth(Region.USE_PREF_SIZE);
        historyCleanupTempBtn.setOnAction(e -> cleanupSelectedHistoryTemp());

        HBox primaryActions = new HBox(6, historyRecoverBtn, historyReuploadBtn, historyCrossServerBtn);
        primaryActions.setAlignment(Pos.CENTER_LEFT);
        HBox resumeActions = new HBox(6, historyResumeBtn, historySizeResumeBtn, historyCleanupTempBtn);
        resumeActions.setAlignment(Pos.CENTER_LEFT);

        historyContainer.getChildren().setAll(
                histHeader, attentionSection, historyListView, resumeCapabilityLabel, primaryActions, resumeActions);
        VBox.setVgrow(historyContainer, Priority.ALWAYS);
        syncHistoryActionButtons();
    }

    private ContextMenu buildHistoryContextMenu() {
        MenuItem recoverMenu = new MenuItem("核查并恢复未完成发布...");
        recoverMenu.setOnAction(e -> recoverSelectedHistory());
        MenuItem reuploadMenu = new MenuItem("再次上传到原服务器");
        reuploadMenu.setOnAction(e -> reuploadSelectedHistory());
        MenuItem crossServerMenu = new MenuItem("上传到当前服务器...");
        crossServerMenu.setOnAction(e -> uploadSelectedHistoryToCurrentServer());
        MenuItem safeResumeMenu = new MenuItem("安全续传（SHA-256 校验）");
        safeResumeMenu.setOnAction(e -> resumeSelectedHistory(ResumeMode.SHA256_VERIFIED));
        MenuItem sizeResumeMenu = new MenuItem("仅按大小续传（高风险）...");
        sizeResumeMenu.setOnAction(e -> resumeSelectedHistory(ResumeMode.SIZE_ONLY));
        MenuItem cleanupMenu = new MenuItem("清理残留 .part 临时文件");
        cleanupMenu.setOnAction(e -> cleanupSelectedHistoryTemp());
        MenuItem copyHashMenu = new MenuItem("复制本地 SHA-256 摘要");
        copyHashMenu.setOnAction(e -> {
            UploadJobRecord rec = getSelectedHistoryRecord();
            if (rec != null && rec.localSha256() != null && !rec.localSha256().isBlank()) {
                ClipboardContent cc = new ClipboardContent();
                cc.putString(rec.localSha256());
                Clipboard.getSystemClipboard().setContent(cc);
                statusLabel.setText("已复制 SHA-256：" + rec.localSha256());
            }
        });
        ContextMenu histMenu = new ContextMenu(
                recoverMenu, reuploadMenu, crossServerMenu, safeResumeMenu, sizeResumeMenu, cleanupMenu, copyHashMenu);
        histMenu.setOnShowing(e -> {
            boolean connected = ctx.getServerConnectionService().isConnected();
            UploadJobRecord rec = getSelectedHistoryRecord();
            boolean hasLeftover = rec != null && rec.hasLeftoverTempFile();
            boolean shaEnabled = ctx.getFileUploadService().isVerifySha256Enabled();
            boolean safeCapable = connected && shaEnabled && cachedServerSha256Cap != UploadVerificationMethod.SIZE_ONLY;
            recoverMenu.setDisable(!connected || rec == null || !rec.needsPublishRecovery());
            reuploadMenu.setDisable(!connected || rec == null);
            crossServerMenu.setDisable(!connected || rec == null);
            safeResumeMenu.setDisable(!safeCapable || !hasLeftover);
            sizeResumeMenu.setDisable(!connected || !hasLeftover);
            cleanupMenu.setDisable(!connected || !hasLeftover);
            copyHashMenu.setDisable(rec == null || rec.localSha256() == null || rec.localSha256().isBlank());
        });
        return histMenu;
    }

    private ListCell<UploadJobRecord> createHistoryCell() {
        return new ListCell<>() {
            private final VBox cellBox = new VBox(3);
            private final Label titleLbl = new Label();
            private final Label statusBadge = new Label();
            private final Label verifyBadge = new Label();
            private final Label recoveryBadge = new Label("需恢复发布");
            private final Label tempBadge = new Label("残留 .part");
            private final Label pathLbl = new Label();
            private final Label metaLbl = new Label();
            private final Label summaryLbl = new Label();

            {
                cellBox.setPadding(new Insets(5, 4, 5, 4));
                titleLbl.setStyle("-fx-font-weight: bold;");
                statusBadge.getStyleClass().add("badge");
                verifyBadge.getStyleClass().add("badge");
                recoveryBadge.getStyleClass().addAll("badge", "badge-error");
                tempBadge.getStyleClass().addAll("badge", "badge-warning");
                HBox top = new HBox(6, titleLbl, statusBadge, verifyBadge, recoveryBadge, tempBadge);
                top.setAlignment(Pos.CENTER_LEFT);
                pathLbl.getStyleClass().add("muted-text");
                metaLbl.getStyleClass().add("upload-muted-text");
                summaryLbl.setWrapText(true);
                cellBox.getChildren().addAll(top, pathLbl, metaLbl, summaryLbl);
            }

            @Override
            protected void updateItem(UploadJobRecord rec, boolean empty) {
                super.updateItem(rec, empty);
                if (empty || rec == null) {
                    setGraphic(null);
                    setText(null);
                    setTooltip(null);
                    return;
                }
                String srv = (rec.serverNameSnapshot() == null || rec.serverNameSnapshot().isBlank())
                        ? "未知服务器" : rec.serverNameSnapshot();
                titleLbl.setText("[" + srv + "] " + rec.finalName() + " (" + formatSize(rec.totalBytes()) + ")");

                statusBadge.setText(formatHistoryStatus(rec.status()));
                statusBadge.getStyleClass().removeAll("badge-connected", "badge-error", "badge-warning", "badge-disconnected");
                if ("COMPLETED".equals(rec.status())) {
                    statusBadge.getStyleClass().add("badge-connected");
                } else if ("FAILED".equals(rec.status())) {
                    statusBadge.getStyleClass().add("badge-error");
                } else if ("INTERRUPTED".equals(rec.status())) {
                    statusBadge.getStyleClass().add("badge-warning");
                } else {
                    statusBadge.getStyleClass().add("badge-disconnected");
                }

                UploadVerificationStatus vs = rec.verificationStatus() == null
                        ? UploadVerificationStatus.NONE : rec.verificationStatus();
                UploadVerificationMethod vm = rec.verificationMethod() == null
                        ? UploadVerificationMethod.NONE : rec.verificationMethod();
                boolean showVerify = vs != UploadVerificationStatus.NONE;
                verifyBadge.setVisible(showVerify);
                verifyBadge.setManaged(showVerify);
                if (showVerify) {
                    verifyBadge.setText(vs == UploadVerificationStatus.SHA256_VERIFIED
                            ? "SHA-256 ✓" : "仅大小校验");
                    verifyBadge.getStyleClass().removeAll("badge-connected", "badge-disconnected", "badge-warning");
                    verifyBadge.getStyleClass().add(vs == UploadVerificationStatus.SHA256_VERIFIED
                            ? "badge-connected" : "badge-disconnected");
                }

                boolean needsRec = rec.needsPublishRecovery();
                recoveryBadge.setVisible(needsRec);
                recoveryBadge.setManaged(needsRec);

                boolean hasTemp = rec.hasLeftoverTempFile();
                tempBadge.setVisible(hasTemp);
                tempBadge.setManaged(hasTemp);

                pathLbl.setText("目标：" + rec.targetFullPath() + "  ←  " + rec.localPath());

                String timeStr = rec.createdAt() != null ? TIME_FMT.format(rec.createdAt()) : "-";
                String durStr = rec.durationMillis() > 0 ? String.format("%.1fs", rec.durationMillis() / 1000.0) : "<0.1s";
                StringBuilder meta = new StringBuilder(timeStr)
                        .append(" · 耗时 ").append(durStr)
                        .append(" · 校验：").append(vm.getDisplayName());
                if (rec.publishPhase() != null && rec.publishPhase() != PublishPhase.NONE && rec.publishPhase() != PublishPhase.COMPLETED) {
                    meta.append(" · 阶段：").append(rec.publishPhase().getDisplayName());
                }
                if (rec.localSha256() != null && !rec.localSha256().isBlank()) {
                    String shortHash = rec.localSha256().length() > 12
                            ? rec.localSha256().substring(0, 12) + "…" : rec.localSha256();
                    meta.append(" · sha256:").append(shortHash);
                }
                metaLbl.setText(meta.toString());

                String err = (rec.recoveryReason() != null && !rec.recoveryReason().isBlank() && needsRec)
                        ? rec.recoveryReason()
                        : rec.errorSummary();
                boolean hasErr = err != null && !err.isBlank();
                summaryLbl.setVisible(hasErr);
                summaryLbl.setManaged(hasErr);
                if (hasErr) {
                    summaryLbl.setText(err);
                    summaryLbl.getStyleClass().removeAll("upload-error-text", "upload-muted-text");
                    summaryLbl.getStyleClass().add(
                            (needsRec || "FAILED".equals(rec.status()) || "INTERRUPTED".equals(rec.status()))
                                    ? "upload-error-text" : "upload-muted-text");
                }

                StringBuilder tip = new StringBuilder("目标路径：").append(rec.targetFullPath())
                        .append("\n本地路径：").append(rec.localPath())
                        .append("\n发布阶段：").append(rec.publishPhase().getDisplayName());
                if (rec.localSha256() != null && !rec.localSha256().isBlank()) {
                    tip.append("\n本地 SHA-256：").append(rec.localSha256());
                }
                if (rec.remoteSha256() != null && !rec.remoteSha256().isBlank()) {
                    tip.append("\n远程 SHA-256：").append(rec.remoteSha256());
                }
                if (rec.backupRemotePath() != null && !rec.backupRemotePath().isBlank()) {
                    tip.append("\n旧文件备份：").append(rec.backupRemotePath());
                }
                if (rec.tempRemotePath() != null && !rec.tempRemotePath().isBlank()) {
                    tip.append("\n残留临时文件：").append(rec.tempRemotePath());
                }
                setTooltip(new Tooltip(tip.toString()));
                setGraphic(cellBox);
            }
        };
    }

    private UploadJobRecord getSelectedHistoryRecord() {
        UploadJobRecord att = attentionListView.getSelectionModel().getSelectedItem();
        if (att != null) return att;
        return historyListView.getSelectionModel().getSelectedItem();
    }

    private void syncHistoryActionButtons() {
        boolean connected = ctx.getServerConnectionService().isConnected();
        UploadJobRecord rec = getSelectedHistoryRecord();
        boolean hasLeftover = rec != null && rec.hasLeftoverTempFile();
        boolean needsRecovery = rec != null && rec.needsPublishRecovery();
        boolean shaEnabled = ctx.getFileUploadService().isVerifySha256Enabled();
        boolean serverSupportsSha = connected && cachedServerSha256Cap != UploadVerificationMethod.SIZE_ONLY;
        boolean safeResumeReady = connected && shaEnabled && serverSupportsSha;

        if (!connected) {
            resumeCapabilityLabel.setText("未连接服务器：恢复、再次上传与续传操作已禁用");
        } else if (safeResumeReady) {
            resumeCapabilityLabel.setText("续传校验状态：SHA-256 内容校验已开启（" + cachedServerSha256Cap.getDisplayName() + "）");
        } else if (!shaEnabled) {
            resumeCapabilityLabel.setText("续传校验状态：未启用内容校验，安全续传已禁用（可在设置开启 SHA-256，或显式点击“仅按大小续传”）");
        } else {
            resumeCapabilityLabel.setText("续传校验状态：当前服务端不支持 SHA-256 校验，安全续传已禁用（仅按大小续传不能证明内容一致）");
        }

        historyRecoverBtn.setVisible(needsRecovery);
        historyRecoverBtn.setManaged(needsRecovery);
        historyRecoverBtn.setDisable(!connected || !needsRecovery);

        historyReuploadBtn.setDisable(!connected || rec == null);
        historyCrossServerBtn.setDisable(!connected || rec == null);

        historyResumeBtn.setDisable(!safeResumeReady || !hasLeftover);
        historyResumeBtn.setTooltip(safeResumeReady
                ? new Tooltip("SHA-256 内容校验已开启：续传完成后将严格校验摘要")
                : new Tooltip("未启用内容校验或服务端不支持 SHA-256，安全续传已禁用"));

        boolean showSizeOnlyBtn = hasLeftover && !safeResumeReady;
        historySizeResumeBtn.setVisible(showSizeOnlyBtn);
        historySizeResumeBtn.setManaged(showSizeOnlyBtn);
        historySizeResumeBtn.setDisable(!connected || !hasLeftover);

        historyCleanupTempBtn.setDisable(!connected || !hasLeftover);
    }

    private String formatHistoryStatus(String raw) {
        if (raw == null) return "未知";
        return switch (raw) {
            case "COMPLETED" -> "已完成";
            case "FAILED" -> "失败";
            case "INTERRUPTED" -> "已中断";
            case "CANCELLED" -> "已取消";
            case "SKIPPED" -> "已跳过";
            case "UPLOADING" -> "上传中";
            case "VERIFYING" -> "校验中";
            case "REPLACING" -> "替换中";
            default -> raw;
        };
    }

    private void recoverSelectedHistory() {
        UploadJobRecord rec = getSelectedHistoryRecord();
        if (rec == null || !rec.needsPublishRecovery()) return;
        statusLabel.setText("正在检查远程备份与正式路径状态：" + rec.targetFullPath() + " ...");
        ctx.getBackgroundExecutor().submit(() -> {
            try {
                PublishRecoveryInspection inspection = ctx.getFileUploadService().inspectPublishRecovery(rec);
                Platform.runLater(() -> {
                    Optional<UiDialogs.RecoveryChoice> choiceOpt = UiDialogs.showPublishRecoveryDialog(getWindow(), inspection);
                    if (choiceOpt.isEmpty()) {
                        statusLabel.setText("已暂缓恢复操作，旧文件备份仍受保护保留。");
                        return;
                    }
                    executeRecoveryChoice(rec, inspection, choiceOpt.get());
                });
            } catch (SftpException ex) {
                Platform.runLater(() -> UiDialogs.showError(getWindow(), "无法核查恢复状态", ex.getUserMessage(), ex.getTechnicalDetail()));
            } catch (Exception ex) {
                Platform.runLater(() -> UiDialogs.showError(getWindow(), "无法核查恢复状态", ex.getMessage(), ex.toString()));
            }
        });
    }

    private void executeRecoveryChoice(UploadJobRecord rec,
                                       PublishRecoveryInspection inspection,
                                       UiDialogs.RecoveryChoice choice) {
        statusLabel.setText("正在执行恢复操作：" + rec.targetFullPath() + " ...");
        ctx.getBackgroundExecutor().submit(() -> {
            try {
                String doneMsg;
                switch (choice) {
                    case RESTORE_BACKUP -> {
                        ctx.getFileUploadService().recoverRestoreBackup(rec, inspection.targetExists());
                        doneMsg = "已从备份成功恢复旧文件：" + rec.targetFullPath();
                    }
                    case CONTINUE_PUBLISH -> {
                        SafeUploadResult res = ctx.getFileUploadService().recoverContinuePublish(rec);
                        doneMsg = "已完成续发：" + rec.targetFullPath() + "（" + res.toUserSummary() + "）";
                    }
                    case CONFIRM_COMPLETE_CLEAN_TEMP -> {
                        ctx.getFileUploadService().recoverConfirmTargetComplete(rec, true);
                        doneMsg = "已确认正式文件有效并清理临时文件：" + rec.targetFullPath();
                    }
                    case CONFIRM_COMPLETE_KEEP_TEMP -> {
                        ctx.getFileUploadService().recoverConfirmTargetComplete(rec, false);
                        doneMsg = "已确认正式文件有效并结束恢复标记：" + rec.targetFullPath();
                    }
                    default -> doneMsg = "恢复完成";
                }
                dirCache.remove(rec.remoteDirectory());
                Platform.runLater(() -> {
                    statusLabel.setText(doneMsg);
                    UiDialogs.showInfo(getWindow(), "发布恢复完成", doneMsg, rec.targetFullPath());
                    if (rec.remoteDirectory().equals(currentDir)) {
                        navigateTo(currentDir, true);
                    }
                    scheduleHistoryRefresh();
                });
            } catch (SftpException ex) {
                Platform.runLater(() -> UiDialogs.showError(getWindow(), "执行恢复失败", ex.getUserMessage(), ex.getTechnicalDetail()));
            } catch (Exception ex) {
                Platform.runLater(() -> UiDialogs.showError(getWindow(), "执行恢复失败", ex.getMessage(), ex.toString()));
            }
        });
    }

    private void reuploadSelectedHistory() {
        UploadJobRecord rec = getSelectedHistoryRecord();
        if (rec == null) return;
        try {
            UploadTask task = ctx.getFileUploadService().reuploadFromHistory(rec);
            if (!uploadItems.contains(task)) {
                uploadItems.add(task);
            }
            switchRightPane(false);
            statusLabel.setText("已从历史重新加入上传队列：" + rec.finalName() + "（将重新执行同名冲突检查）");
        } catch (SftpException ex) {
            UiDialogs.showError(getWindow(), "无法再次上传", ex.getUserMessage(), ex.getTechnicalDetail());
        } catch (Exception ex) {
            UiDialogs.showError(getWindow(), "无法再次上传", ex.getMessage(), null);
        }
    }

    private void uploadSelectedHistoryToCurrentServer() {
        UploadJobRecord rec = getSelectedHistoryRecord();
        if (rec == null) return;
        if (!ctx.getServerConnectionService().isConnected()) {
            UiDialogs.showError(getWindow(), "未连接", "请先连接目标服务器后再执行上传。", null);
            return;
        }
        String currSrvName = ctx.getServerConnectionService().getActiveServer() == null
                ? "当前服务器" : ctx.getServerConnectionService().getActiveServer().getName();
        Optional<UiDialogs.CrossServerTarget> confirmed = UiDialogs.showCrossServerUploadConfirmDialog(
                getWindow(), rec, currSrvName, currentDir);
        if (confirmed.isEmpty()) return;
        try {
            UiDialogs.CrossServerTarget target = confirmed.get();
            UploadTask task = ctx.getFileUploadService().uploadHistoryFileToCurrentServer(
                    rec, target.remoteDirectory(), target.fileName());
            if (!uploadItems.contains(task)) {
                uploadItems.add(task);
            }
            switchRightPane(false);
            statusLabel.setText("已提交跨服务器上传到 [" + currSrvName + "]：" + task.getTargetFullPath());
        } catch (SftpException ex) {
            UiDialogs.showError(getWindow(), "上传失败", ex.getUserMessage(), ex.getTechnicalDetail());
        } catch (Exception ex) {
            UiDialogs.showError(getWindow(), "上传失败", ex.getMessage(), null);
        }
    }

    private void resumeSelectedHistory(ResumeMode mode) {
        UploadJobRecord rec = getSelectedHistoryRecord();
        if (rec == null || !rec.hasLeftoverTempFile()) return;
        if (mode == ResumeMode.SIZE_ONLY) {
            if (!UiDialogs.confirmSizeOnlyResumeRisk(getWindow(), rec)) {
                return;
            }
        } else {
            boolean confirmed = UiDialogs.showConfirm(getWindow(),
                    "确认安全续传（SHA-256 校验）",
                    "从残留临时文件安全续传 " + rec.finalName() + "？",
                    "残留临时文件：" + rec.tempRemotePath()
                            + "\n校验方式：SHA-256 内容校验已开启（" + cachedServerSha256Cap.getDisplayName() + "）"
                            + "\n\n安全规则：将核对服务器 ID、目标路径、源文件大小与修改时间，续传完成后必须通过完整 SHA-256 校验才允许发布。");
            if (!confirmed) return;
        }
        try {
            UploadTask task = ctx.getFileUploadService().resumeFromHistory(rec, mode);
            if (!uploadItems.contains(task)) {
                uploadItems.add(task);
            }
            switchRightPane(false);
            statusLabel.setText("已启动" + (mode == ResumeMode.SHA256_VERIFIED ? "安全续传（SHA-256）" : "仅按大小续传")
                    + "：" + rec.finalName());
        } catch (SftpException ex) {
            UiDialogs.showError(getWindow(), "无法启动续传", ex.getUserMessage(), ex.getTechnicalDetail());
        } catch (Exception ex) {
            UiDialogs.showError(getWindow(), "无法启动续传", ex.getMessage(), null);
        }
    }

    private void cleanupSelectedHistoryTemp() {
        UploadJobRecord rec = getSelectedHistoryRecord();
        if (rec == null || !rec.hasLeftoverTempFile()) return;
        boolean confirmed = UiDialogs.showConfirm(getWindow(),
                "清理历史中断遗留临时文件",
                "确认删除远程临时文件？",
                "仅删除应用生成的临时文件：\n" + rec.tempRemotePath() + "\n\n不会影响任何正式业务文件。");
        if (!confirmed) return;

        statusLabel.setText("正在清理临时文件 " + rec.tempRemotePath() + " ...");
        ctx.getBackgroundExecutor().submit(() -> {
            try {
                ctx.getFileUploadService().cleanupInterruptedTempJob(rec);
                dirCache.remove(rec.remoteDirectory());
                Platform.runLater(() -> {
                    statusLabel.setText("已安全清理残留临时文件：" + rec.tempRemotePath());
                    if (rec.remoteDirectory().equals(currentDir)) {
                        navigateTo(currentDir, true);
                    }
                    scheduleHistoryRefresh();
                });
            } catch (SftpException ex) {
                Platform.runLater(() -> UiDialogs.showError(getWindow(), "清理临时文件失败", ex.getUserMessage(), ex.getTechnicalDetail()));
            } catch (Exception ex) {
                Platform.runLater(() -> UiDialogs.showError(getWindow(), "清理临时文件失败", ex.getMessage(), ex.toString()));
            }
        });
    }

    private void installDropHandler(javafx.scene.Node node) {
        node.setOnDragOver(event -> {
            Dragboard db = event.getDragboard();
            if (db.hasFiles() && ctx.getServerConnectionService().isConnected()) {
                event.acceptTransferModes(TransferMode.COPY);
                if (!dropZone.getStyleClass().contains("drop-zone-active")) {
                    dropZone.getStyleClass().add("drop-zone-active");
                }
            }
            event.consume();
        });
        node.setOnDragExited(event -> dropZone.getStyleClass().remove("drop-zone-active"));
        node.setOnDragDropped(event -> {
            Dragboard db = event.getDragboard();
            boolean success = false;
            if (db.hasFiles()) {
                List<Path> regularFiles = new ArrayList<>();
                List<Path> directories = new ArrayList<>();
                int skippedSymlinks = 0;
                for (File f : db.getFiles()) {
                    Path p = f.toPath();
                    if (Files.isSymbolicLink(p)) {
                        skippedSymlinks++;
                        continue;
                    }
                    if (Files.isDirectory(p)) {
                        directories.add(p);
                    } else if (Files.isRegularFile(p)) {
                        regularFiles.add(p);
                    }
                }
                if (!regularFiles.isEmpty()) {
                    enqueueUpload(regularFiles);
                    success = true;
                }
                if (!directories.isEmpty()) {
                    success = true;
                    // Run previews sequentially on FX thread after drop completes
                    Platform.runLater(() -> {
                        for (Path dir : directories) {
                            openDirectoryUploadPreview(dir);
                        }
                    });
                }
                if (!success && skippedSymlinks > 0) {
                    statusLabel.setText("已按安全策略跳过 " + skippedSymlinks + " 个符号链接，未执行上传。");
                }
            }
            dropZone.getStyleClass().remove("drop-zone-active");
            event.setDropCompleted(success);
            event.consume();
        });
    }

    public void onServerConnected() {
        dirCache.clear();
        hasLoadedOnce = false;
        String initDir = ctx.getServerConnectionService().getCurrentRemoteDir();
        navigateTo(initDir == null || initDir.isBlank() ? "/" : initDir, true);
    }

    public void onServerDisconnected() {
        dirCache.clear();
        hasLoadedOnce = false;
        lastFetchedRows = List.of();
        leftoverTempEntries = List.of();
        leftoverTempBanner.setVisible(false);
        leftoverTempBanner.setManaged(false);
        remoteRows.clear();
        statusLabel.setText("未连接 SFTP 服务器，请先在“服务器”页面连接。");
    }

    /**
     * Called when user switches to the File Management tab.
     * Avoids redundant remote SFTP round-trips when the current directory is already loaded.
     */
    public void onTabActivated() {
        scheduleHistoryRefresh();
        if (!ctx.getServerConnectionService().isConnected()) {
            onServerDisconnected();
            return;
        }
        if (!hasLoadedOnce) {
            navigateTo(currentDir, false);
        }
    }

    public void refreshRemoteDirectory() {
        if (!ctx.getServerConnectionService().isConnected()) {
            onServerDisconnected();
            return;
        }
        dirCache.remove(currentDir);
        navigateTo(currentDir, true);
    }

    public void navigateTo(String targetPath) {
        navigateTo(targetPath, false);
    }

    public void navigateTo(String targetPath, boolean forceRefresh) {
        if (!ctx.getServerConnectionService().isConnected()) {
            statusLabel.setText("当前未连接服务器。");
            return;
        }
        String normalized = normalizePath(targetPath);
        long seq = navigationSeq.incrementAndGet();

        // Instant UI path feedback on frame 0
        currentDir = normalized;
        pathField.setText(normalized);
        rebuildBreadcrumbs(normalized);
        if (onRemoteDirChanged != null) {
            onRemoteDirChanged.accept(normalized);
        }

        // Instant zero-lag render from cache if previously visited
        if (!forceRefresh) {
            List<RemoteFileRow> cached = dirCache.get(normalized);
            if (cached != null) {
                hasLoadedOnce = true;
                lastFetchedRows = cached;
                fileTable.setOpacity(1.0);
                applyHiddenFilter();
                statusLabel.setText("共 " + remoteRows.size() + " 项 — " + normalized + "（已缓存，点击“刷新”同步最新）");
                return;
            }
        }

        fileTable.setOpacity(0.65);
        statusLabel.setText("正在加载目录 " + normalized + " ...");

        ctx.getBackgroundExecutor().submit(() -> {
            try {
                List<RemoteFileEntry> entries = ctx.getServerConnectionService().listDirectory(normalized);
                List<RemoteFileRow> rows = new ArrayList<>(entries.size());
                for (RemoteFileEntry e : entries) {
                    rows.add(new RemoteFileRow(e));
                }
                dirCache.put(normalized, rows);

                Platform.runLater(() -> {
                    if (navigationSeq.get() != seq) {
                        return; // Discard stale response from earlier rapid clicks
                    }
                    hasLoadedOnce = true;
                    lastFetchedRows = rows;
                    fileTable.setOpacity(1.0);
                    applyHiddenFilter();
                    statusLabel.setText("共 " + remoteRows.size() + " 项 — " + normalized);
                });
            } catch (SftpException e) {
                Platform.runLater(() -> {
                    if (navigationSeq.get() != seq) return;
                    fileTable.setOpacity(1.0);
                    statusLabel.setText("读取目录失败：" + e.getUserMessage());
                    UiDialogs.showError(getWindow(), "读取远程目录失败", e.getUserMessage(), e.getTechnicalDetail());
                });
            } catch (Exception e) {
                Platform.runLater(() -> {
                    if (navigationSeq.get() != seq) return;
                    fileTable.setOpacity(1.0);
                    statusLabel.setText("读取目录失败：" + e.getMessage());
                    UiDialogs.showError(getWindow(), "读取远程目录失败", e.getMessage(), e.toString());
                });
            }
        });
    }

    private String normalizePath(String raw) {
        if (raw == null || raw.isBlank()) return "/";
        String p = raw.trim();
        if (!p.startsWith("/")) p = "/" + p;
        while (p.length() > 1 && p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        return p;
    }

    private void goParentDir() {
        if ("/".equals(currentDir) || currentDir.isBlank()) return;
        String trimmed = currentDir.endsWith("/") ? currentDir.substring(0, currentDir.length() - 1) : currentDir;
        int idx = trimmed.lastIndexOf('/');
        String parent = idx <= 0 ? "/" : trimmed.substring(0, idx);
        navigateTo(parent, false);
    }

    private void createRemoteFolder() {
        if (!ctx.getServerConnectionService().isConnected()) {
            UiDialogs.showError(getWindow(), "未连接", "请先连接 SFTP 服务器后再新建文件夹。", null);
            return;
        }
        TextInputDialog dialog = new TextInputDialog();
        dialog.initOwner(getWindow());
        UiDialogs.applyTheme(dialog.getDialogPane());
        dialog.setTitle("新建远程文件夹");
        dialog.setHeaderText("当前目录：" + currentDir);
        dialog.setContentText("文件夹名称：");
        dialog.showAndWait().ifPresent(name -> {
            if (name.isBlank()) return;
            String dir = currentDir;
            ctx.getBackgroundExecutor().submit(() -> {
                try {
                    ctx.getServerConnectionService().createDirectory(dir, name.trim());
                    dirCache.remove(dir);
                    Platform.runLater(() -> navigateTo(dir, true));
                } catch (Exception e) {
                    Platform.runLater(() -> UiDialogs.showError(getWindow(), "新建文件夹失败", e.getMessage(), null));
                }
            });
        });
    }

    private void chooseAndUploadFiles() {
        if (!ctx.getServerConnectionService().isConnected()) {
            UiDialogs.showError(getWindow(), "未连接", "请先连接 SFTP 服务器后再选择上传文件。", null);
            return;
        }
        FileChooser chooser = new FileChooser();
        chooser.setTitle("选择要上传的文件（支持多选）");
        List<File> files = chooser.showOpenMultipleDialog(getWindow());
        if (files != null && !files.isEmpty()) {
            List<Path> paths = files.stream().map(File::toPath).toList();
            enqueueUpload(paths);
        }
    }

    private void chooseAndUploadDirectory() {
        if (!ctx.getServerConnectionService().isConnected()) {
            UiDialogs.showError(getWindow(), "未连接", "请先连接 SFTP 服务器后再选择上传文件夹。", null);
            return;
        }
        DirectoryChooser chooser = new DirectoryChooser();
        chooser.setTitle("选择要递归上传的本地文件夹");
        File dir = chooser.showDialog(getWindow());
        if (dir != null) {
            openDirectoryUploadPreview(dir.toPath());
        }
    }

    private void openDirectoryUploadPreview(Path localDir) {
        if (!ctx.getServerConnectionService().isConnected()) {
            UiDialogs.showError(getWindow(), "未连接", "请先连接 SFTP 服务器后再上传文件夹。", null);
            return;
        }
        String targetBase = currentDir;
        List<String> defaults = ctx.getFileUploadService().getDefaultDirectoryExclusions();
        statusLabel.setText("正在扫描文件夹 " + localDir.getFileName() + " 以生成上传预览...");
        ctx.getBackgroundExecutor().submit(() -> {
            try {
                DirectoryUploadPlan initialPlan = ctx.getFileUploadService()
                        .planDirectoryUpload(localDir, targetBase, defaults);
                Platform.runLater(() -> {
                    statusLabel.setText("请确认目录上传预览：" + localDir.getFileName());
                    Optional<DirectoryUploadPlan> confirmed = UiDialogs.showDirectoryUploadPreviewDialog(
                            getWindow(),
                            localDir,
                            targetBase,
                            defaults,
                            initialPlan,
                            (d, rules) -> ctx.getFileUploadService().planDirectoryUpload(d, targetBase, rules));
                    if (confirmed.isEmpty()) {
                        statusLabel.setText("已取消目录上传：" + localDir.getFileName());
                        return;
                    }
                    DirectoryUploadPlan approvedPlan = confirmed.get();
                    FileUploadService.DirectoryBatchHandle handle = ctx.getFileUploadService()
                            .enqueueDirectoryUpload(approvedPlan);
                    for (UploadTask t : handle.tasks()) {
                        if (!uploadItems.contains(t)) {
                            uploadItems.add(t);
                        }
                    }
                    switchRightPane(false);
                    statusLabel.setText("已开始安全目录上传：" + approvedPlan.remoteTargetRootDir()
                            + "（" + approvedPlan.directoryCount() + " 个目录，"
                            + approvedPlan.fileCount() + " 个文件）");
                });
            } catch (Exception ex) {
                Platform.runLater(() -> {
                    statusLabel.setText("扫描目录失败：" + ex.getMessage());
                    UiDialogs.showError(getWindow(), "无法生成目录上传预览", ex.getMessage(), ex.toString());
                });
            }
        });
    }

    private void downloadSelectedFile() {
        if (!ctx.getServerConnectionService().isConnected()) {
            UiDialogs.showError(getWindow(), "未连接", "请先连接 SFTP 服务器。", null);
            return;
        }
        RemoteFileRow row = fileTable.getSelectionModel().getSelectedItem();
        RemoteFileEntry sel = row == null ? null : row.entry;
        if (sel == null || sel.directory()) {
            UiDialogs.showError(getWindow(), "请选择文件", "请选择一个远程文件进行下载（不支持直接下载文件夹）。", null);
            return;
        }
        FileChooser chooser = new FileChooser();
        chooser.setTitle("保存下载文件");
        chooser.setInitialFileName(sel.name());
        File target = chooser.showSaveDialog(getWindow());
        if (target == null) return;

        boolean retainLocalBackup = false;
        if (target.exists()) {
            var overwriteOpt = UiDialogs.askLocalDownloadOverwrite(getWindow(), target.toPath());
            if (overwriteOpt.isEmpty()) {
                return;
            }
            retainLocalBackup = overwriteOpt.get();
        }

        cancelDownloadBtn.setVisible(true);
        cancelDownloadBtn.setManaged(true);
        downloadBtn.setDisable(true);
        statusLabel.setText("正在准备安全下载 " + sel.name() + " ...");

        long totalBytes = Math.max(1L, sel.size());
        ctx.getFileDownloadService().startDownload(
                sel.fullPath(),
                sel.size(),
                target.toPath(),
                true,
                retainLocalBackup,
                task -> Platform.runLater(() -> handleDownloadTaskUpdate(sel, target, totalBytes, task))
        );
    }

    private void handleDownloadTaskUpdate(RemoteFileEntry sel, File target, long totalBytes, DownloadTask task) {
        DownloadStatus st = task.getStatus();
        switch (st) {
            case PENDING, CHECKING -> statusLabel.setText("正在检查远程与本地目标：" + sel.name() + " ...");
            case DOWNLOADING -> {
                int pct = (int) Math.min(99, Math.round(task.getTransferredBytes() * 100.0 / totalBytes));
                statusLabel.setText("正在下载 " + sel.name() + "（写入临时文件）："
                        + formatSize(task.getTransferredBytes()) + " / " + formatSize(sel.size()) + " (" + pct + "%)");
            }
            case VERIFYING -> statusLabel.setText("正在校验下载临时文件大小：" + sel.name() + " ...");
            case REPLACING -> statusLabel.setText("正在安全替换本地目标文件：" + target.getName() + " ...");
            case COMPLETED -> {
                String summary = task.getResultSummary();
                finishDownloadUi("下载完成：" + target.getAbsolutePath() + "（" + summary + "）");
                UiDialogs.showInfo(getWindow(), "下载完成", summary, target.getAbsolutePath());
            }
            case CANCELLED -> {
                String msg = (task.getErrorSummary() != null && !task.getErrorSummary().isBlank())
                        ? task.getErrorSummary()
                        : "已取消下载并清理临时文件";
                finishDownloadUi(msg);
            }
            case FAILED -> {
                String msg = task.getErrorSummary() == null ? "下载失败" : task.getErrorSummary();
                finishDownloadUi("下载失败：" + msg);
                UiDialogs.showError(getWindow(), "下载失败", msg, null);
            }
        }
    }

    private void finishDownloadUi(String message) {
        cancelDownloadBtn.setVisible(false);
        cancelDownloadBtn.setManaged(false);
        RemoteFileRow sel = fileTable.getSelectionModel().getSelectedItem();
        downloadBtn.setDisable(sel == null || sel.entry.directory());
        statusLabel.setText(message);
    }

    private void deleteSelectedFile() {
        if (!ctx.getServerConnectionService().isConnected()) {
            UiDialogs.showError(getWindow(), "未连接", "请先连接 SFTP 服务器。", null);
            return;
        }
        RemoteFileRow row = fileTable.getSelectionModel().getSelectedItem();
        RemoteFileEntry sel = row == null ? null : row.entry;
        if (sel == null) return;
        if (sel.directory()) {
            UiDialogs.showError(getWindow(), "不允许删除文件夹",
                    "出于安全考虑，仅支持删除单个文件，不支持删除文件夹。", null);
            return;
        }
        boolean confirmed = UiDialogs.showConfirm(getWindow(),
                "确认删除远程文件",
                "确定要永久删除服务器上的文件吗？",
                "目标路径：" + sel.fullPath() + "\n大小：" + formatSize(sel.size()) + "\n\n此操作不可恢复，请谨慎确认。");
        if (!confirmed) return;

        String dir = currentDir;
        statusLabel.setText("正在删除 " + sel.fullPath() + " ...");
        ctx.getBackgroundExecutor().submit(() -> {
            try {
                ctx.getServerConnectionService().deleteRemoteFile(sel);
                dirCache.remove(dir);
                Platform.runLater(() -> {
                    statusLabel.setText("已删除远程文件：" + sel.fullPath());
                    navigateTo(dir, true);
                });
            } catch (SftpException e) {
                Platform.runLater(() -> {
                    statusLabel.setText("删除失败：" + e.getUserMessage());
                    UiDialogs.showError(getWindow(), "删除远程文件失败", e.getUserMessage(), e.getTechnicalDetail());
                });
            } catch (Exception e) {
                Platform.runLater(() -> {
                    statusLabel.setText("删除失败：" + e.getMessage());
                    UiDialogs.showError(getWindow(), "删除远程文件失败", e.getMessage(), e.toString());
                });
            }
        });
    }

    private void enqueueUpload(List<Path> paths) {
        if (!ctx.getServerConnectionService().isConnected()) {
            UiDialogs.showError(getWindow(), "未连接", "请先连接 SFTP 服务器后再上传文件。", null);
            return;
        }
        List<UploadTask> added = ctx.getFileUploadService().enqueueFiles(paths, currentDir);
        for (UploadTask t : added) {
            if (!uploadItems.contains(t)) {
                uploadItems.add(t);
            }
        }
        statusLabel.setText("已添加 " + added.size() + " 个文件到上传队列（目标：" + currentDir + "）。");
    }

    private void rebuildBreadcrumbs(String path) {
        if (path.equals(lastBreadcrumbPath)) {
            return;
        }
        lastBreadcrumbPath = path;
        breadcrumbBar.getChildren().clear();
        Button rootBtn = new Button("/");
        rootBtn.getStyleClass().add("breadcrumb-button");
        rootBtn.setOnAction(e -> navigateTo("/", false));
        breadcrumbBar.getChildren().add(rootBtn);

        if ("/".equals(path)) return;
        String[] parts = path.split("/");
        StringBuilder acc = new StringBuilder();
        for (String part : parts) {
            if (part.isBlank()) continue;
            acc.append('/').append(part);
            String target = acc.toString();
            Button btn = new Button(part);
            btn.getStyleClass().add("breadcrumb-button");
            btn.setOnAction(e -> navigateTo(target, false));
            breadcrumbBar.getChildren().addAll(new Label("›"), btn);
        }
    }

    private void applyHiddenFilter() {
        boolean showHidden = showHiddenCheck.isSelected();
        List<RemoteFileRow> visible = new ArrayList<>(lastFetchedRows.size());
        List<RemoteFileEntry> detectedTemps = new ArrayList<>();
        for (RemoteFileRow r : lastFetchedRows) {
            if (!r.entry.directory() && RemoteTempBackupNaming.isUploadTempFileName(r.entry.name())) {
                // Never expose application upload temp files in the normal remote file table
                detectedTemps.add(r.entry);
                continue;
            }
            if (showHidden || !r.entry.isHidden()) {
                visible.add(r);
            }
        }
        remoteRows.setAll(visible);
        leftoverTempEntries = detectedTemps;
        boolean hasLeftovers = !detectedTemps.isEmpty();
        leftoverTempBanner.setVisible(hasLeftovers);
        leftoverTempBanner.setManaged(hasLeftovers);
        if (hasLeftovers) {
            leftoverTempLabel.setText("检测到当前目录存在 " + detectedTemps.size()
                    + " 个异常遗留上传临时文件（.servermanage-upload-*.part），已自动从文件列表隐藏。");
        }
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format("%.2f MB", bytes / (1024.0 * 1024));
        return String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }

    private Window getWindow() {
        return getScene() == null ? null : getScene().getWindow();
    }
}
