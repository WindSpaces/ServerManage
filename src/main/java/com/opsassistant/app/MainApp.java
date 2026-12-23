package com.opsassistant.app;

import com.opsassistant.ui.MainWindow;
import com.opsassistant.ui.ThemeManager;
import javafx.application.Application;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.ButtonType;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.stage.Stage;

import java.nio.file.Path;

public class MainApp extends Application {
    private AppContext appContext;
    private MainWindow mainWindow;

    @Override
    public void start(Stage stage) {
        Path dataDir = AppPaths.resolveDataDir();
        this.appContext = new AppContext(dataDir);

        this.mainWindow = new MainWindow(appContext, stage);
        Scene scene = new Scene(mainWindow, 1260, 800);
        ThemeManager.initialize(appContext.getAppSettingRepository(), scene);
        mainWindow.syncThemeToggleText();

        // Global shortcut Alt+Shift+T toggles Wallpaper Studio (matching Antigravity); Esc closes it
        scene.addEventFilter(KeyEvent.KEY_PRESSED, event -> {
            if (event.isAltDown() && event.isShiftDown() && event.getCode() == KeyCode.T) {
                mainWindow.toggleWallpaperStudio();
                event.consume();
            } else if (event.getCode() == KeyCode.ESCAPE && mainWindow.closeWallpaperStudioIfOpen()) {
                event.consume();
            }
        });

        stage.setTitle("OpsKnowledge SFTP — 服务器文件上传与个人升级知识库");
        stage.setMinWidth(1180);
        stage.setMinHeight(760);
        stage.setScene(scene);

        stage.setOnCloseRequest(event -> {
            boolean hasUploads = appContext.getFileUploadService().hasActiveTasks();
            boolean hasDownloads = appContext.getFileDownloadService().hasActiveDownloads();
            if (hasUploads || hasDownloads) {
                Alert confirm = new Alert(Alert.AlertType.CONFIRMATION);
                confirm.initOwner(stage);
                com.opsassistant.ui.component.UiDialogs.applyTheme(confirm.getDialogPane());
                confirm.setTitle("确认退出");
                String transferDesc = (hasUploads && hasDownloads)
                        ? "文件上传与下载任务"
                        : (hasUploads ? "文件上传任务" : "文件下载任务");
                confirm.setHeaderText("当前仍有正在进行的" + transferDesc);
                confirm.setContentText("退出应用将取消未完成的传输任务（仅清理临时文件，不会破坏已有原文件）并清空当前会话凭据，确定要退出吗？");
                if (confirm.showAndWait().orElse(ButtonType.CANCEL) != ButtonType.OK) {
                    event.consume();
                    return;
                }
            }
            mainWindow.dispose();
            appContext.shutdown();
        });

        stage.show();
    }

    @Override
    public void stop() {
        if (mainWindow != null) {
            mainWindow.dispose();
        }
        if (appContext != null) {
            appContext.shutdown();
        }
    }
}
