package com.opsassistant.ui;

import com.opsassistant.app.AppContext;
import com.opsassistant.domain.server.ConnectionState;
import com.opsassistant.domain.server.ServerProfile;
import com.opsassistant.domain.wallpaper.AppearanceMode;
import com.opsassistant.domain.wallpaper.WallpaperConfig;
import com.opsassistant.infrastructure.browser.ChromeAppLauncher;
import com.opsassistant.ui.component.UiDialogs;
import com.opsassistant.ui.component.WallpaperBackdropPane;
import com.opsassistant.ui.component.WallpaperStudioOverlay;
import com.opsassistant.ui.view.AssistantView;
import com.opsassistant.ui.view.FileUploadView;
import com.opsassistant.ui.view.KnowledgeBaseView;
import com.opsassistant.ui.view.ServersView;
import com.opsassistant.ui.view.SettingsView;
import com.opsassistant.ui.view.TerminalView;
import com.opsassistant.ui.view.UpgradeTasksView;
import javafx.application.Platform;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

public class MainWindow extends StackPane {
    private final AppContext ctx;
    private final BorderPane mainLayout = new BorderPane();

    private final Label serverBadge = new Label("未连接服务器");
    private final Tooltip serverBadgeTooltip = new Tooltip("当前未连接服务器");
    private final Label remotePathLabel = new Label("");
    private final Button quickDisconnectBtn = new Button("断开");
    private final Label themeStatusLabel = new Label("当前外观：深色现代渐变");
    private final Button focusModeBtn = new Button("🎯 专注模式");
    private final Button wallpaperBtn = new Button("✦ 壁纸工坊");
    private final Button themeToggleBtn = new Button("☀ 浅色模式");

    private final WallpaperBackdropPane wallpaperBackdrop;
    private final WallpaperStudioOverlay wallpaperStudio;

    private final StackPane contentStack = new StackPane();
    private final Map<String, Button> navButtons = new LinkedHashMap<>();
    private final Map<String, Node> viewMap = new LinkedHashMap<>();
    private String activeKey;

    private final ServersView serversView;
    private final FileUploadView fileUploadView;
    private final TerminalView terminalView;
    private final UpgradeTasksView upgradeTasksView;
    private final AssistantView assistantView;
    private final KnowledgeBaseView knowledgeBaseView;
    private final SettingsView settingsView;

    public MainWindow(AppContext ctx, Stage stage) {
        this.ctx = ctx;
        this.wallpaperBackdrop = new WallpaperBackdropPane(ctx.getWallpaperService(), ctx.getBackgroundExecutor());
        this.wallpaperBackdrop.attachToStage(stage);
        this.wallpaperStudio = new WallpaperStudioOverlay(ctx, cfg -> {
            wallpaperBackdrop.applyConfig(cfg);
            updateGlassOpacityStyle(cfg);
        });
        this.wallpaperBackdrop.setStatusCallback(msg -> Platform.runLater(() -> wallpaperStudio.showExternalStatus(msg)));
        this.wallpaperBackdrop.setActiveStateCallback(active -> Platform.runLater(() -> {
            if (active) {
                if (!getStyleClass().contains("wallpaper-active")) {
                    getStyleClass().add("wallpaper-active");
                }
                updateGlassOpacityStyle(ctx.getWallpaperService().getConfig());
            } else {
                getStyleClass().remove("wallpaper-active");
                setStyle("");
            }
            syncThemeToggleText();
        }));

        this.knowledgeBaseView = new KnowledgeBaseView(ctx);
        this.fileUploadView = new FileUploadView(
                ctx,
                dir -> Platform.runLater(() -> remotePathLabel.setText(dir)),
                () -> switchTo("servers"));
        this.terminalView = new TerminalView(ctx, () -> switchTo("servers"));
        this.upgradeTasksView = new UpgradeTasksView(
                ctx,
                () -> switchTo("upload"),
                () -> knowledgeBaseView.refreshEntries());
        this.knowledgeBaseView.setOnCreateUpgradeTask(entry -> {
            switchTo("tasks");
            upgradeTasksView.openCreateTaskForManual(entry);
        });
        this.assistantView = new AssistantView(
                ctx,
                entryId -> {
                    switchTo("knowledge");
                    knowledgeBaseView.openEntryById(entryId);
                },
                (question, answerMd, validationNote, requireDraftOnly, citationCount) -> {
                    switchTo("knowledge");
                    knowledgeBaseView.startPrefilledFromAi(
                            question, answerMd, validationNote, requireDraftOnly, citationCount);
                });
        this.serversView = new ServersView(ctx, () -> {
            fileUploadView.onServerConnected();
            switchTo("upload");
        });
        this.settingsView = new SettingsView(ctx, () -> {
            assistantView.refreshProviders();
            knowledgeBaseView.checkRebuildStatus();
            knowledgeBaseView.refreshEntries();
            serversView.refreshList();
        });

        // Keep all views permanently mounted in the scene graph and toggle visibility
        // so sidebar switching avoids full JavaFX CSS/layout recomputation.
        registerView("servers", serversView);
        registerView("upload", fileUploadView);
        registerView("terminal", terminalView);
        registerView("tasks", upgradeTasksView);
        registerView("assistant", assistantView);
        registerView("knowledge", knowledgeBaseView);
        registerView("settings", settingsView);

        mainLayout.setTop(buildTopBar());
        mainLayout.setLeft(buildNavRail());
        mainLayout.setCenter(contentStack);
        mainLayout.setBottom(buildFooterBar());

        getChildren().addAll(wallpaperBackdrop, mainLayout, wallpaperStudio);

        ctx.getWallpaperService().addListener(cfg -> Platform.runLater(() -> {
            wallpaperBackdrop.applyConfig(cfg);
            updateGlassOpacityStyle(cfg);
            syncThemeToggleText();
        }));
        ctx.getWallpaperService().addAppearanceModeListener(mode -> Platform.runLater(() -> applyAppearanceMode(mode)));
        ThemeManager.addListener(theme -> Platform.runLater(() ->
                updateGlassOpacityStyle(ctx.getWallpaperService().getConfig())));

        WallpaperConfig initialWp = ctx.getWallpaperService().getConfig();
        AppearanceMode initialMode = ctx.getWallpaperService().getAppearanceMode();
        wallpaperBackdrop.setFocusModeSuspended(initialMode == AppearanceMode.FOCUS);
        wallpaperBackdrop.applyConfig(initialWp);
        applyAppearanceMode(initialMode);

        ctx.getServerConnectionService().addStateListener((server, state) ->
                Platform.runLater(() -> updateTopBarConnection(server, state)));
        updateTopBarConnection(null, ConnectionState.DISCONNECTED);

        syncThemeToggleText();
        switchTo("servers");
    }

    private void applyAppearanceMode(AppearanceMode mode) {
        boolean focus = mode == AppearanceMode.FOCUS;
        wallpaperBackdrop.setFocusModeSuspended(focus);
        if (focus) {
            if (!getStyleClass().contains("focus-mode")) {
                getStyleClass().add("focus-mode");
            }
            getStyleClass().remove("wallpaper-active");
            setStyle("");
        } else {
            getStyleClass().remove("focus-mode");
            WallpaperConfig cfg = ctx.getWallpaperService().getConfig();
            if (cfg.hasActiveSource()) {
                updateGlassOpacityStyle(cfg);
            }
        }
        syncThemeToggleText();
    }

    private HBox buildFooterBar() {
        HBox bar = new HBox(10);
        bar.getStyleClass().add("footer-bar");
        bar.setAlignment(Pos.CENTER_LEFT);

        themeStatusLabel.getStyleClass().add("muted-text");
        themeStatusLabel.setMinWidth(0);

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        focusModeBtn.getStyleClass().add("focus-fab");
        focusModeBtn.setMinWidth(Region.USE_PREF_SIZE);
        focusModeBtn.setTooltip(new Tooltip("在“专注模式（高对比运维界面，暂停动态壁纸）”与“个性化模式（保留壁纸与玻璃拟态）”之间一键切换，不丢失配置与当前工作状态"));
        focusModeBtn.setOnAction(e -> ctx.getWallpaperService().toggleAppearanceMode());

        wallpaperBtn.getStyleClass().add("wallpaper-fab");
        wallpaperBtn.setMinWidth(Region.USE_PREF_SIZE);
        wallpaperBtn.setTooltip(new Tooltip("打开 Wallpaper Engine 动态壁纸与背景工坊（快捷键 Alt + Shift + T）"));
        wallpaperBtn.setOnAction(e -> toggleWallpaperStudio());

        themeToggleBtn.getStyleClass().add("theme-fab");
        themeToggleBtn.setMinWidth(Region.USE_PREF_SIZE);
        themeToggleBtn.setTooltip(new Tooltip("切换深色现代渐变模式 / 浅色天蓝工作模式（自动保存偏好）"));
        themeToggleBtn.setOnAction(e -> {
            ThemeManager.toggleTheme();
            syncThemeToggleText();
        });

        bar.getChildren().addAll(themeStatusLabel, spacer, focusModeBtn, wallpaperBtn, themeToggleBtn);
        return bar;
    }

    public void toggleWallpaperStudio() {
        if (wallpaperStudio.isOverlayOpen()) {
            wallpaperStudio.closeOverlay();
        } else {
            wallpaperStudio.openOverlay();
        }
    }

    public boolean closeWallpaperStudioIfOpen() {
        if (wallpaperStudio.isOverlayOpen()) {
            wallpaperStudio.closeOverlay();
            return true;
        }
        return false;
    }

    public void dispose() {
        wallpaperBackdrop.dispose();
    }

    private void updateGlassOpacityStyle(WallpaperConfig cfg) {
        if (ctx.getWallpaperService().isFocusMode() || cfg == null || !cfg.hasActiveSource()) {
            setStyle("");
            return;
        }
        double base = Math.max(0.15, Math.min(0.92, cfg.getPanelOpacityPercent() / 100.0));
        if (ThemeManager.isDark()) {
            double bar = clampAlpha(base * 0.94, 0.14, 0.90);
            double card = clampAlpha(base, 0.16, 0.92);
            double panel = clampAlpha(base + 0.14, 0.28, 0.94);
            double empty = clampAlpha(base * 0.50, 0.08, 0.65);
            double list = clampAlpha(base * 0.66, 0.10, 0.80);
            setStyle(String.format(Locale.ROOT,
                    "-ops-glass-bar: rgba(14, 17, 40, %.3f); "
                    + "-ops-glass-card: rgba(15, 19, 44, %.3f); "
                    + "-ops-glass-panel: rgba(17, 21, 50, %.3f); "
                    + "-ops-glass-empty: rgba(15, 19, 44, %.3f); "
                    + "-ops-glass-list: rgba(10, 14, 34, %.3f);",
                    bar, card, panel, empty, list));
        } else {
            // Light mode: keep glass significantly more translucent so bright wallpapers shine through vividly
            double bar = clampAlpha(base * 0.78, 0.14, 0.85);
            double card = clampAlpha(base * 0.80, 0.14, 0.86);
            double panel = clampAlpha(base * 1.05, 0.26, 0.92);
            double empty = clampAlpha(base * 0.30, 0.06, 0.50);
            double list = clampAlpha(base * 0.44, 0.08, 0.72);
            setStyle(String.format(Locale.ROOT,
                    "-ops-glass-bar: rgba(255, 255, 255, %.3f); "
                    + "-ops-glass-card: rgba(255, 255, 255, %.3f); "
                    + "-ops-glass-panel: rgba(255, 255, 255, %.3f); "
                    + "-ops-glass-empty: rgba(255, 255, 255, %.3f); "
                    + "-ops-glass-list: rgba(255, 255, 255, %.3f);",
                    bar, card, panel, empty, list));
        }
    }

    private static double clampAlpha(double v, double min, double max) {
        return Math.max(min, Math.min(max, v));
    }

    public void syncThemeToggleText() {
        boolean focus = ctx.getWallpaperService().isFocusMode();
        WallpaperConfig wp = ctx.getWallpaperService().getConfig();
        String modeLabel = focus ? "专注模式（高对比）" : "个性化模式";
        String wpSuffix = (!focus && wp.hasActiveSource() && !wp.getTitle().isBlank())
                ? "  ·  壁纸：" + wp.getTitle()
                : "";
        if (ThemeManager.isDark()) {
            themeStatusLabel.setText("外观：深色 · " + modeLabel + wpSuffix);
            themeToggleBtn.setText("☀ 切换浅色模式");
        } else {
            themeStatusLabel.setText("外观：浅色 · " + modeLabel + wpSuffix);
            themeToggleBtn.setText("🌙 切换深色模式");
        }
        focusModeBtn.getStyleClass().remove("focus-fab-active");
        if (focus) {
            focusModeBtn.setText("🎯 专注模式：开");
            focusModeBtn.getStyleClass().add("focus-fab-active");
        } else {
            focusModeBtn.setText("✦ 个性化模式");
        }
    }

    private void registerView(String key, Node view) {
        view.setVisible(false);
        view.setManaged(false);
        viewMap.put(key, view);
        contentStack.getChildren().add(view);
    }

    private HBox buildTopBar() {
        HBox bar = new HBox(12);
        bar.getStyleClass().add("top-bar");
        bar.setAlignment(Pos.CENTER_LEFT);

        Label brand = new Label("OpsKnowledge SFTP");
        brand.getStyleClass().add("app-brand");
        brand.setMinWidth(Region.USE_PREF_SIZE);

        serverBadge.getStyleClass().addAll("badge", "badge-disconnected");
        serverBadge.setMinWidth(Region.USE_PREF_SIZE);
        serverBadge.setTooltip(serverBadgeTooltip);
        remotePathLabel.getStyleClass().add("muted-text");
        remotePathLabel.setMinWidth(0);

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        Button geminiWebBtn = new Button("✦ Gemini 网页窗口");
        geminiWebBtn.getStyleClass().add("secondary-button");
        geminiWebBtn.setMinWidth(Region.USE_PREF_SIZE);
        geminiWebBtn.setOnAction(e -> {
            ctx.getBackgroundExecutor().submit(() -> {
                ChromeAppLauncher.LaunchResult res = ctx.getChromeAppLauncher().openGeminiAppWindow();
                if (!res.success()) {
                    Platform.runLater(() -> UiDialogs.showError(
                            getScene() == null ? null : getScene().getWindow(),
                            "打开 Gemini 失败", res.message(), null));
                }
            });
        });

        quickDisconnectBtn.getStyleClass().add("secondary-button");
        quickDisconnectBtn.setMinWidth(Region.USE_PREF_SIZE);
        quickDisconnectBtn.setVisible(false);
        quickDisconnectBtn.setManaged(false);
        quickDisconnectBtn.setOnAction(e -> {
            quickDisconnectBtn.setDisable(true);
            ctx.getBackgroundExecutor().submit(() -> {
                ctx.getServerConnectionService().disconnect();
                Platform.runLater(() -> {
                    quickDisconnectBtn.setDisable(false);
                    serversView.refreshList();
                    fileUploadView.onServerDisconnected();
                });
            });
        });

        bar.getChildren().addAll(brand, serverBadge, remotePathLabel, spacer, geminiWebBtn, quickDisconnectBtn);
        return bar;
    }

    private VBox buildNavRail() {
        VBox rail = new VBox(6);
        rail.getStyleClass().add("nav-rail");

        addNavItem(rail, "servers", "服务器");
        addNavItem(rail, "upload", "文件管理");
        addNavItem(rail, "terminal", "命令行终端");
        addNavItem(rail, "tasks", "升级任务");
        addNavItem(rail, "assistant", "知识助手");
        addNavItem(rail, "knowledge", "知识库");
        addNavItem(rail, "settings", "设置");

        return rail;
    }

    private void addNavItem(VBox rail, String key, String title) {
        Button btn = new Button(title);
        btn.getStyleClass().add("nav-button");
        btn.setOnAction(e -> switchTo(key));
        navButtons.put(key, btn);
        rail.getChildren().add(btn);
    }

    private void switchTo(String key) {
        if (key.equals(activeKey)) {
            return;
        }
        activeKey = key;

        for (Map.Entry<String, Button> entry : navButtons.entrySet()) {
            boolean isActive = entry.getKey().equals(key);
            if (isActive) {
                if (!entry.getValue().getStyleClass().contains("nav-button-active")) {
                    entry.getValue().getStyleClass().add("nav-button-active");
                }
            } else {
                entry.getValue().getStyleClass().remove("nav-button-active");
            }
        }

        for (Map.Entry<String, Node> entry : viewMap.entrySet()) {
            boolean isActive = entry.getKey().equals(key);
            Node node = entry.getValue();
            node.setVisible(isActive);
            node.setManaged(isActive);
        }

        // Trigger lightweight/async view activation hooks without blocking the FX thread
        switch (key) {
            case "servers" -> serversView.refreshList();
            case "upload" -> fileUploadView.onTabActivated();
            case "terminal" -> terminalView.onViewActivated();
            case "tasks" -> upgradeTasksView.refreshTasks();
            case "assistant" -> assistantView.refreshProviders();
            case "knowledge" -> knowledgeBaseView.refreshEntries();
            case "settings" -> settingsView.refreshAll();
            default -> {}
        }
    }

    private void updateTopBarConnection(ServerProfile server, ConnectionState state) {
        serverBadge.getStyleClass().removeAll("badge-connected", "badge-disconnected", "badge-error", "badge-warning");
        String detail = ctx.getServerConnectionService().getLastStateDetail();
        String srvPrefix = server != null ? "[" + server.getName() + "] " : "";
        switch (state) {
            case CONNECTED -> {
                serverBadge.setText(srvPrefix + "已连接");
                serverBadge.getStyleClass().add("badge-connected");
                remotePathLabel.setText(ctx.getServerConnectionService().getCurrentRemoteDir());
                quickDisconnectBtn.setVisible(true);
                quickDisconnectBtn.setManaged(true);
            }
            case CONNECTING -> {
                serverBadge.setText(srvPrefix + "连接中...");
                serverBadge.getStyleClass().add("badge-warning");
                quickDisconnectBtn.setVisible(false);
                quickDisconnectBtn.setManaged(false);
            }
            case UNSTABLE -> {
                serverBadge.setText(srvPrefix + "连接不稳定");
                serverBadge.getStyleClass().add("badge-warning");
                quickDisconnectBtn.setVisible(true);
                quickDisconnectBtn.setManaged(true);
            }
            case AUTH_FAILED -> {
                serverBadge.setText(srvPrefix + "认证失败");
                serverBadge.getStyleClass().add("badge-error");
                remotePathLabel.setText("");
                quickDisconnectBtn.setVisible(false);
                quickDisconnectBtn.setManaged(false);
            }
            case HOST_KEY_MISMATCH -> {
                serverBadge.setText(srvPrefix + "主机指纹异常");
                serverBadge.getStyleClass().add("badge-error");
                remotePathLabel.setText("");
                quickDisconnectBtn.setVisible(false);
                quickDisconnectBtn.setManaged(false);
            }
            case ERROR -> {
                serverBadge.setText(srvPrefix + "连接异常");
                serverBadge.getStyleClass().add("badge-error");
                remotePathLabel.setText("");
                quickDisconnectBtn.setVisible(false);
                quickDisconnectBtn.setManaged(false);
            }
            default -> {
                serverBadge.setText("未连接服务器");
                serverBadge.getStyleClass().add("badge-disconnected");
                remotePathLabel.setText("");
                quickDisconnectBtn.setVisible(false);
                quickDisconnectBtn.setManaged(false);
            }
        }
        serverBadgeTooltip.setText(detail != null && !detail.isBlank() ? detail : state.getDisplayName());
    }
}
