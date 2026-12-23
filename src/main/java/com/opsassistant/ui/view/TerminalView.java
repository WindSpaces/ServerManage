package com.opsassistant.ui.view;

import com.opsassistant.app.AppContext;
import com.opsassistant.application.ServerMetricsMonitorService;
import com.opsassistant.domain.server.ConnectionState;
import com.opsassistant.domain.server.ServerMetricsSnapshot;
import com.opsassistant.domain.server.ServerProfile;
import com.opsassistant.infrastructure.sftp.SftpException;
import com.opsassistant.infrastructure.sftp.SshShellSession;
import com.opsassistant.ui.ThemeManager;
import com.opsassistant.ui.component.FrostedComboPopup;
import com.opsassistant.ui.component.UiDialogs;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.control.Tooltip;
import javafx.scene.input.KeyCode;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Pane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.stage.Window;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Interactive SSH terminal view for manual user-typed commands, topped with a real-time
 * Linux server health monitor (CPU, memory, disk, load, network throughput, and uptime).
 */
public class TerminalView extends VBox {
    private static final int MAX_BUFFER_CHARS = 200_000;
    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault());

    private final AppContext ctx;
    private final Runnable onNavigateToServers;

    private final HBox connectionBanner = new HBox(10);
    private final Label connectionBannerLabel = new Label();
    private final Button goToServersBtn = new Button("前往服务器连接 →");

    // --- Real-time Server Metrics Monitor Widgets ---
    private final Label monitorBadge = new Label("未连接");
    private final Label hostInfoLabel = new Label("连接服务器后自动实时采集 CPU、网络带宽、内存与磁盘状态");
    private final Tooltip hostInfoTooltip = new Tooltip();
    private final Label compactSummaryLabel = new Label("");
    private final Label updatedAtLabel = new Label("");
    private final ComboBox<String> intervalCombo = new ComboBox<>();
    private final Button pauseMonitorBtn = new Button("暂停");
    private final Button refreshMonitorBtn = new Button("刷新");
    private final Button toggleCollapseBtn = new Button("收起");
    private final HBox metricsTilesRow = new HBox(10);
    private boolean metricsCollapsed = false;

    private final Label cpuCoresTag = new Label("-- 核");
    private final Label cpuValueLabel = new Label("--%");
    private final ProgressBar cpuProgress = new ProgressBar(0);
    private final Label cpuSubLabel = new Label("负载 -- / -- / --");

    private final Label swapTag = new Label("Swap --");
    private final Label memValueLabel = new Label("--%");
    private final ProgressBar memProgress = new ProgressBar(0);
    private final Label memSubLabel = new Label("已用 -- / --");

    private final Label diskMountTag = new Label("/");
    private final Label diskValueLabel = new Label("--%");
    private final ProgressBar diskProgress = new ProgressBar(0);
    private final Label diskSubLabel = new Label("已用 -- / --");

    private final Label netIfaceTag = new Label("网卡 --");
    private final Label netRxLabel = new Label("↓ --");
    private final Label netTxLabel = new Label("↑ --");
    private final Canvas netSparkline = new Canvas(180, 22);
    private final Label netSubLabel = new Label("下行 -- · 上行 --");
    private final Tooltip netTileTooltip = new Tooltip("连接服务器后实时监测网络带宽（下行/上行速率、峰值与累计流量）");
    private List<ServerMetricsMonitorService.BandwidthPoint> latestBwHistory = List.of();

    // --- Interactive Shell Widgets ---
    private final Label sessionBadge = new Label("终端未启动");
    private final Button openBtn = new Button("打开 / 重连终端");
    private final Button interruptBtn = new Button("Ctrl+C 中断");
    private final Button clearBtn = new Button("清空屏幕");
    private final Button closeBtn = new Button("关闭终端");

    private final TextArea outputArea = new TextArea();
    private final TextField commandField = new TextField();
    private final Button sendBtn = new Button("执行");
    private final Label statusLabel = new Label("请先连接服务器，再打开交互式 SSH 终端。");

    private final List<String> history = new ArrayList<>();
    private int historyCursor = 0;
    private volatile SshShellSession shellSession;
    private ServerMetricsMonitorService.MetricsUpdate lastMetricsUpdate;

    public TerminalView(AppContext ctx) {
        this(ctx, null);
    }

    public TerminalView(AppContext ctx, Runnable onNavigateToServers) {
        this.ctx = ctx;
        this.onNavigateToServers = onNavigateToServers;

        setSpacing(10);
        setPadding(new Insets(14, 16, 12, 16));

        buildConnectionBanner();
        VBox metricsCard = buildMetricsPanel();
        HBox toolbar = buildToolbar();
        VBox terminalCard = buildTerminalCard();
        VBox.setVgrow(terminalCard, Priority.ALWAYS);

        getChildren().addAll(connectionBanner, metricsCard, toolbar, terminalCard);

        ctx.getServerConnectionService().addStateListener((server, state) -> Platform.runLater(() -> {
            if (!state.isOperational()) {
                closeShellSilently();
                updateUiState(false);
                statusLabel.setText("当前未连接服务器（" + state.getDisplayName() + "），终端会话已关闭。");
            } else {
                updateUiState(isShellOpen());
                if (state == ConnectionState.CONNECTED && server != null && !isShellOpen()) {
                    statusLabel.setText("已连接到 " + server.getName() + "，正在实时采集状态，点击“打开 / 重连终端”启动交互式 Shell。");
                } else if (state == ConnectionState.UNSTABLE) {
                    statusLabel.setText("⚠ 检测到服务器连接不稳定，正在监测连接健康状态...");
                }
            }
            syncConnectionBanner(state);
        }));

        ctx.getServerMetricsMonitorService().addListener(update ->
                Platform.runLater(() -> applyMetricsUpdate(update)));
        ThemeManager.addListener(theme -> Platform.runLater(this::drawBandwidthSparkline));

        updateUiState(false);
        syncConnectionBanner(ctx.getServerConnectionService().getConnectionState());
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

    private void syncConnectionBanner(ConnectionState state) {
        boolean operational = state != null && state.isOperational() && ctx.getServerConnectionService().isConnected();
        Tooltip monitorTip = operational ? null : new Tooltip("当前未连接服务器，请先前往“服务器”页面建立连接");
        intervalCombo.setDisable(!operational);
        pauseMonitorBtn.setDisable(!operational);
        refreshMonitorBtn.setDisable(!operational);
        openBtn.setTooltip(operational ? null : monitorTip);
        commandField.setTooltip(operational ? null : monitorTip);
        sendBtn.setTooltip(operational ? null : monitorTip);

        connectionBanner.getStyleClass().removeAll("banner-warning", "banner-danger", "banner-info");
        if (state == ConnectionState.CONNECTED && operational) {
            connectionBanner.setVisible(false);
            connectionBanner.setManaged(false);
        } else if (state == ConnectionState.UNSTABLE) {
            connectionBanner.getStyleClass().add("banner-warning");
            connectionBannerLabel.setText("⚠ 当前 SSH 连接不稳定：" + ctx.getServerConnectionService().getLastStateDetail());
            goToServersBtn.setVisible(onNavigateToServers != null);
            goToServersBtn.setManaged(onNavigateToServers != null);
            connectionBanner.setVisible(true);
            connectionBanner.setManaged(true);
        } else if (state == ConnectionState.CONNECTING) {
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
            connectionBannerLabel.setText((isAuthOrKey ? "⛔ " : "⚠ ")
                    + "当前未连接服务器（" + (state == null ? "未连接" : state.getDisplayName())
                    + "）：交互式终端与实时监控已禁用。" + (detail != null && !detail.isBlank() ? " 原因：" + detail : ""));
            goToServersBtn.setVisible(onNavigateToServers != null);
            goToServersBtn.setManaged(onNavigateToServers != null);
            connectionBanner.setVisible(true);
            connectionBanner.setManaged(true);
        }
    }

    private VBox buildMetricsPanel() {
        VBox card = new VBox(10);
        card.getStyleClass().add("metrics-card");

        // Header row: status badge + server info + controls
        HBox header = new HBox(8);
        header.setAlignment(Pos.CENTER_LEFT);

        monitorBadge.getStyleClass().addAll("badge", "badge-disconnected");
        monitorBadge.setMinWidth(Region.USE_PREF_SIZE);

        hostInfoLabel.getStyleClass().add("metrics-host-info");
        hostInfoLabel.setMinWidth(0);
        hostInfoLabel.setMaxWidth(Double.MAX_VALUE);
        hostInfoLabel.setTooltip(hostInfoTooltip);
        HBox.setHgrow(hostInfoLabel, Priority.SOMETIMES);

        compactSummaryLabel.getStyleClass().add("metrics-compact-summary");
        compactSummaryLabel.setMinWidth(0);
        compactSummaryLabel.setVisible(false);
        compactSummaryLabel.setManaged(false);

        Region spacer = new Region();
        spacer.setMinWidth(4);
        HBox.setHgrow(spacer, Priority.ALWAYS);

        updatedAtLabel.getStyleClass().add("muted-text");
        updatedAtLabel.setMinWidth(Region.USE_PREF_SIZE);

        intervalCombo.getItems().addAll("2秒", "3秒", "5秒", "10秒");
        intervalCombo.setValue("3秒");
        intervalCombo.getStyleClass().add("metrics-combo");
        FrostedComboPopup.install(intervalCombo);
        intervalCombo.setPrefWidth(74);
        intervalCombo.setMinWidth(Region.USE_PREF_SIZE);
        intervalCombo.setTooltip(new Tooltip("状态采集刷新频率"));
        intervalCombo.setOnAction(e -> {
            String sel = intervalCombo.getValue();
            if (sel != null) {
                int secs = switch (sel) {
                    case "2秒" -> 2;
                    case "5秒" -> 5;
                    case "10秒" -> 10;
                    default -> 3;
                };
                ctx.getServerMetricsMonitorService().setPollIntervalSeconds(secs);
            }
        });

        pauseMonitorBtn.getStyleClass().add("metrics-mini-button");
        pauseMonitorBtn.setMinWidth(Region.USE_PREF_SIZE);
        pauseMonitorBtn.setTooltip(new Tooltip("暂停或恢复实时状态采样"));
        pauseMonitorBtn.setOnAction(e -> {
            boolean nowPaused = ctx.getServerMetricsMonitorService().isPaused();
            ctx.getServerMetricsMonitorService().setPaused(!nowPaused);
        });

        refreshMonitorBtn.getStyleClass().add("metrics-mini-button");
        refreshMonitorBtn.setMinWidth(Region.USE_PREF_SIZE);
        refreshMonitorBtn.setTooltip(new Tooltip("立即采集一次最新状态"));
        refreshMonitorBtn.setOnAction(e -> ctx.getServerMetricsMonitorService().refreshNow());

        toggleCollapseBtn.getStyleClass().add("metrics-mini-button");
        toggleCollapseBtn.setMinWidth(Region.USE_PREF_SIZE);
        toggleCollapseBtn.setTooltip(new Tooltip("收起或展开状态指标卡片"));
        toggleCollapseBtn.setOnAction(e -> {
            metricsCollapsed = !metricsCollapsed;
            metricsTilesRow.setVisible(!metricsCollapsed);
            metricsTilesRow.setManaged(!metricsCollapsed);
            toggleCollapseBtn.setText(metricsCollapsed ? "展开" : "收起");
            updateCompactSummaryVisibility();
        });

        header.getChildren().addAll(
                monitorBadge, hostInfoLabel, compactSummaryLabel,
                spacer, updatedAtLabel, intervalCombo, pauseMonitorBtn, refreshMonitorBtn, toggleCollapseBtn
        );

        // 4 equal-width metric tiles (Network Bandwidth placed directly beside CPU)
        VBox cpuTile = buildProgressTile("CPU 占用", cpuCoresTag, cpuValueLabel, cpuProgress, cpuSubLabel);
        cpuSubLabel.setTooltip(new Tooltip("系统平均负载（Load Average）：依次为过去 1 分钟 / 5 分钟 / 15 分钟，通常以 CPU 核心数为满载参考"));
        VBox netTile = buildNetworkBandwidthTile();
        VBox memTile = buildProgressTile("内存占用", swapTag, memValueLabel, memProgress, memSubLabel);
        VBox diskTile = buildProgressTile("磁盘空间", diskMountTag, diskValueLabel, diskProgress, diskSubLabel);

        HBox.setHgrow(cpuTile, Priority.ALWAYS);
        HBox.setHgrow(netTile, Priority.ALWAYS);
        HBox.setHgrow(memTile, Priority.ALWAYS);
        HBox.setHgrow(diskTile, Priority.ALWAYS);

        metricsTilesRow.getChildren().addAll(cpuTile, netTile, memTile, diskTile);
        card.getChildren().addAll(header, metricsTilesRow);
        return card;
    }

    private VBox buildProgressTile(String title, Label tagLabel, Label valueLabel, ProgressBar bar, Label subLabel) {
        VBox tile = new VBox(5);
        tile.getStyleClass().add("metric-tile");
        tile.setMinWidth(150);
        tile.setMaxWidth(Double.MAX_VALUE);

        Label titleLbl = new Label(title);
        titleLbl.getStyleClass().add("metric-title");
        titleLbl.setMinWidth(Region.USE_PREF_SIZE);
        tagLabel.getStyleClass().add("metric-tag");
        tagLabel.setMinWidth(Region.USE_PREF_SIZE);
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox topRow = new HBox(6, titleLbl, spacer, tagLabel);
        topRow.setAlignment(Pos.CENTER_LEFT);

        valueLabel.getStyleClass().addAll("metric-value", "metric-value-muted");

        bar.setMaxWidth(Double.MAX_VALUE);
        bar.getStyleClass().addAll("metric-progress", "metric-progress-ok");

        subLabel.getStyleClass().add("metric-sub");
        subLabel.setMaxWidth(Double.MAX_VALUE);

        tile.getChildren().addAll(topRow, valueLabel, bar, subLabel);
        return tile;
    }

    private VBox buildNetworkBandwidthTile() {
        VBox tile = new VBox(5);
        tile.getStyleClass().add("metric-tile");
        tile.setMinWidth(195);
        tile.setMaxWidth(Double.MAX_VALUE);

        Label titleLbl = new Label("网络带宽");
        titleLbl.getStyleClass().add("metric-title");
        titleLbl.setMinWidth(Region.USE_PREF_SIZE);
        netIfaceTag.getStyleClass().add("metric-tag");
        netIfaceTag.setMinWidth(Region.USE_PREF_SIZE);
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox topRow = new HBox(6, titleLbl, spacer, netIfaceTag);
        topRow.setAlignment(Pos.CENTER_LEFT);

        netRxLabel.getStyleClass().add("metric-net-rx");
        netRxLabel.setMinWidth(Region.USE_PREF_SIZE);
        netTxLabel.getStyleClass().add("metric-net-tx");
        netTxLabel.setMinWidth(Region.USE_PREF_SIZE);
        HBox rateRow = new HBox(10, netRxLabel, netTxLabel);
        rateRow.setAlignment(Pos.CENTER_LEFT);

        Pane sparkHost = new Pane(netSparkline);
        sparkHost.setPrefHeight(22);
        sparkHost.setMinHeight(22);
        sparkHost.setMaxHeight(22);
        sparkHost.setMaxWidth(Double.MAX_VALUE);
        netSparkline.widthProperty().bind(sparkHost.widthProperty());
        netSparkline.heightProperty().bind(sparkHost.heightProperty());
        netSparkline.widthProperty().addListener((obs, o, n) -> drawBandwidthSparkline());

        netSubLabel.getStyleClass().add("metric-sub");
        netSubLabel.setMaxWidth(Double.MAX_VALUE);

        tile.getChildren().addAll(topRow, rateRow, sparkHost, netSubLabel);
        Tooltip.install(tile, netTileTooltip);
        return tile;
    }

    private void drawBandwidthSparkline() {
        double w = netSparkline.getWidth();
        double h = netSparkline.getHeight();
        if (w <= 4 || h <= 4) return;

        GraphicsContext gc = netSparkline.getGraphicsContext2D();
        gc.clearRect(0, 0, w, h);

        boolean dark = ThemeManager.isDark();
        Color gridColor = dark ? Color.rgb(255, 255, 255, 0.12) : Color.rgb(14, 165, 233, 0.18);
        Color rxStroke = dark ? Color.web("#34d399") : Color.web("#059669");
        Color rxFill = dark ? Color.rgb(52, 211, 153, 0.18) : Color.rgb(5, 150, 105, 0.16);
        Color txStroke = dark ? Color.web("#38bdf8") : Color.web("#0284c7");

        // Subtle baseline & mid-line
        gc.setStroke(gridColor);
        gc.setLineWidth(1.0);
        gc.strokeLine(0, h - 1, w, h - 1);
        gc.strokeLine(0, h * 0.5, w, h * 0.5);

        List<ServerMetricsMonitorService.BandwidthPoint> pts = this.latestBwHistory;
        if (pts == null || pts.size() < 2) {
            return;
        }

        // Dynamic ceiling (minimum 16 KB/s = 128 Kbps so idle traffic stays subtly near bottom)
        double maxRate = 16_384.0;
        for (ServerMetricsMonitorService.BandwidthPoint p : pts) {
            maxRate = Math.max(maxRate, Math.max(p.rxBytesPerSec(), p.txBytesPerSec()));
        }
        maxRate *= 1.15;

        int n = pts.size();
        double stepX = w / Math.max(1, n - 1);
        double[] xs = new double[n];
        double[] rxYs = new double[n];
        double[] txYs = new double[n];
        for (int i = 0; i < n; i++) {
            xs[i] = i * stepX;
            double rxNorm = Math.min(1.0, Math.max(0.0, pts.get(i).rxBytesPerSec() / maxRate));
            double txNorm = Math.min(1.0, Math.max(0.0, pts.get(i).txBytesPerSec() / maxRate));
            rxYs[i] = (h - 2) - rxNorm * (h - 4);
            txYs[i] = (h - 2) - txNorm * (h - 4);
        }

        // Soft emerald area under RX curve
        gc.setFill(rxFill);
        gc.beginPath();
        gc.moveTo(xs[0], h - 1);
        for (int i = 0; i < n; i++) {
            gc.lineTo(xs[i], rxYs[i]);
        }
        gc.lineTo(xs[n - 1], h - 1);
        gc.closePath();
        gc.fill();

        // RX stroke (Download)
        gc.setStroke(rxStroke);
        gc.setLineWidth(1.6);
        gc.strokePolyline(xs, rxYs, n);

        // TX stroke (Upload)
        gc.setStroke(txStroke);
        gc.setLineWidth(1.4);
        gc.strokePolyline(xs, txYs, n);
    }

    private void applyMetricsUpdate(ServerMetricsMonitorService.MetricsUpdate update) {
        this.lastMetricsUpdate = update;
        boolean connected = update != null && update.connected();
        boolean paused = update != null && update.paused();
        ServerProfile srv = update == null ? null : update.server();
        ServerMetricsSnapshot snap = update == null ? null : update.snapshot();
        String err = update == null ? null : update.errorMessage();

        intervalCombo.setDisable(!connected);
        pauseMonitorBtn.setDisable(!connected);
        refreshMonitorBtn.setDisable(!connected);
        pauseMonitorBtn.setText(paused ? "继续" : "暂停");

        monitorBadge.getStyleClass().removeAll("badge-connected", "badge-disconnected", "badge-warning", "badge-error");
        if (!connected) {
            monitorBadge.setText("未连接");
            monitorBadge.getStyleClass().add("badge-disconnected");
            hostInfoLabel.setText("连接服务器后自动实时采集 CPU、网络带宽、内存与磁盘状态");
            updatedAtLabel.setText("");
            this.latestBwHistory = List.of();
            resetMetricWidgets();
            updateCompactSummaryVisibility();
            return;
        }

        if (paused) {
            monitorBadge.setText("已暂停");
            monitorBadge.getStyleClass().add("badge-warning");
        } else if (err != null && !err.isBlank()) {
            monitorBadge.setText("采样受限");
            monitorBadge.getStyleClass().add("badge-error");
        } else if (snap == null) {
            monitorBadge.setText("采集中...");
            monitorBadge.getStyleClass().add("badge-warning");
        } else {
            monitorBadge.setText("实时监控");
            monitorBadge.getStyleClass().add("badge-connected");
        }

        if (snap == null) {
            String srvName = srv != null ? srv.getName() + " (" + srv.getHost() + ")" : "服务器";
            hostInfoLabel.setText(err != null && !err.isBlank()
                    ? srvName + " · 无法获取系统状态（" + err + "）"
                    : srvName + " · 正在读取系统指标...");
            updatedAtLabel.setText("");
            resetMetricWidgets();
            updateCompactSummaryVisibility();
            return;
        }

        // Header host info
        StringBuilder hostInfo = new StringBuilder();
        if (srv != null) {
            hostInfo.append(srv.getName());
        }
        if (snap.hostname() != null && !snap.hostname().isBlank()) {
            if (!hostInfo.isEmpty()) hostInfo.append(" · ");
            hostInfo.append(snap.hostname());
        }
        if (snap.kernel() != null && !snap.kernel().isBlank()) {
            hostInfo.append(" · ").append(snap.kernel());
        }
        if (snap.hasUptime()) {
            hostInfo.append(" · 运行 ").append(ServerMetricsSnapshot.formatUptime(snap.uptimeSeconds()));
        }
        if (err != null && !err.isBlank()) {
            hostInfo.append(" · 采样提示：").append(err);
        }
        hostInfoLabel.setText(hostInfo.toString());
        hostInfoTooltip.setText(hostInfo.toString());
        updatedAtLabel.setText("更新于 " + TIME_FMT.format(snap.collectedAt()));

        // CPU tile
        cpuCoresTag.setText(snap.cpuCores() > 0 ? snap.cpuCores() + " 核" : "CPU");
        if (snap.hasCpuPercent()) {
            cpuValueLabel.setText(formatPercent(snap.cpuUsagePercent()));
            applyUsageStyle(cpuValueLabel, cpuProgress, snap.cpuUsagePercent());
        } else {
            cpuValueLabel.setText("采样中...");
            applyMutedStyle(cpuValueLabel, cpuProgress);
        }
        if (snap.hasLoad()) {
            cpuSubLabel.setText(String.format(Locale.ROOT, "负载 %.2f / %.2f / %.2f",
                    snap.load1(), snap.load5(), snap.load15()));
        } else {
            cpuSubLabel.setText("负载 -- / -- / --");
        }

        // Memory tile
        if (snap.hasSwap()) {
            swapTag.setText("Swap " + ServerMetricsSnapshot.formatBytes(snap.swapUsedBytes())
                    + "/" + ServerMetricsSnapshot.formatBytes(snap.swapTotalBytes()));
        } else {
            swapTag.setText("无 Swap");
        }
        if (snap.hasMemory()) {
            memValueLabel.setText(formatPercent(snap.memUsagePercent()));
            applyUsageStyle(memValueLabel, memProgress, snap.memUsagePercent());
            memSubLabel.setText("已用 " + ServerMetricsSnapshot.formatBytes(snap.memUsedBytes())
                    + " / " + ServerMetricsSnapshot.formatBytes(snap.memTotalBytes()));
        } else {
            memValueLabel.setText("--%");
            applyMutedStyle(memValueLabel, memProgress);
            memSubLabel.setText("已用 -- / --");
        }

        // Disk tile
        diskMountTag.setText(snap.diskMount() == null || snap.diskMount().isBlank() ? "/" : snap.diskMount());
        if (snap.hasDisk()) {
            diskValueLabel.setText(formatPercent(snap.diskUsagePercent()));
            applyUsageStyle(diskValueLabel, diskProgress, snap.diskUsagePercent());
            diskSubLabel.setText(ServerMetricsSnapshot.formatBytes(snap.diskUsedBytes())
                    + " / " + ServerMetricsSnapshot.formatBytes(snap.diskTotalBytes())
                    + " · 剩 " + ServerMetricsSnapshot.formatBytes(snap.diskAvailBytes()));
        } else {
            diskValueLabel.setText("--%");
            applyMutedStyle(diskValueLabel, diskProgress);
            diskSubLabel.setText("已用 -- / --");
        }

        // Network Bandwidth tile (placed right next to CPU)
        this.latestBwHistory = update.bandwidthHistory() == null ? List.of() : update.bandwidthHistory();
        String ifaceLabel = (snap.netInterface() == null || snap.netInterface().isBlank()) ? "网络" : snap.netInterface();
        if (snap.hasNetLinkSpeed()) {
            netIfaceTag.setText(ifaceLabel + " · " + ServerMetricsSnapshot.formatLinkSpeed(snap.netLinkSpeedMbps()));
        } else {
            netIfaceTag.setText(ifaceLabel);
        }

        if (snap.hasNetworkRate()) {
            netRxLabel.setText("↓ " + ServerMetricsSnapshot.formatBandwidth(snap.netRxBytesPerSec()));
            netTxLabel.setText("↑ " + ServerMetricsSnapshot.formatBandwidth(snap.netTxBytesPerSec()));
            double peakAny = Math.max(snap.netPeakRxBytesPerSec(), snap.netPeakTxBytesPerSec());
            netSubLabel.setText("↓ " + ServerMetricsSnapshot.formatRate(snap.netRxBytesPerSec())
                    + " · ↑ " + ServerMetricsSnapshot.formatRate(snap.netTxBytesPerSec())
                    + " · 峰 " + ServerMetricsSnapshot.formatBandwidth(peakAny));

            StringBuilder tip = new StringBuilder();
            tip.append("主网卡：").append(ifaceLabel)
                    .append("（").append(ServerMetricsSnapshot.formatLinkSpeed(snap.netLinkSpeedMbps())).append("）\n");
            tip.append("实时下行：").append(ServerMetricsSnapshot.formatBandwidth(snap.netRxBytesPerSec()))
                    .append("（").append(ServerMetricsSnapshot.formatRate(snap.netRxBytesPerSec())).append("）\n");
            tip.append("实时上行：").append(ServerMetricsSnapshot.formatBandwidth(snap.netTxBytesPerSec()))
                    .append("（").append(ServerMetricsSnapshot.formatRate(snap.netTxBytesPerSec())).append("）\n");
            double util = snap.bandwidthUtilizationPercent();
            if (util >= 0.0) {
                tip.append("链路占比：").append(formatPercent(util)).append("\n");
            }
            tip.append("本次峰值：↓ ").append(ServerMetricsSnapshot.formatBandwidth(snap.netPeakRxBytesPerSec()))
                    .append(" / ↑ ").append(ServerMetricsSnapshot.formatBandwidth(snap.netPeakTxBytesPerSec())).append("\n");
            tip.append("本次累计：↓ ").append(ServerMetricsSnapshot.formatBytes(snap.netSessionRxBytes()))
                    .append(" / ↑ ").append(ServerMetricsSnapshot.formatBytes(snap.netSessionTxBytes()));
            netTileTooltip.setText(tip.toString());
        } else {
            netRxLabel.setText("↓ 测速中...");
            netTxLabel.setText("↑ --");
            netSubLabel.setText("正在采集网络带宽基线...");
        }
        drawBandwidthSparkline();

        updateCompactSummaryVisibility();
    }

    private void updateCompactSummaryVisibility() {
        ServerMetricsSnapshot snap = lastMetricsUpdate == null ? null : lastMetricsUpdate.snapshot();
        boolean showCompact = metricsCollapsed && lastMetricsUpdate != null && lastMetricsUpdate.connected() && snap != null;
        if (showCompact) {
            String cpuTxt = snap.hasCpuPercent() ? formatPercent(snap.cpuUsagePercent()) : "--";
            String bwTxt = snap.hasNetworkRate()
                    ? ("↓" + ServerMetricsSnapshot.formatBandwidth(snap.netRxBytesPerSec())
                        + " ↑" + ServerMetricsSnapshot.formatBandwidth(snap.netTxBytesPerSec()))
                    : "--";
            String memTxt = snap.hasMemory() ? formatPercent(snap.memUsagePercent()) : "--";
            String diskTxt = snap.hasDisk() ? formatPercent(snap.diskUsagePercent()) : "--";
            compactSummaryLabel.setText("CPU " + cpuTxt + "  ·  带宽 " + bwTxt + "  ·  内存 " + memTxt + "  ·  磁盘 " + diskTxt);
        }
        compactSummaryLabel.setVisible(showCompact);
        compactSummaryLabel.setManaged(showCompact);
    }

    private void resetMetricWidgets() {
        cpuCoresTag.setText("-- 核");
        cpuValueLabel.setText("--%");
        applyMutedStyle(cpuValueLabel, cpuProgress);
        cpuSubLabel.setText("负载 -- / -- / --");

        netIfaceTag.setText("网卡 --");
        netRxLabel.setText("↓ --");
        netTxLabel.setText("↑ --");
        netSubLabel.setText("下行 -- · 上行 --");
        netTileTooltip.setText("连接服务器后实时监测网络带宽（下行/上行速率、峰值与累计流量）");
        this.latestBwHistory = List.of();
        drawBandwidthSparkline();

        swapTag.setText("Swap --");
        memValueLabel.setText("--%");
        applyMutedStyle(memValueLabel, memProgress);
        memSubLabel.setText("已用 -- / --");

        diskMountTag.setText("/");
        diskValueLabel.setText("--%");
        applyMutedStyle(diskValueLabel, diskProgress);
        diskSubLabel.setText("已用 -- / --");
    }

    private void applyUsageStyle(Label valueLbl, ProgressBar bar, double percent) {
        double clamped = Math.max(0.0, Math.min(100.0, percent));
        bar.setProgress(clamped / 100.0);

        valueLbl.getStyleClass().removeAll("metric-value-ok", "metric-value-warn", "metric-value-danger", "metric-value-muted");
        bar.getStyleClass().removeAll("metric-progress-ok", "metric-progress-warn", "metric-progress-danger");
        if (clamped >= 90.0) {
            valueLbl.getStyleClass().add("metric-value-danger");
            bar.getStyleClass().add("metric-progress-danger");
        } else if (clamped >= 70.0) {
            valueLbl.getStyleClass().add("metric-value-warn");
            bar.getStyleClass().add("metric-progress-warn");
        } else {
            valueLbl.getStyleClass().add("metric-value-ok");
            bar.getStyleClass().add("metric-progress-ok");
        }
    }

    private void applyMutedStyle(Label valueLbl, ProgressBar bar) {
        bar.setProgress(0.0);
        valueLbl.getStyleClass().removeAll("metric-value-ok", "metric-value-warn", "metric-value-danger", "metric-value-muted");
        bar.getStyleClass().removeAll("metric-progress-ok", "metric-progress-warn", "metric-progress-danger");
        valueLbl.getStyleClass().add("metric-value-muted");
        bar.getStyleClass().add("metric-progress-ok");
    }

    private String formatPercent(double percent) {
        return String.format(Locale.ROOT, "%.1f%%", Math.max(0.0, Math.min(100.0, percent)));
    }

    private HBox buildToolbar() {
        HBox bar = new HBox(8);
        bar.setAlignment(Pos.CENTER_LEFT);

        sessionBadge.getStyleClass().addAll("badge", "badge-disconnected");
        sessionBadge.setMinWidth(Region.USE_PREF_SIZE);

        openBtn.getStyleClass().add("primary-button");
        openBtn.setMinWidth(Region.USE_PREF_SIZE);
        openBtn.setOnAction(e -> openOrReconnectShell());

        interruptBtn.getStyleClass().add("secondary-button");
        interruptBtn.setMinWidth(Region.USE_PREF_SIZE);
        interruptBtn.setOnAction(e -> sendInterrupt());

        clearBtn.getStyleClass().add("secondary-button");
        clearBtn.setMinWidth(Region.USE_PREF_SIZE);
        clearBtn.setOnAction(e -> outputArea.clear());

        closeBtn.getStyleClass().add("danger-button");
        closeBtn.setMinWidth(Region.USE_PREF_SIZE);
        closeBtn.setOnAction(e -> {
            closeShellSilently();
            updateUiState(false);
            statusLabel.setText("已手动关闭终端会话。");
        });

        Region spacer = new Region();
        spacer.setMinWidth(4);
        HBox.setHgrow(spacer, Priority.ALWAYS);

        Label safetyNote = new Label("仅执行手动输入命令 · AI 知识助手不会自动执行");
        safetyNote.getStyleClass().add("muted-text");
        safetyNote.setMinWidth(0);
        safetyNote.setTooltip(new Tooltip("仅执行手动输入命令 · AI 知识助手不会自动执行"));

        bar.getChildren().addAll(sessionBadge, openBtn, interruptBtn, clearBtn, closeBtn, spacer, safetyNote);
        return bar;
    }

    private VBox buildTerminalCard() {
        VBox card = new VBox(8);
        card.getStyleClass().add("card");

        outputArea.setEditable(false);
        outputArea.setWrapText(true);
        outputArea.getStyleClass().add("terminal-output");
        VBox.setVgrow(outputArea, Priority.ALWAYS);

        Label promptLbl = new Label("$");
        promptLbl.getStyleClass().add("terminal-prompt");
        promptLbl.setMinWidth(Region.USE_PREF_SIZE);

        commandField.setPromptText("输入 Linux 命令后按 Enter 执行（支持 ↑ / ↓ 切换历史命令，Ctrl+C 按钮发送中断信号）");
        commandField.getStyleClass().add("terminal-input");
        HBox.setHgrow(commandField, Priority.ALWAYS);

        commandField.setOnAction(e -> sendCurrentCommand());
        commandField.setOnKeyPressed(event -> {
            if (event.getCode() == KeyCode.UP) {
                if (!history.isEmpty() && historyCursor > 0) {
                    historyCursor--;
                    commandField.setText(history.get(historyCursor));
                    commandField.positionCaret(commandField.getText().length());
                }
                event.consume();
            } else if (event.getCode() == KeyCode.DOWN) {
                if (!history.isEmpty() && historyCursor < history.size() - 1) {
                    historyCursor++;
                    commandField.setText(history.get(historyCursor));
                    commandField.positionCaret(commandField.getText().length());
                } else {
                    historyCursor = history.size();
                    commandField.clear();
                }
                event.consume();
            }
        });

        sendBtn.getStyleClass().add("primary-button");
        sendBtn.setMinWidth(Region.USE_PREF_SIZE);
        sendBtn.setOnAction(e -> sendCurrentCommand());

        HBox inputRow = new HBox(8, promptLbl, commandField, sendBtn);
        inputRow.setAlignment(Pos.CENTER_LEFT);

        statusLabel.getStyleClass().add("muted-text");
        card.getChildren().addAll(outputArea, inputRow, statusLabel);
        return card;
    }

    public void onViewActivated() {
        if (ctx.getServerConnectionService().isConnected()) {
            if (!isShellOpen()) {
                openOrReconnectShell();
            } else {
                updateUiState(true);
            }
            if (!ctx.getServerMetricsMonitorService().isPaused()) {
                ctx.getServerMetricsMonitorService().refreshNow();
            }
        } else {
            updateUiState(isShellOpen());
        }
    }

    public void openOrReconnectShell() {
        if (!ctx.getServerConnectionService().isConnected()) {
            UiDialogs.showError(getWindow(), "未连接服务器",
                    "请先在“服务器”页面建立 SSH/SFTP 连接，再打开命令行终端。", null);
            return;
        }
        closeShellSilently();
        openBtn.setDisable(true);
        ServerProfile srv = ctx.getServerConnectionService().getActiveServer();
        statusLabel.setText("正在启动交互式 SSH 终端 (" + (srv != null ? srv.getName() : "") + ") ...");

        ctx.getBackgroundExecutor().submit(() -> {
            try {
                SshShellSession session = ctx.getServerConnectionService().openShellSession(
                        chunk -> Platform.runLater(() -> appendOutput(chunk)),
                        reason -> Platform.runLater(() -> {
                            appendOutput("\n[" + reason + "]\n");
                            updateUiState(false);
                        }));
                this.shellSession = session;
                Platform.runLater(() -> {
                    appendOutput("=== 已连接到 " + (srv != null ? srv.toString() : "服务器") + " ===\n");
                    updateUiState(true);
                    statusLabel.setText("终端会话已就绪，可直接输入命令。");
                    commandField.requestFocus();
                });
            } catch (SftpException e) {
                Platform.runLater(() -> {
                    updateUiState(false);
                    statusLabel.setText("打开终端失败：" + e.getUserMessage());
                    UiDialogs.showError(getWindow(), "打开 SSH 终端失败", e.getUserMessage(), e.getTechnicalDetail());
                });
            } catch (Exception e) {
                Platform.runLater(() -> {
                    updateUiState(false);
                    statusLabel.setText("打开终端失败：" + e.getMessage());
                    UiDialogs.showError(getWindow(), "打开 SSH 终端失败", e.getMessage(), e.toString());
                });
            }
        });
    }

    private void sendCurrentCommand() {
        SshShellSession session = this.shellSession;
        if (session == null || !session.isOpen()) {
            UiDialogs.showError(getWindow(), "终端未打开", "请先点击“打开 / 重连终端”。", null);
            return;
        }
        String cmd = commandField.getText();
        commandField.clear();
        if (cmd != null && !cmd.isBlank()) {
            if (history.isEmpty() || !history.get(history.size() - 1).equals(cmd)) {
                history.add(cmd);
            }
            historyCursor = history.size();
        }
        ctx.getBackgroundExecutor().submit(() -> {
            try {
                session.sendCommand(cmd == null ? "" : cmd);
            } catch (Exception e) {
                Platform.runLater(() -> {
                    updateUiState(false);
                    statusLabel.setText("发送命令失败：" + e.getMessage());
                });
            }
        });
    }

    private void sendInterrupt() {
        SshShellSession session = this.shellSession;
        if (session != null && session.isOpen()) {
            ctx.getBackgroundExecutor().submit(session::sendInterrupt);
            statusLabel.setText("已发送 Ctrl+C 中断信号。");
        }
    }

    private void appendOutput(String text) {
        if (text == null || text.isEmpty()) return;
        outputArea.appendText(text);
        if (outputArea.getLength() > MAX_BUFFER_CHARS) {
            outputArea.deleteText(0, outputArea.getLength() - MAX_BUFFER_CHARS / 2);
        }
        outputArea.positionCaret(outputArea.getLength());
    }

    private boolean isShellOpen() {
        SshShellSession s = this.shellSession;
        return s != null && s.isOpen();
    }

    private void closeShellSilently() {
        SshShellSession s = this.shellSession;
        this.shellSession = null;
        if (s != null) {
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    private void updateUiState(boolean open) {
        boolean connected = ctx.getServerConnectionService().isConnected();
        openBtn.setDisable(!connected);
        interruptBtn.setDisable(!open);
        closeBtn.setDisable(!open);
        commandField.setDisable(!open);
        sendBtn.setDisable(!open);

        sessionBadge.getStyleClass().removeAll("badge-connected", "badge-disconnected");
        if (open) {
            sessionBadge.setText("终端运行中");
            sessionBadge.getStyleClass().add("badge-connected");
        } else {
            sessionBadge.setText("终端未启动");
            sessionBadge.getStyleClass().add("badge-disconnected");
        }
    }

    private Window getWindow() {
        return getScene() == null ? null : getScene().getWindow();
    }
}
