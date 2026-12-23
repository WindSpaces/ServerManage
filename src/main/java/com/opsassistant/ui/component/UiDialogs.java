package com.opsassistant.ui.component;

import com.opsassistant.domain.server.HostKeyInfo;
import com.opsassistant.domain.server.RemoteFileEntry;
import com.opsassistant.domain.transfer.ConflictDecision;
import com.opsassistant.domain.transfer.DirectoryUploadPlan;
import com.opsassistant.domain.transfer.PublishRecoveryInspection;
import com.opsassistant.domain.transfer.UploadJobRecord;
import com.opsassistant.domain.transfer.UploadTask;
import com.opsassistant.infrastructure.sftp.DirectoryExclusionMatcher;
import com.opsassistant.infrastructure.sftp.HostKeyPromptCallback;
import com.opsassistant.infrastructure.sftp.RemoteTempBackupNaming;
import com.opsassistant.ui.ThemeManager;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Dialog;
import javafx.scene.control.DialogPane;
import javafx.scene.control.Label;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.Window;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

public final class UiDialogs {
    public enum UnsavedDecision {
        SAVE_AND_CONTINUE,
        DISCARD_AND_CONTINUE,
        CANCEL
    }

    private UiDialogs() {}

    public static void applyTheme(DialogPane pane) {
        ThemeManager.applyToDialogPane(pane);
    }

    public static UnsavedDecision askUnsavedChanges(Window owner, String itemDescription) {
        Alert alert = new Alert(Alert.AlertType.CONFIRMATION);
        if (owner != null) alert.initOwner(owner);
        applyTheme(alert.getDialogPane());
        alert.setTitle("存在未保存的修改");
        alert.setHeaderText("当前正在编辑的“" + itemDescription + "”有尚未保存的更改");
        alert.setContentText("是否先保存当前修改，再继续切换或关闭？");

        ButtonType saveBtn = new ButtonType("保存并继续", ButtonBar.ButtonData.YES);
        ButtonType discardBtn = new ButtonType("不保存并继续", ButtonBar.ButtonData.NO);
        ButtonType cancelBtn = new ButtonType("取消", ButtonBar.ButtonData.CANCEL_CLOSE);
        alert.getButtonTypes().setAll(saveBtn, discardBtn, cancelBtn);

        Optional<ButtonType> result = alert.showAndWait();
        if (result.isPresent() && result.get() == saveBtn) {
            return UnsavedDecision.SAVE_AND_CONTINUE;
        }
        if (result.isPresent() && result.get() == discardBtn) {
            return UnsavedDecision.DISCARD_AND_CONTINUE;
        }
        return UnsavedDecision.CANCEL;
    }

    public static void showError(Window owner, String title, String userMessage, String technicalDetail) {
        Runnable task = () -> {
            Alert alert = new Alert(Alert.AlertType.ERROR);
            if (owner != null) alert.initOwner(owner);
            applyTheme(alert.getDialogPane());
            alert.setTitle(title);
            alert.setHeaderText(userMessage);
            alert.setContentText("请根据提示检查配置或重试。");
            if (technicalDetail != null && !technicalDetail.isBlank()) {
                TextArea area = new TextArea(technicalDetail);
                area.setEditable(false);
                area.setWrapText(true);
                area.setMaxWidth(Double.MAX_VALUE);
                area.setPrefHeight(120);
                alert.getDialogPane().setExpandableContent(area);
            }
            alert.showAndWait();
        };
        if (Platform.isFxApplicationThread()) {
            task.run();
        } else {
            Platform.runLater(task);
        }
    }

    public static void showInfo(Window owner, String title, String header, String content) {
        Runnable task = () -> {
            Alert alert = new Alert(Alert.AlertType.INFORMATION);
            if (owner != null) alert.initOwner(owner);
            applyTheme(alert.getDialogPane());
            alert.setTitle(title);
            alert.setHeaderText(header);
            alert.setContentText(content);
            alert.showAndWait();
        };
        if (Platform.isFxApplicationThread()) {
            task.run();
        } else {
            Platform.runLater(task);
        }
    }

    public static boolean showConfirm(Window owner, String title, String header, String content) {
        Alert alert = new Alert(Alert.AlertType.CONFIRMATION);
        if (owner != null) alert.initOwner(owner);
        applyTheme(alert.getDialogPane());
        alert.setTitle(title);
        alert.setHeaderText(header);
        alert.setContentText(content);
        return alert.showAndWait().orElse(ButtonType.CANCEL) == ButtonType.OK;
    }

    /**
     * Thread-safe HostKeyPromptCallback that bridges background SSH handshake thread to JavaFX UI thread.
     */
    public static HostKeyPromptCallback createFxHostKeyCallback(Window owner, Runnable onFingerprintSaved) {
        return new HostKeyPromptCallback() {
            @Override
            public boolean confirmUnknownHostKey(HostKeyInfo info) {
                CompletableFuture<Boolean> future = new CompletableFuture<>();
                Platform.runLater(() -> {
                    Alert alert = new Alert(Alert.AlertType.CONFIRMATION);
                    if (owner != null) alert.initOwner(owner);
                    applyTheme(alert.getDialogPane());
                    alert.setTitle("验证主机密钥指纹");
                    alert.setHeaderText("首次连接未知主机：" + info.host() + ":" + info.port());
                    alert.setContentText(
                            "密钥算法：" + info.algorithm() + "\n"
                                    + "SHA-256 指纹：" + info.sha256Fingerprint() + "\n\n"
                                    + "请核对以上指纹是否与目标服务器一致。\n"
                                    + "点击“信任并连接”后将保存该指纹用于后续校验。");
                    ButtonType trustBtn = new ButtonType("信任并连接", ButtonBar.ButtonData.OK_DONE);
                    ButtonType rejectBtn = new ButtonType("拒绝", ButtonBar.ButtonData.CANCEL_CLOSE);
                    alert.getButtonTypes().setAll(trustBtn, rejectBtn);
                    Optional<ButtonType> res = alert.showAndWait();
                    future.complete(res.isPresent() && res.get() == trustBtn);
                });
                return future.join();
            }

            @Override
            public void onHostKeyMismatch(HostKeyInfo info) {
                CompletableFuture<Void> future = new CompletableFuture<>();
                Platform.runLater(() -> {
                    Alert alert = new Alert(Alert.AlertType.ERROR);
                    if (owner != null) alert.initOwner(owner);
                    applyTheme(alert.getDialogPane());
                    alert.setTitle("安全警告：主机指纹已变更");
                    alert.setHeaderText("已阻止连接到 " + info.host() + ":" + info.port());
                    alert.setContentText(
                            "目标主机的公钥指纹与已保存记录不一致！\n\n"
                                    + "已保存指纹：" + info.expectedFingerprint() + "\n"
                                    + "当前指纹：" + info.sha256Fingerprint() + "（" + info.algorithm() + "）\n\n"
                                    + "如果服务器确实重装了系统，请在确认安全后手动在服务器配置页清除旧指纹再重连。");
                    alert.showAndWait();
                    future.complete(null);
                });
                future.join();
            }

            @Override
            public void onHostKeyAccepted(HostKeyInfo info) {
                if (onFingerprintSaved != null) {
                    Platform.runLater(onFingerprintSaved);
                }
            }
        };
    }

    /**
     * Thread-safe duplicate filename conflict dialog called from background upload worker.
     */
    public static ConflictDecision askUploadConflict(Window owner, UploadTask task, String suggestedRename) {
        return askUploadConflict(owner, task, suggestedRename, RemoteTempBackupNaming.DEFAULT_BACKUP_RETENTION_DAYS);
    }

    public static ConflictDecision askUploadConflict(Window owner, UploadTask task, String suggestedRename, int backupRetentionDays) {
        CompletableFuture<ConflictDecision> future = new CompletableFuture<>();
        Platform.runLater(() -> {
            Dialog<ConflictDecision> dialog = new Dialog<>();
            if (owner != null) dialog.initOwner(owner);
            applyTheme(dialog.getDialogPane());
            dialog.setTitle("同名文件冲突");
            dialog.setHeaderText("远程目录中已存在同名文件：" + task.getTargetFullPath());

            ButtonType overwriteBtn = new ButtonType("覆盖远程文件", ButtonBar.ButtonData.LEFT);
            ButtonType renameBtn = new ButtonType("重命名上传", ButtonBar.ButtonData.OK_DONE);
            ButtonType skipBtn = new ButtonType("跳过此文件", ButtonBar.ButtonData.NO);
            ButtonType cancelBtn = new ButtonType("取消", ButtonBar.ButtonData.CANCEL_CLOSE);
            dialog.getDialogPane().getButtonTypes().setAll(overwriteBtn, renameBtn, skipBtn, cancelBtn);

            VBox content = new VBox(10);
            content.setPadding(new Insets(10));
            content.setPrefWidth(480);

            String retentionNote = backupRetentionDays > 0
                    ? "默认保留同目录旧文件备份 " + backupRetentionDays + " 天"
                    : "当前设置为替换后立即清理备份";
            Label safetyNote = new Label(
                    "安全替换保护：选择覆盖时，应用会先将新文件写入同目录临时文件并核对大小，将保留旧文件备份直到替换完成（"
                            + retentionNote + "）。若中途失败、断网或取消，原远程文件将保持完整。");
            safetyNote.setWrapText(true);
            safetyNote.getStyleClass().add("muted-text");

            CheckBox deleteBackupImmediatelyCheck = new CheckBox("替换成功后立即清理本次旧文件备份（默认保留以确保可回滚）");
            deleteBackupImmediatelyCheck.setSelected(backupRetentionDays <= 0);
            deleteBackupImmediatelyCheck.setWrapText(true);

            Label hint = new Label("若选择“重命名上传”，可在下方修改目标文件名：");
            hint.setWrapText(true);
            TextField renameField = new TextField(suggestedRename);
            content.getChildren().addAll(safetyNote, deleteBackupImmediatelyCheck, hint, renameField);
            dialog.getDialogPane().setContent(content);

            dialog.setResultConverter(btn -> {
                if (btn == overwriteBtn) return ConflictDecision.overwrite(!deleteBackupImmediatelyCheck.isSelected());
                if (btn == renameBtn) return ConflictDecision.rename(renameField.getText().trim());
                if (btn == skipBtn) return ConflictDecision.skip();
                return ConflictDecision.cancel();
            });

            future.complete(dialog.showAndWait().orElse(ConflictDecision.cancel()));
        });
        return future.join();
    }

    /**
     * Asks the user to confirm overwriting an existing local file on download and whether to keep a local backup.
     *
     * @return Optional.empty() if cancelled; Optional.of(retainLocalBackup) if confirmed
     */
    public static Optional<Boolean> askLocalDownloadOverwrite(Window owner, Path localTarget) {
        Dialog<Boolean> dialog = new Dialog<>();
        if (owner != null) dialog.initOwner(owner);
        applyTheme(dialog.getDialogPane());
        dialog.setTitle("本地文件已存在");
        dialog.setHeaderText("确认覆盖本地文件：" + localTarget.toAbsolutePath());

        ButtonType overwriteBtn = new ButtonType("安全覆盖下载", ButtonBar.ButtonData.OK_DONE);
        ButtonType cancelBtn = new ButtonType("取消", ButtonBar.ButtonData.CANCEL_CLOSE);
        dialog.getDialogPane().getButtonTypes().setAll(overwriteBtn, cancelBtn);

        VBox content = new VBox(10);
        content.setPadding(new Insets(10));
        content.setPrefWidth(460);
        Label info = new Label(
                "安全下载保护：应用会先下载到同目录临时文件并校验完整大小，校验通过后再替换原文件。"
                        + "如果中途失败、断网或取消，仅清理临时文件，原本地文件不会受损。");
        info.setWrapText(true);
        info.getStyleClass().add("muted-text");

        CheckBox keepLocalBackupCheck = new CheckBox("覆盖前在同目录保留原本地文件备份（.servermanage-backup-*.bak）");
        keepLocalBackupCheck.setSelected(false);
        keepLocalBackupCheck.setWrapText(true);

        content.getChildren().addAll(info, keepLocalBackupCheck);
        dialog.getDialogPane().setContent(content);
        dialog.setResultConverter(btn -> btn == overwriteBtn ? keepLocalBackupCheck.isSelected() : null);
        return dialog.showAndWait();
    }

    /**
     * Displays discovered leftover application temp files (.servermanage-upload-*.part) and asks for confirmation.
     */
    public static boolean confirmCleanupLeftoverTempFiles(Window owner, String remoteDir, List<RemoteFileEntry> leftovers) {
        if (leftovers == null || leftovers.isEmpty()) return false;
        Alert alert = new Alert(Alert.AlertType.CONFIRMATION);
        if (owner != null) alert.initOwner(owner);
        applyTheme(alert.getDialogPane());
        alert.setTitle("清理遗留上传临时文件");
        alert.setHeaderText("在目录 " + remoteDir + " 检测到 " + leftovers.size() + " 个异常遗留临时文件");
        StringBuilder sb = new StringBuilder("仅清理应用生成的 .servermanage-upload-*.part 临时文件，不会触碰任何正式业务文件：\n\n");
        for (int i = 0; i < Math.min(10, leftovers.size()); i++) {
            RemoteFileEntry e = leftovers.get(i);
            sb.append("• ").append(e.name()).append("（").append(e.size()).append(" B）\n");
        }
        if (leftovers.size() > 10) {
            sb.append("... 共 ").append(leftovers.size()).append(" 个文件\n");
        }
        sb.append("\n确定要删除这些遗留临时文件吗？");
        alert.setContentText(sb.toString());
        return alert.showAndWait().orElse(ButtonType.CANCEL) == ButtonType.OK;
    }

    @FunctionalInterface
    public interface DirectoryPlanSupplier {
        DirectoryUploadPlan replan(Path localDir, List<String> exclusionRules) throws IOException;
    }

    /**
     * P2-1: Shows a pre-upload directory scan preview dialog allowing the user to review counts,
     * tweak per-batch exclusion rules, and confirm recursive upload.
     */
    public static Optional<DirectoryUploadPlan> showDirectoryUploadPreviewDialog(
            Window owner,
            Path localDir,
            String remoteBaseDir,
            List<String> initialExclusions,
            DirectoryUploadPlan initialPlan,
            DirectoryPlanSupplier replanner) {
        Dialog<DirectoryUploadPlan> dialog = new Dialog<>();
        if (owner != null) dialog.initOwner(owner);
        applyTheme(dialog.getDialogPane());
        dialog.setTitle("目录上传预览与确认");
        dialog.setHeaderText("确认递归上传本地文件夹：" + localDir.getFileName());

        ButtonType startBtn = new ButtonType("确认开始上传", ButtonBar.ButtonData.OK_DONE);
        ButtonType cancelBtn = new ButtonType("取消", ButtonBar.ButtonData.CANCEL_CLOSE);
        dialog.getDialogPane().getButtonTypes().setAll(startBtn, cancelBtn);

        final DirectoryUploadPlan[] currentPlan = {initialPlan};

        VBox content = new VBox(10);
        content.setPadding(new Insets(10));
        content.setPrefWidth(560);

        GridPane infoGrid = new GridPane();
        infoGrid.setHgap(12);
        infoGrid.setVgap(6);

        Label localVal = new Label(localDir.toAbsolutePath().toString());
        localVal.setWrapText(true);
        Label remoteVal = new Label();
        remoteVal.setWrapText(true);
        Label dirCountVal = new Label();
        Label fileCountVal = new Label();
        Label excludedVal = new Label();
        Label symlinkVal = new Label();

        infoGrid.addRow(0, boldLabel("本地目录："), localVal);
        infoGrid.addRow(1, boldLabel("远程目标："), remoteVal);
        infoGrid.addRow(2, boldLabel("目录数量："), dirCountVal);
        infoGrid.addRow(3, boldLabel("文件数量："), fileCountVal);
        infoGrid.addRow(4, boldLabel("已排除项："), excludedVal);
        infoGrid.addRow(5, boldLabel("跳过符号链接："), symlinkVal);

        Label rulesHint = new Label("本次排除规则（逗号分隔，仅对本次上传生效；默认规则可在“设置”页修改）：");
        rulesHint.getStyleClass().add("muted-text");
        rulesHint.setWrapText(true);

        TextField rulesField = new TextField(DirectoryExclusionMatcher.formatRulesText(initialExclusions));
        HBox.setHgrow(rulesField, Priority.ALWAYS);
        Button rescanBtn = new Button("重新扫描预览");
        rescanBtn.getStyleClass().add("secondary-button");
        HBox rulesRow = new HBox(8, rulesField, rescanBtn);
        rulesRow.setAlignment(Pos.CENTER_LEFT);

        Label previewErrorLbl = new Label();
        previewErrorLbl.getStyleClass().add("upload-error-text");
        previewErrorLbl.setWrapText(true);
        previewErrorLbl.setVisible(false);
        previewErrorLbl.setManaged(false);

        Label filesHeader = new Label("待上传文件预览（最多展示前 30 项）：");
        filesHeader.getStyleClass().add("muted-text");
        TextArea previewArea = new TextArea();
        previewArea.setEditable(false);
        previewArea.setPrefRowCount(6);
        previewArea.setWrapText(false);

        Label safetyNote = new Label(
                "安全保护：强制跳过符号链接；路径自动规范化并防目录穿越；每个文件均按“临时文件→校验→安全替换”执行；"
                        + "若某个分支目录创建失败，将立即中止该分支并明确标记受影响文件。");
        safetyNote.setWrapText(true);
        safetyNote.getStyleClass().add("muted-text");

        Runnable renderPlan = () -> {
            DirectoryUploadPlan p = currentPlan[0];
            Node okNode = dialog.getDialogPane().lookupButton(startBtn);
            if (p == null) {
                remoteVal.setText(remoteBaseDir);
                dirCountVal.setText("0");
                fileCountVal.setText("0");
                excludedVal.setText("0");
                symlinkVal.setText("0");
                previewArea.setText("");
                if (okNode != null) okNode.setDisable(true);
                return;
            }
            remoteVal.setText(p.remoteTargetRootDir());
            dirCountVal.setText(p.directoryCount() + " 个目录（含根目录）");
            fileCountVal.setText(p.fileCount() + " 个文件，共 " + formatReadableSize(p.totalBytes()));
            excludedVal.setText(p.excludedItemsCount() + " 项");
            symlinkVal.setText(p.skippedSymlinksCount() + " 个（安全策略强制不跟随）");

            StringBuilder sb = new StringBuilder();
            int shown = Math.min(30, p.files().size());
            for (int i = 0; i < shown; i++) {
                DirectoryUploadPlan.PlannedFile pf = p.files().get(i);
                sb.append(pf.relativePosixPath())
                        .append("  (").append(formatReadableSize(pf.sizeBytes())).append(")\n");
            }
            if (p.files().size() > shown) {
                sb.append("... 其余 ").append(p.files().size() - shown).append(" 个文件\n");
            } else if (p.files().isEmpty()) {
                sb.append("（当前规则下无待上传文件，仅会创建空目录结构）");
            }
            previewArea.setText(sb.toString());
            if (okNode != null) {
                okNode.setDisable(p.directoryCount() == 0 && p.fileCount() == 0);
            }
        };

        rescanBtn.setOnAction(e -> {
            if (replanner == null) return;
            try {
                List<String> parsed = DirectoryExclusionMatcher.parseRulesText(rulesField.getText());
                currentPlan[0] = replanner.replan(localDir, parsed);
                previewErrorLbl.setVisible(false);
                previewErrorLbl.setManaged(false);
                renderPlan.run();
            } catch (Exception ex) {
                previewErrorLbl.setText("重新扫描失败：" + ex.getMessage());
                previewErrorLbl.setVisible(true);
                previewErrorLbl.setManaged(true);
            }
        });

        content.getChildren().addAll(
                infoGrid, rulesHint, rulesRow, previewErrorLbl, filesHeader, previewArea, safetyNote);
        dialog.getDialogPane().setContent(content);
        renderPlan.run();

        dialog.setResultConverter(btn -> btn == startBtn ? currentPlan[0] : null);
        return dialog.showAndWait();
    }

    private static Label boldLabel(String text) {
        Label l = new Label(text);
        l.setStyle("-fx-font-weight: bold;");
        l.setMinWidth(92);
        return l;
    }

    private static String formatReadableSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format("%.2f MB", bytes / (1024.0 * 1024));
        return String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }

    public enum RecoveryChoice {
        RESTORE_BACKUP,
        CONTINUE_PUBLISH,
        CONFIRM_COMPLETE_KEEP_TEMP,
        CONFIRM_COMPLETE_CLEAN_TEMP
    }

    public record CrossServerTarget(String remoteDirectory, String fileName) {}

    /**
     * R2-REQ-001: Interactive publish recovery dialog presenting live remote target/backup/temp state
     * and explicit user-approved recovery actions. Never AI-triggered.
     */
    public static Optional<RecoveryChoice> showPublishRecoveryDialog(Window owner, PublishRecoveryInspection inspection) {
        if (inspection == null || inspection.job() == null) return Optional.empty();
        UploadJobRecord job = inspection.job();
        Dialog<RecoveryChoice> dialog = new Dialog<>();
        if (owner != null) dialog.initOwner(owner);
        applyTheme(dialog.getDialogPane());
        dialog.setTitle("覆盖发布中断恢复向导");
        dialog.setHeaderText("核查并恢复未完成的覆盖发布：" + job.finalName());

        ButtonType restoreBtn = new ButtonType("从备份恢复旧文件"
                + (inspection.scenario() == PublishRecoveryInspection.Scenario.TARGET_MISSING_AND_BACKUP_EXISTS ? "（推荐）" : ""),
                ButtonBar.ButtonData.OK_DONE);
        ButtonType continueBtn = new ButtonType("继续发布新文件（需再次校验）", ButtonBar.ButtonData.LEFT);
        ButtonType confirmCleanBtn = new ButtonType("确认正式文件无误并清理临时文件", ButtonBar.ButtonData.YES);
        ButtonType confirmKeepBtn = new ButtonType("确认正式文件无误并结束恢复", ButtonBar.ButtonData.YES);
        ButtonType closeBtn = new ButtonType("暂不操作", ButtonBar.ButtonData.CANCEL_CLOSE);

        switch (inspection.scenario()) {
            case TARGET_MISSING_AND_BACKUP_EXISTS -> {
                if (inspection.tempExists()) {
                    dialog.getDialogPane().getButtonTypes().setAll(restoreBtn, continueBtn, closeBtn);
                } else {
                    dialog.getDialogPane().getButtonTypes().setAll(restoreBtn, closeBtn);
                }
            }
            case TARGET_EXISTS_AND_BACKUP_EXISTS ->
                    dialog.getDialogPane().getButtonTypes().setAll(confirmKeepBtn, restoreBtn, closeBtn);
            case TARGET_EXISTS_BACKUP_MISSING_TEMP_EXISTS ->
                    dialog.getDialogPane().getButtonTypes().setAll(confirmCleanBtn, confirmKeepBtn, closeBtn);
            case ALREADY_CLEAN ->
                    dialog.getDialogPane().getButtonTypes().setAll(confirmKeepBtn, closeBtn);
            case TARGET_MISSING_AND_BACKUP_MISSING ->
                    dialog.getDialogPane().getButtonTypes().setAll(closeBtn);
        }

        VBox content = new VBox(8);
        content.setPadding(new Insets(10));
        content.setPrefWidth(560);

        GridPane grid = new GridPane();
        grid.setHgap(10);
        grid.setVgap(6);
        grid.addRow(0, boldLabel("目标服务器："), new Label(job.serverNameSnapshot()));
        grid.addRow(1, boldLabel("正式路径："), wrapLabel(job.targetFullPath() + "（"
                + (inspection.targetExists() ? "存在，" + formatReadableSize(inspection.targetSize()) : "不存在") + "）"));
        grid.addRow(2, boldLabel("旧文件备份："), wrapLabel(
                (job.backupRemotePath() == null ? "无" : job.backupRemotePath()) + "（"
                        + (inspection.backupExists() ? "存在，" + formatReadableSize(inspection.backupSize()) : "不存在") + "）"));
        grid.addRow(3, boldLabel("临时文件："), wrapLabel(
                (job.tempRemotePath() == null ? "无" : job.tempRemotePath()) + "（"
                        + (inspection.tempExists() ? "存在，" + formatReadableSize(inspection.tempSize()) : "不存在") + "）"));
        grid.addRow(4, boldLabel("发布阶段："), new Label(job.publishPhase().getDisplayName()));

        Label diagLbl = wrapLabel("实测诊断：" + inspection.diagnosticSummary());
        Label recLbl = wrapLabel("建议操作：" + inspection.recommendedAction());
        recLbl.getStyleClass().add("warning-strong-text");

        content.getChildren().addAll(grid, diagLbl, recLbl);
        dialog.getDialogPane().setContent(content);

        dialog.setResultConverter(btn -> {
            if (btn == restoreBtn) return RecoveryChoice.RESTORE_BACKUP;
            if (btn == continueBtn) return RecoveryChoice.CONTINUE_PUBLISH;
            if (btn == confirmCleanBtn) return RecoveryChoice.CONFIRM_COMPLETE_CLEAN_TEMP;
            if (btn == confirmKeepBtn) return RecoveryChoice.CONFIRM_COMPLETE_KEEP_TEMP;
            return null;
        });
        return dialog.showAndWait();
    }

    /**
     * R2-REQ-002: Explicit cross-server upload confirmation showing source server, current target server,
     * local file, and full target remote path.
     */
    public static Optional<CrossServerTarget> showCrossServerUploadConfirmDialog(Window owner,
                                                                                 UploadJobRecord sourceRecord,
                                                                                 String currentServerName,
                                                                                 String defaultRemoteDir) {
        Dialog<CrossServerTarget> dialog = new Dialog<>();
        if (owner != null) dialog.initOwner(owner);
        applyTheme(dialog.getDialogPane());
        dialog.setTitle("确认上传到当前服务器");
        dialog.setHeaderText("跨服务器上传确认（不会改写原历史记录的服务器信息）");

        ButtonType confirmBtn = new ButtonType("确认上传到当前服务器", ButtonBar.ButtonData.OK_DONE);
        ButtonType cancelBtn = new ButtonType("取消", ButtonBar.ButtonData.CANCEL_CLOSE);
        dialog.getDialogPane().getButtonTypes().setAll(confirmBtn, cancelBtn);

        VBox content = new VBox(10);
        content.setPadding(new Insets(10));
        content.setPrefWidth(540);

        String srcSrv = (sourceRecord.serverNameSnapshot() == null || sourceRecord.serverNameSnapshot().isBlank())
                ? "未知服务器" : sourceRecord.serverNameSnapshot();
        String initDir = (defaultRemoteDir == null || defaultRemoteDir.isBlank())
                ? sourceRecord.remoteDirectory() : defaultRemoteDir;

        TextField remoteDirField = new TextField(initDir == null ? "/" : initDir);
        TextField fileNameField = new TextField(sourceRecord.finalName() == null ? "" : sourceRecord.finalName());
        Label previewFullPath = wrapLabel("");
        previewFullPath.setStyle("-fx-font-weight: bold;");

        Runnable refreshPreview = () -> {
            String d = remoteDirField.getText() == null ? "/" : remoteDirField.getText().trim();
            String f = fileNameField.getText() == null ? "" : fileNameField.getText().trim();
            String full = (d.isEmpty() || "/".equals(d)) ? "/" + f : (d.endsWith("/") ? d + f : d + "/" + f);
            previewFullPath.setText(currentServerName + " : " + full);
            Node ok = dialog.getDialogPane().lookupButton(confirmBtn);
            if (ok != null) {
                ok.setDisable(d.isEmpty() || f.isEmpty() || f.contains("/") || f.contains("\\"));
            }
        };
        remoteDirField.textProperty().addListener((o, ov, nv) -> refreshPreview.run());
        fileNameField.textProperty().addListener((o, ov, nv) -> refreshPreview.run());

        GridPane grid = new GridPane();
        grid.setHgap(10);
        grid.setVgap(8);
        grid.addRow(0, boldLabel("来源历史服务器："), wrapLabel(srcSrv));
        grid.addRow(1, boldLabel("当前目标服务器："), wrapLabel(currentServerName));
        grid.addRow(2, boldLabel("本地源文件："), wrapLabel(sourceRecord.localPath()));
        grid.addRow(3, boldLabel("目标远程目录："), remoteDirField);
        grid.addRow(4, boldLabel("目标文件名："), fileNameField);
        grid.addRow(5, boldLabel("最终上传目标："), previewFullPath);
        GridPane.setHgrow(remoteDirField, Priority.ALWAYS);
        GridPane.setHgrow(fileNameField, Priority.ALWAYS);

        Label warn = wrapLabel("说明：此操作将在目标服务器上按常规安全上传流程执行，并重新进行同名文件冲突检查（不会与续传合并，也不会修改原历史记录）。");
        warn.getStyleClass().add("muted-text");

        content.getChildren().addAll(grid, warn);
        dialog.getDialogPane().setContent(content);
        refreshPreview.run();

        dialog.setResultConverter(btn -> btn == confirmBtn
                ? new CrossServerTarget(remoteDirField.getText().trim(), fileNameField.getText().trim())
                : null);
        return dialog.showAndWait();
    }

    /**
     * R2-REQ-003: Mandatory risk confirmation dialog for degraded size-only resume.
     */
    public static boolean confirmSizeOnlyResumeRisk(Window owner, UploadJobRecord record) {
        Alert alert = new Alert(Alert.AlertType.WARNING);
        if (owner != null) alert.initOwner(owner);
        applyTheme(alert.getDialogPane());
        alert.setTitle("高风险确认：仅按大小续传");
        alert.setHeaderText("当前未启用或服务端不支持 SHA-256 内容校验");
        alert.setContentText(
                "目标文件：" + record.targetFullPath() + "\n"
                        + "临时文件：" + record.tempRemotePath() + "\n\n"
                        + "风险警告：当前只能确认总大小，无法确认续传后的文件内容。如果远端片段损坏，错误文件可能被发布。\n\n"
                        + "建议先在“设置”页开启 SHA-256 完整性校验后再使用“安全续传”。确定仍要仅按大小续传吗？");
        ButtonType proceedBtn = new ButtonType("我已知晓风险，仅按大小续传", ButtonBar.ButtonData.OK_DONE);
        ButtonType cancelBtn = new ButtonType("取消", ButtonBar.ButtonData.CANCEL_CLOSE);
        alert.getButtonTypes().setAll(proceedBtn, cancelBtn);
        return alert.showAndWait().orElse(cancelBtn) == proceedBtn;
    }

    private static Label wrapLabel(String text) {
        Label l = new Label(text);
        l.setWrapText(true);
        return l;
    }
}
