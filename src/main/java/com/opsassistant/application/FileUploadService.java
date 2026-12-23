package com.opsassistant.application;

import com.opsassistant.domain.server.ServerProfile;
import com.opsassistant.domain.transfer.ConflictAction;
import com.opsassistant.domain.transfer.ConflictDecision;
import com.opsassistant.domain.transfer.DirectoryUploadPlan;
import com.opsassistant.domain.transfer.HistoryPurgeResult;
import com.opsassistant.domain.transfer.OriginalFileSafety;
import com.opsassistant.domain.transfer.PublishPhase;
import com.opsassistant.domain.transfer.PublishPlanCheckpoint;
import com.opsassistant.domain.transfer.PublishRecoveryInspection;
import com.opsassistant.domain.transfer.ResumeMode;
import com.opsassistant.domain.transfer.SafeUploadOptions;
import com.opsassistant.domain.transfer.SafeUploadResult;
import com.opsassistant.domain.transfer.UploadJobRecord;
import com.opsassistant.domain.transfer.UploadStatus;
import com.opsassistant.domain.transfer.UploadTask;
import com.opsassistant.domain.transfer.UploadVerificationMethod;
import com.opsassistant.infrastructure.persistence.AppSettingRepository;
import com.opsassistant.infrastructure.persistence.UploadJobRepository;
import com.opsassistant.infrastructure.sftp.DirectoryExclusionMatcher;
import com.opsassistant.infrastructure.sftp.DirectoryUploadPlanner;
import com.opsassistant.infrastructure.sftp.RemoteTempBackupNaming;
import com.opsassistant.infrastructure.sftp.SftpException;
import com.opsassistant.infrastructure.sftp.SftpGateway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Consumer;

public class FileUploadService {
    private static final Logger log = LoggerFactory.getLogger(FileUploadService.class);
    public static final int DEFAULT_HISTORY_RETENTION_DAYS = 30;

    public record DirectoryBatchHandle(String batchId, DirectoryUploadPlan plan, List<UploadTask> tasks) {}

    private static final class DirectoryBatchState {
        final String batchId;
        final DirectoryUploadPlan plan;
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AtomicBoolean dirsPrepared = new AtomicBoolean(false);
        final List<String> createdRemoteDirs = Collections.synchronizedList(new ArrayList<>());
        final Set<String> failedDirBranches = ConcurrentHashMap.newKeySet();

        DirectoryBatchState(String batchId, DirectoryUploadPlan plan) {
            this.batchId = batchId;
            this.plan = plan;
        }

        String findFailedAncestor(String remoteDir) {
            for (String failed : failedDirBranches) {
                if (remoteDir.equals(failed) || remoteDir.startsWith(failed + "/")) {
                    return failed;
                }
            }
            return null;
        }
    }

    private final ServerConnectionService connectionService;
    private final AppSettingRepository settingRepository;
    private final UploadJobRepository uploadJobRepository;
    private final List<UploadTask> tasks = new CopyOnWriteArrayList<>();
    private final List<Consumer<UploadTask>> taskListeners = new CopyOnWriteArrayList<>();
    private final List<Runnable> historyListeners = new CopyOnWriteArrayList<>();
    private final Map<String, DirectoryBatchState> activeBatches = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "sftp-upload-worker");
        t.setDaemon(true);
        return t;
    });

    private volatile UploadTask currentRunningTask;
    private volatile Future<?> currentFuture;
    private volatile BiFunction<UploadTask, String, ConflictDecision> conflictResolver;
    private volatile Consumer<PublishPlanCheckpoint> prePublishPersistHook;

    /**
     * Test/diagnostic hook invoked immediately before persisting a publish plan checkpoint.
     */
    public void setPrePublishPersistHook(Consumer<PublishPlanCheckpoint> hook) {
        this.prePublishPersistHook = hook;
    }

    public FileUploadService(ServerConnectionService connectionService) {
        this(connectionService, null, null);
    }

    public FileUploadService(ServerConnectionService connectionService, AppSettingRepository settingRepository) {
        this(connectionService, settingRepository, null);
    }

    public FileUploadService(ServerConnectionService connectionService,
                             AppSettingRepository settingRepository,
                             UploadJobRepository uploadJobRepository) {
        this.connectionService = connectionService;
        this.settingRepository = settingRepository;
        this.uploadJobRepository = uploadJobRepository;
        if (uploadJobRepository != null) {
            int marked = uploadJobRepository.markUnfinishedAsInterruptedOnStartup();
            if (marked > 0) {
                log.info("Marked {} unfinished upload job(s) from previous session as INTERRUPTED", marked);
            }
            purgeExpiredHistory();
        }
    }

    // ---------- Settings (Backup retention, SHA-256 verification, History retention, Directory excludes) ----------

    public int getBackupRetentionDays() {
        if (settingRepository == null) {
            return RemoteTempBackupNaming.DEFAULT_BACKUP_RETENTION_DAYS;
        }
        int saved = settingRepository.getInt(
                AppSettingRepository.KEY_BACKUP_RETENTION_DAYS,
                RemoteTempBackupNaming.DEFAULT_BACKUP_RETENTION_DAYS);
        return RemoteTempBackupNaming.clampRetentionDays(saved);
    }

    public void setBackupRetentionDays(int days) {
        if (settingRepository == null) return;
        settingRepository.set(
                AppSettingRepository.KEY_BACKUP_RETENTION_DAYS,
                String.valueOf(RemoteTempBackupNaming.clampRetentionDays(days)));
    }

    public boolean isVerifySha256Enabled() {
        if (settingRepository == null) return false;
        return settingRepository.get(AppSettingRepository.KEY_UPLOAD_VERIFY_SHA256)
                .map(Boolean::parseBoolean)
                .orElse(false);
    }

    public void setVerifySha256Enabled(boolean enabled) {
        if (settingRepository == null) return;
        settingRepository.set(AppSettingRepository.KEY_UPLOAD_VERIFY_SHA256, String.valueOf(enabled));
    }

    public boolean isAllowReadOnlyHashCommand() {
        if (settingRepository == null) return false;
        return settingRepository.get(AppSettingRepository.KEY_UPLOAD_ALLOW_READONLY_HASH_CMD)
                .map(Boolean::parseBoolean)
                .orElse(false);
    }

    public void setAllowReadOnlyHashCommand(boolean enabled) {
        if (settingRepository == null) return;
        settingRepository.set(AppSettingRepository.KEY_UPLOAD_ALLOW_READONLY_HASH_CMD, String.valueOf(enabled));
    }

    public int getUploadHistoryRetentionDays() {
        if (settingRepository == null) return DEFAULT_HISTORY_RETENTION_DAYS;
        int days = settingRepository.getInt(AppSettingRepository.KEY_UPLOAD_HISTORY_RETENTION_DAYS, DEFAULT_HISTORY_RETENTION_DAYS);
        return Math.max(1, Math.min(365, days));
    }

    public void setUploadHistoryRetentionDays(int days) {
        if (settingRepository == null) return;
        int clamped = Math.max(1, Math.min(365, days));
        settingRepository.set(AppSettingRepository.KEY_UPLOAD_HISTORY_RETENTION_DAYS, String.valueOf(clamped));
    }

    public List<String> getDefaultDirectoryExclusions() {
        if (settingRepository == null) {
            return DirectoryExclusionMatcher.DEFAULT_RULES;
        }
        return settingRepository.get(AppSettingRepository.KEY_DIR_UPLOAD_EXCLUDES)
                .map(DirectoryExclusionMatcher::parseRulesText)
                .orElse(DirectoryExclusionMatcher.DEFAULT_RULES);
    }

    public void setDefaultDirectoryExclusions(List<String> rules) {
        if (settingRepository == null) return;
        settingRepository.set(AppSettingRepository.KEY_DIR_UPLOAD_EXCLUDES,
                DirectoryExclusionMatcher.formatRulesText(rules));
    }

    public void setConflictResolver(BiFunction<UploadTask, String, ConflictDecision> conflictResolver) {
        this.conflictResolver = conflictResolver;
    }

    public void addTaskListener(Consumer<UploadTask> listener) {
        taskListeners.add(listener);
    }

    public void addHistoryListener(Runnable listener) {
        historyListeners.add(listener);
    }

    public List<UploadTask> getTasks() {
        return Collections.unmodifiableList(tasks);
    }

    // ---------- Single & Multi-File Enqueue ----------

    public List<UploadTask> enqueueFiles(List<Path> localFiles, String remoteDirectory) {
        List<UploadTask> created = new ArrayList<>();
        for (Path file : localFiles) {
            if (file == null || Files.isDirectory(file) || Files.isSymbolicLink(file)) {
                continue;
            }
            UploadTask task = createTaskWithMetadata(file, remoteDirectory, null, null);
            tasks.add(task);
            created.add(task);
            persistTaskRecord(task);
            notifyListeners(task);
            submitTask(task);
        }
        return created;
    }

    // ---------- P2-1: Safe Recursive Directory Upload ----------

    public DirectoryUploadPlan planDirectoryUpload(Path localDir, String remoteBaseDir, List<String> customExclusions)
            throws IOException {
        List<String> effectiveRules = customExclusions != null ? customExclusions : getDefaultDirectoryExclusions();
        return DirectoryUploadPlanner.plan(localDir, remoteBaseDir, effectiveRules);
    }

    public DirectoryBatchHandle enqueueDirectoryUpload(DirectoryUploadPlan plan) {
        if (plan == null) {
            throw new IllegalArgumentException("目录上传计划不能为空。");
        }
        String batchId = UUID.randomUUID().toString();
        DirectoryBatchState batchState = new DirectoryBatchState(batchId, plan);
        activeBatches.put(batchId, batchState);

        List<UploadTask> created = new ArrayList<>();
        for (DirectoryUploadPlan.PlannedFile pf : plan.files()) {
            UploadTask task = createTaskWithMetadata(pf.localFile(), pf.remoteDirectory(), batchId, pf.fileName());
            tasks.add(task);
            created.add(task);
            persistTaskRecord(task);
            notifyListeners(task);
        }

        // Submit batch execution sequentially on single-threaded upload worker
        currentFuture = executor.submit(() -> executeDirectoryBatch(batchState, created));
        return new DirectoryBatchHandle(batchId, plan, created);
    }

    private void executeDirectoryBatch(DirectoryBatchState batch, List<UploadTask> batchTasks) {
        try {
            if (!connectionService.isConnected()) {
                for (UploadTask t : batchTasks) {
                    failTask(t, "未连接到 SFTP 服务器，目录上传批次已中止", OriginalFileSafety.UNTOUCHED);
                }
                return;
            }
            SftpGateway gateway = connectionService.getActiveGateway();
            // 1. Create required remote directories top-down; track ONLY newly created dirs for safe rollback
            if (batch.dirsPrepared.compareAndSet(false, true)) {
                for (String remoteDir : batch.plan.remoteDirectoriesToCreate()) {
                    if (batch.cancelled.get() || Thread.currentThread().isInterrupted()) {
                        break;
                    }
                    String failedAncestor = batch.findFailedAncestor(remoteDir);
                    if (failedAncestor != null) {
                        batch.failedDirBranches.add(remoteDir);
                        continue;
                    }
                    try {
                        if (!gateway.exists(remoteDir)) {
                            gateway.createDirectory(remoteDir);
                            batch.createdRemoteDirs.add(remoteDir);
                        }
                    } catch (Exception e) {
                        batch.failedDirBranches.add(remoteDir);
                        log.warn("Directory batch {} failed to create {}: {}", batch.batchId, remoteDir, e.getMessage());
                    }
                }
            }

            // 2. Upload each file through the exact P0 safe replacement & verification pipeline
            List<UploadTask> cancelledInLoop = new ArrayList<>();
            for (UploadTask task : batchTasks) {
                if (batch.cancelled.get() || task.isCancelRequested()) {
                    if (task.getStatus().isActive()) {
                        task.setStatus(UploadStatus.CANCELLED);
                        task.setFinishedAt(Instant.now());
                        task.setOriginalFileSafety(OriginalFileSafety.UNTOUCHED);
                        task.setErrorSummary("目录上传批次已取消（原文件保持完整）");
                        cancelledInLoop.add(task);
                    }
                    continue;
                }
                String failedAncestor = batch.findFailedAncestor(task.getRemoteDirectory());
                if (failedAncestor != null) {
                    failTask(task, "目标分支目录创建失败（受影响目录：" + failedAncestor + "），已中止上传此文件",
                            OriginalFileSafety.UNTOUCHED);
                    continue;
                }
                executeTask(task);
            }

            // 3. If the entire batch was cancelled, remove ONLY newly created empty directories deepest-first
            // BEFORE notifying the remaining cancelled tasks so observers see a clean remote directory state.
            if (batch.cancelled.get()) {
                cleanupNewlyCreatedEmptyDirs(batch);
            }
            for (UploadTask cancelledTask : cancelledInLoop) {
                persistTaskRecord(cancelledTask);
                notifyListeners(cancelledTask);
            }
        } finally {
            activeBatches.remove(batch.batchId);
        }
    }

    public void cancelBatch(String batchId) {
        if (batchId == null) return;
        DirectoryBatchState batch = activeBatches.get(batchId);
        if (batch != null) {
            batch.cancelled.set(true);
        }
        for (UploadTask t : tasks) {
            if (batchId.equals(t.getBatchId()) && t.getStatus().isActive()) {
                t.requestCancel();
            }
        }
        cancelCurrent();
    }

    private void cleanupNewlyCreatedEmptyDirs(DirectoryBatchState batch) {
        if (!connectionService.isConnected() || batch.createdRemoteDirs.isEmpty()) {
            return;
        }
        boolean wasInterrupted = Thread.interrupted();
        try {
            SftpGateway gateway = connectionService.getActiveGateway();
            List<String> created = new ArrayList<>(batch.createdRemoteDirs);
            Collections.reverse(created); // Deepest children first
            for (String dir : created) {
                gateway.removeEmptyDirectory(dir);
            }
        } catch (Exception e) {
            log.debug("Cleanup of newly created empty dirs skipped: {}", e.getMessage());
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    // ---------- P2-3 & R2: History, Recovery, Server-Bound Re-Upload & Controlled Resume ----------

    public List<UploadJobRecord> listUploadHistory(int limit) {
        if (uploadJobRepository == null) return List.of();
        return uploadJobRepository.findRecent(limit);
    }

    public List<UploadJobRecord> listUnresolvedRecoveryJobs() {
        if (uploadJobRepository == null) return List.of();
        return uploadJobRepository.findUnresolvedRecoveryJobs();
    }

    public List<UploadJobRecord> listUnresolvedInterruptedTempJobs() {
        if (uploadJobRepository == null) return List.of();
        return uploadJobRepository.findUnresolvedInterruptedTempJobs();
    }

    public int purgeExpiredHistory() {
        return purgeExpiredHistoryWithReport().deletedCount();
    }

    public HistoryPurgeResult purgeExpiredHistoryWithReport() {
        if (uploadJobRepository == null) return new HistoryPurgeResult(0, 0);
        Instant cutoff = Instant.now().minus(Duration.ofDays(getUploadHistoryRetentionDays()));
        HistoryPurgeResult result = uploadJobRepository.deleteOlderThanWithReport(cutoff);
        if (result.deletedCount() > 0) {
            notifyHistoryListeners();
        }
        return result;
    }

    public UploadVerificationMethod probeServerSha256Capability() {
        if (!connectionService.isConnected()) {
            return UploadVerificationMethod.SIZE_ONLY;
        }
        return connectionService.getActiveGateway().probeSha256Capability(isAllowReadOnlyHashCommand());
    }

    public boolean isSafeResumeAvailable() {
        return connectionService.isConnected()
                && isVerifySha256Enabled()
                && probeServerSha256Capability() != UploadVerificationMethod.SIZE_ONLY;
    }

    /**
     * Inspects live remote state for an upload job whose publish phase was interrupted (R2-REQ-001).
     */
    public PublishRecoveryInspection inspectPublishRecovery(UploadJobRecord record) {
        if (record == null) {
            throw new IllegalArgumentException("历史记录不能为空。");
        }
        requireConnectedSameServer(record, "核查发布恢复状态");
        SftpGateway gw = connectionService.getActiveGateway();
        String targetPath = record.targetFullPath();
        String backupPath = record.backupRemotePath();
        String tempPath = record.tempRemotePath();

        long targetSize = targetPath != null && !targetPath.isBlank() ? gw.getRemoteFileSizeIfExists(targetPath) : -1L;
        long backupSize = backupPath != null && !backupPath.isBlank() ? gw.getRemoteFileSizeIfExists(backupPath) : -1L;
        long tempSize = tempPath != null && !tempPath.isBlank() ? gw.getRemoteFileSizeIfExists(tempPath) : -1L;

        boolean targetExists = targetSize >= 0;
        boolean backupExists = backupSize >= 0;
        boolean tempExists = tempSize >= 0;

        PublishRecoveryInspection.Scenario scenario;
        String diag;
        String recommended;
        if (targetExists && backupExists) {
            scenario = PublishRecoveryInspection.Scenario.TARGET_EXISTS_AND_BACKUP_EXISTS;
            diag = "远程正式文件存在（" + targetSize + " B），且旧文件备份存在（" + backupSize + " B）。";
            recommended = "可核对正式文件内容后“确认已完成”，或选择“从备份恢复旧文件”。";
        } else if (!targetExists && backupExists) {
            scenario = PublishRecoveryInspection.Scenario.TARGET_MISSING_AND_BACKUP_EXISTS;
            diag = "远程正式文件缺失，但完整旧文件备份仍存在（" + backupSize + " B）"
                    + (tempExists ? "，同时检测到上传临时文件（" + tempSize + " B）。" : "。");
            recommended = "默认建议立即“从备份恢复旧文件”；仅在确认需要时才选择“继续发布新文件”。";
        } else if (!targetExists && !backupExists) {
            scenario = PublishRecoveryInspection.Scenario.TARGET_MISSING_AND_BACKUP_MISSING;
            diag = "远程正式文件与旧文件备份均不存在（"
                    + (tempExists ? "仅检测到临时文件 " + tempPath + "，" + tempSize + " B" : "临时文件亦不存在")
                    + "）。程序无法猜测发布成功，请人工登录服务器核查。";
            recommended = "请人工登录服务器核查目录状态，勿盲目假定发布成功。";
        } else if (targetExists && !backupExists && tempExists) {
            scenario = PublishRecoveryInspection.Scenario.TARGET_EXISTS_BACKUP_MISSING_TEMP_EXISTS;
            diag = "远程正式文件存在（" + targetSize + " B），旧文件备份不存在，但仍存在未清理的临时文件（" + tempSize + " B）。";
            recommended = "存在状态冲突，程序不会自动删除任何可用文件；请在确认正式文件完好后手动清理临时文件。";
        } else {
            scenario = PublishRecoveryInspection.Scenario.ALREADY_CLEAN;
            diag = "远程正式文件已存在（" + targetSize + " B），且无残留备份或临时文件。";
            recommended = "可标记恢复已结束。";
        }
        return new PublishRecoveryInspection(
                record, scenario, targetExists, targetSize, backupExists, backupSize, tempExists, tempSize,
                diag, recommended);
    }

    /**
     * Restores the remote original file from the persisted managed backup path after explicit user confirmation.
     */
    public void recoverRestoreBackup(UploadJobRecord record, boolean overwriteExistingTarget) {
        if (record == null || record.backupRemotePath() == null || record.backupRemotePath().isBlank()) {
            throw new IllegalArgumentException("该记录不包含可恢复的备份路径。");
        }
        requireConnectedSameServer(record, "从备份恢复旧文件");
        SftpGateway gw = connectionService.getActiveGateway();
        gw.restoreFromManagedBackup(record.backupRemotePath(), record.targetFullPath(), overwriteExistingTarget);
        boolean tempCleaned = true;
        if (record.tempRemotePath() != null && !record.tempRemotePath().isBlank()
                && RemoteTempBackupNaming.isUploadTempFileName(record.tempRemotePath())) {
            try {
                if (gw.exists(record.tempRemotePath())) {
                    gw.deleteManagedTempFile(record.tempRemotePath());
                }
            } catch (Exception e) {
                tempCleaned = false;
                log.warn("Backup restored for {}, but temp cleanup failed: {}", record.targetFullPath(), e.getMessage());
            }
        }
        if (uploadJobRepository != null) {
            uploadJobRepository.markRecoveryResolved(
                    record.id(), "FAILED", PublishPhase.NONE,
                    "已人工从备份恢复旧文件：" + record.targetFullPath(),
                    tempCleaned, true);
            notifyHistoryListeners();
        }
    }

    /**
     * Continues publishing an interrupted overwrite from its verified .part temp file after explicit user confirmation.
     */
    public SafeUploadResult recoverContinuePublish(UploadJobRecord record) {
        if (record == null || record.tempRemotePath() == null || record.tempRemotePath().isBlank()) {
            throw new IllegalArgumentException("该记录缺少待发布的远程临时文件。");
        }
        requireConnectedSameServer(record, "继续发布新文件");
        SftpGateway gw = connectionService.getActiveGateway();
        SafeUploadResult result = gw.continuePublishFromVerifiedTemp(
                Path.of(record.localPath()),
                record.tempRemotePath(),
                record.targetFullPath(),
                record.backupRemotePath(),
                isVerifySha256Enabled(),
                isAllowReadOnlyHashCommand());
        if (uploadJobRepository != null) {
            uploadJobRepository.markRecoveryResolved(
                    record.id(), "COMPLETED", PublishPhase.COMPLETED,
                    "已人工确认并继续发布新文件（" + result.toUserSummary() + "）",
                    true, false);
            notifyHistoryListeners();
        }
        return result;
    }

    /**
     * Marks recovery complete after user verified the existing target file is valid. Never auto-deletes backup.
     */
    public void recoverConfirmTargetComplete(UploadJobRecord record, boolean cleanupTempIfExists) {
        if (record == null) {
            throw new IllegalArgumentException("历史记录不能为空。");
        }
        requireConnectedSameServer(record, "确认正式文件并结束恢复");
        SftpGateway gw = connectionService.getActiveGateway();
        if (!gw.exists(record.targetFullPath())) {
            throw new SftpException(SftpException.ErrorKind.REMOTE_PATH_ERROR,
                    "远程正式文件目前不存在，不能标记为已完成，请先从备份恢复旧文件：" + record.targetFullPath(),
                    "Target missing on confirm complete");
        }
        boolean clearedTemp = false;
        if (cleanupTempIfExists && record.tempRemotePath() != null && !record.tempRemotePath().isBlank()
                && RemoteTempBackupNaming.isUploadTempFileName(record.tempRemotePath())) {
            if (gw.exists(record.tempRemotePath())) {
                gw.deleteManagedTempFile(record.tempRemotePath());
            }
            clearedTemp = true;
        } else if (record.tempRemotePath() == null || record.tempRemotePath().isBlank()) {
            clearedTemp = true;
        }
        if (uploadJobRepository != null) {
            uploadJobRepository.markRecoveryResolved(
                    record.id(), "COMPLETED", PublishPhase.COMPLETED,
                    "已人工核对正式文件有效并结束恢复",
                    clearedTemp, false);
            notifyHistoryListeners();
        }
    }

    public void cleanupInterruptedTempJob(UploadJobRecord record) {
        if (record == null || record.tempRemotePath() == null || record.tempRemotePath().isBlank()) {
            return;
        }
        requireConnectedSameServer(record, "清理遗留临时文件");
        SftpGateway gw = connectionService.getActiveGateway();
        if (gw.exists(record.tempRemotePath())) {
            gw.deleteManagedTempFile(record.tempRemotePath());
        }
        if (uploadJobRepository != null) {
            uploadJobRepository.clearTempRemotePath(record.id(), "已人工确认并清理遗留临时文件");
            notifyHistoryListeners();
        }
    }

    /**
     * Re-uploads from a history record strictly to the SAME server (R2-REQ-002).
     * Rejects mismatched or missing server_id by default so files are never sent to the wrong server.
     */
    public UploadTask reuploadFromHistory(UploadJobRecord record) {
        if (record == null) {
            throw new IllegalArgumentException("历史记录不能为空。");
        }
        if (!connectionService.isConnected()) {
            throw new SftpException(SftpException.ErrorKind.NOT_CONNECTED,
                    "从历史再次上传前，请先连接目标服务器。", "Not connected");
        }
        ServerProfile active = connectionService.getActiveServer();
        String histSrvName = (record.serverNameSnapshot() == null || record.serverNameSnapshot().isBlank())
                ? "未知服务器" : record.serverNameSnapshot();
        String currSrvName = active == null ? "当前服务器" : active.getName();
        if (record.serverId() == null || record.serverId().isBlank()) {
            throw new SftpException(SftpException.ErrorKind.REMOTE_PATH_ERROR,
                    "此历史记录缺少原始服务器标识（" + histSrvName + "），无法可靠匹配当前服务器 " + currSrvName
                            + "。\n如需上传到当前服务器，请使用“上传到当前服务器”并再次确认目标路径。",
                    "Missing server_id in history record");
        }
        if (active == null || !record.serverId().equals(active.getId())) {
            throw new SftpException(SftpException.ErrorKind.REMOTE_PATH_ERROR,
                    "此记录来自服务器 " + histSrvName + "。\n当前连接服务器为 " + currSrvName
                            + "。\n如需跨服务器上传，请使用“上传到当前服务器”并再次确认目标路径。",
                    "Server mismatch on reuploadFromHistory");
        }
        Path localFile = Path.of(record.localPath());
        if (!Files.exists(localFile) || !Files.isRegularFile(localFile)) {
            throw new SftpException(SftpException.ErrorKind.LOCAL_FILE_ERROR,
                    "本地文件已不存在：" + record.localPath(), "Missing local file");
        }
        UploadTask task = createTaskWithMetadata(localFile, record.remoteDirectory(), null, record.finalName());
        tasks.add(task);
        persistTaskRecord(task);
        notifyListeners(task);
        submitTask(task);
        return task;
    }

    /**
     * Explicit cross-server upload of a history entry's local file to the currently connected server (R2-REQ-002).
     * Creates a new task bound to the current server, always re-runs full conflict checks,
     * and NEVER mutates the original history record's server metadata.
     */
    public UploadTask uploadHistoryFileToCurrentServer(UploadJobRecord record,
                                                       String targetRemoteDir,
                                                       String targetFileName) {
        if (record == null) {
            throw new IllegalArgumentException("历史记录不能为空。");
        }
        if (!connectionService.isConnected()) {
            throw new SftpException(SftpException.ErrorKind.NOT_CONNECTED,
                    "上传前请先连接目标服务器。", "Not connected");
        }
        Path localFile = Path.of(record.localPath());
        if (!Files.exists(localFile) || !Files.isRegularFile(localFile)) {
            throw new SftpException(SftpException.ErrorKind.LOCAL_FILE_ERROR,
                    "本地文件已不存在：" + record.localPath(), "Missing local file");
        }
        String effectiveDir = (targetRemoteDir == null || targetRemoteDir.isBlank())
                ? record.remoteDirectory() : targetRemoteDir.trim();
        String effectiveName = (targetFileName == null || targetFileName.isBlank())
                ? record.finalName() : targetFileName.trim();
        UploadTask task = createTaskWithMetadata(localFile, effectiveDir, null, effectiveName);
        tasks.add(task);
        persistTaskRecord(task);
        notifyListeners(task);
        submitTask(task);
        return task;
    }

    /**
     * Safe resume entry point (requires SHA-256 verification enabled and supported).
     */
    public UploadTask resumeFromHistory(UploadJobRecord record) {
        return resumeFromHistory(record, ResumeMode.SHA256_VERIFIED);
    }

    /**
     * Controlled resume from an interrupted history job's own .part temporary file with explicit ResumeMode (R2-REQ-003).
     * - SHA256_VERIFIED: requires SHA-256 enabled and enforced strictly before publish.
     * - SIZE_ONLY: explicit degraded resume after user acknowledged risk; never labeled safe resume.
     */
    public UploadTask resumeFromHistory(UploadJobRecord record, ResumeMode mode) {
        if (record == null) {
            throw new IllegalArgumentException("历史记录不能为空。");
        }
        if (mode == null) {
            throw new IllegalArgumentException("必须明确指定续传校验模式。");
        }
        requireConnectedSameServer(record, "断点续传");

        if (mode == ResumeMode.SHA256_VERIFIED && !isVerifySha256Enabled()) {
            throw new SftpException(SftpException.ErrorKind.VERIFICATION_FAILED,
                    "未启用 SHA-256 内容校验，安全续传已禁用。请先在“设置”开启 SHA-256 校验，或显式选择“仅按大小续传”。",
                    "SHA-256 verification is disabled");
        }

        Path localFile = Path.of(record.localPath());
        if (!Files.exists(localFile) || !Files.isRegularFile(localFile)) {
            throw new SftpException(SftpException.ErrorKind.LOCAL_FILE_ERROR,
                    "本地源文件不存在，无法续传：" + record.localPath(), "Missing local file");
        }

        UploadTask task = createTaskWithMetadata(localFile, record.remoteDirectory(), null, record.finalName());
        task.setResumeMode(mode);

        boolean canResumeTemp = false;
        String candidateTemp = record.tempRemotePath();
        String expectedParent = RemoteTempBackupNaming.parentRemoteDir(record.targetFullPath());
        if (candidateTemp != null
                && RemoteTempBackupNaming.isUploadTempFileName(candidateTemp)
                && expectedParent.equals(RemoteTempBackupNaming.parentRemoteDir(candidateTemp))) {
            try {
                long currSize = Files.size(localFile);
                long currMtime = Files.getLastModifiedTime(localFile).toMillis();
                SftpGateway gw = connectionService.getActiveGateway();
                long remotePartialSize = gw.getRemoteFileSizeIfExists(candidateTemp);
                if (currSize == record.totalBytes() && currMtime == record.localLastModifiedMs()
                        && remotePartialSize > 0 && remotePartialSize < currSize) {
                    canResumeTemp = true;
                } else {
                    // Source file changed or partial temp invalid -> clean stale temp and upload from scratch
                    try {
                        if (remotePartialSize >= 0) {
                            gw.deleteManagedTempFile(candidateTemp);
                        }
                    } catch (Exception ignored) {}
                    String changeReason = (currSize != record.totalBytes() || currMtime != record.localLastModifiedMs())
                            ? "源文件已变更，已放弃旧临时文件并从头重新上传"
                            : "远程临时文件不存在或大小异常，已从头重新上传";
                    if (uploadJobRepository != null) {
                        uploadJobRepository.clearTempRemotePath(record.id(), changeReason);
                        notifyHistoryListeners();
                    }
                    task.setResultSummary(changeReason);
                }
            } catch (IOException ignored) {}
        }
        if (canResumeTemp) {
            task.setResumeCandidateTempPath(candidateTemp);
            task.setResumedSourceJobId(record.id());
        }

        tasks.add(task);
        persistTaskRecord(task);
        notifyListeners(task);
        submitTask(task);
        return task;
    }

    private void requireConnectedSameServer(UploadJobRecord record, String actionName) {
        if (!connectionService.isConnected()) {
            throw new SftpException(SftpException.ErrorKind.NOT_CONNECTED,
                    "执行“" + actionName + "”前请先连接目标服务器。", "Not connected");
        }
        ServerProfile active = connectionService.getActiveServer();
        if (record.serverId() == null || record.serverId().isBlank()
                || active == null || !record.serverId().equals(active.getId())) {
            String histName = record.serverNameSnapshot() == null ? "未知服务器" : record.serverNameSnapshot();
            String currName = active == null ? "未连接" : active.getName();
            throw new SftpException(SftpException.ErrorKind.REMOTE_PATH_ERROR,
                    "当前连接服务器 [" + currName + "] 与历史任务所属服务器 [" + histName + "] 不一致，禁止执行“" + actionName + "”。",
                    "Server mismatch for " + actionName);
        }
    }

    // ---------- Queue Control ----------

    public void cancelCurrent() {
        UploadTask current = currentRunningTask;
        if (current != null) {
            current.requestCancel();
        }
        // Only interrupt if not inside the brief atomic/rollback publish phase
        Future<?> future = currentFuture;
        if (future != null && (current == null || current.getStatus() != UploadStatus.REPLACING)) {
            future.cancel(true);
        }
    }

    public void cancelAll() {
        for (DirectoryBatchState b : activeBatches.values()) {
            b.cancelled.set(true);
        }
        for (UploadTask task : tasks) {
            if (task.getStatus().isActive()) {
                task.requestCancel();
                if (task.getStatus() == UploadStatus.PENDING) {
                    task.setStatus(UploadStatus.CANCELLED);
                    task.setFinishedAt(Instant.now());
                    task.setOriginalFileSafety(OriginalFileSafety.UNTOUCHED);
                    task.setErrorSummary("用户取消（未开始传输，原文件未受影响）");
                    persistTaskRecord(task);
                    notifyListeners(task);
                }
            }
        }
        cancelCurrent();
    }

    public int retryFailed() {
        int count = 0;
        for (UploadTask task : tasks) {
            if (task.getStatus() == UploadStatus.FAILED) {
                task.resetForRetry();
                persistTaskRecord(task);
                notifyListeners(task);
                submitTask(task);
                count++;
            }
        }
        return count;
    }

    public void clearFinished() {
        tasks.removeIf(t -> t.getStatus() == UploadStatus.COMPLETED
                || t.getStatus() == UploadStatus.SKIPPED
                || t.getStatus() == UploadStatus.CANCELLED);
    }

    public boolean hasActiveTasks() {
        return tasks.stream().anyMatch(t -> t.getStatus().isActive());
    }

    public List<String> cleanupExpiredBackups(String remoteDir, Instant now) {
        SftpGateway gateway = connectionService.getActiveGateway();
        Set<String> protectedBackups = uploadJobRepository != null
                ? uploadJobRepository.findProtectedBackupPaths()
                : Set.of();
        return gateway.cleanupExpiredBackups(remoteDir, getBackupRetentionDays(), now, protectedBackups);
    }

    public void shutdown() {
        cancelAll();
        executor.shutdownNow();
    }

    // ---------- Internal Execution ----------

    private UploadTask createTaskWithMetadata(Path file, String remoteDir, String batchId, String targetFileNameOverride) {
        long size = 0L;
        long mtime = 0L;
        try {
            if (Files.exists(file)) {
                size = Files.size(file);
                mtime = Files.getLastModifiedTime(file).toMillis();
            }
        } catch (IOException ignored) {}

        UploadTask task = new UploadTask(file, remoteDir, size, batchId);
        if (targetFileNameOverride != null && !targetFileNameOverride.isBlank()) {
            task.setTargetFileName(targetFileNameOverride.trim());
        }
        task.setLocalLastModifiedMs(mtime);
        ServerProfile srv = connectionService.getActiveServer();
        if (srv != null) {
            task.setServerId(srv.getId());
            task.setServerNameSnapshot(srv.getName());
        }
        return task;
    }

    private void submitTask(UploadTask task) {
        currentFuture = executor.submit(() -> executeTask(task));
    }

    void executeTask(UploadTask task) {
        if (task.isCancelRequested()) {
            task.setStatus(UploadStatus.CANCELLED);
            task.setFinishedAt(Instant.now());
            task.setOriginalFileSafety(OriginalFileSafety.UNTOUCHED);
            task.setErrorSummary("用户取消（未开始传输）");
            persistTaskRecord(task);
            notifyListeners(task);
            return;
        }

        currentRunningTask = task;
        task.setStartedAt(Instant.now());
        boolean overwriteApproved = false;
        boolean retainBackup = true;
        boolean targetExistedBeforeUpload = false;
        String prefixNote = (task.getResultSummary() != null && !task.getResultSummary().isBlank())
                ? task.getResultSummary() + " · "
                : "";
        try {
            ServerProfile srv = connectionService.getActiveServer();
            if (srv != null) {
                task.setServerId(srv.getId());
                task.setServerNameSnapshot(srv.getName());
            }

            task.setStatus(UploadStatus.CHECKING);
            task.setErrorSummary("");
            task.setResultSummary("");
            persistTaskRecord(task);
            notifyListeners(task);

            Path localFile = task.getLocalFile();
            if (!Files.exists(localFile) || !Files.isReadable(localFile)) {
                failTask(task, "本地文件不存在或不可读：" + localFile.getFileName(), OriginalFileSafety.UNTOUCHED);
                return;
            }
            try {
                task.setTotalBytes(Files.size(localFile));
                task.setLocalLastModifiedMs(Files.getLastModifiedTime(localFile).toMillis());
            } catch (IOException e) {
                failTask(task, "无法读取本地文件大小：" + localFile.getFileName(), OriginalFileSafety.UNTOUCHED);
                return;
            }

            if (!connectionService.isConnected()) {
                failTask(task, "未连接到 SFTP 服务器，无法上传至 " + task.getTargetFullPath(), OriginalFileSafety.UNTOUCHED);
                return;
            }

            SftpGateway gateway = connectionService.getActiveGateway();
            if (!gateway.isDirectoryWritable(task.getRemoteDirectory())) {
                failTask(task, "远程目录不存在或无写权限：" + task.getRemoteDirectory(), OriginalFileSafety.UNTOUCHED);
                return;
            }

            // Conflict check loop (repeats if renamed target also exists — never creates temp file on SKIP/CANCEL)
            while (gateway.exists(task.getTargetFullPath())) {
                targetExistedBeforeUpload = true;
                task.setStatus(UploadStatus.CONFLICT_WAIT);
                persistTaskRecord(task);
                notifyListeners(task);

                ConflictDecision decision = resolveConflict(task);
                if (decision == null || decision.action() == ConflictAction.CANCEL) {
                    task.requestCancel();
                    task.setStatus(UploadStatus.CANCELLED);
                    task.setFinishedAt(Instant.now());
                    task.setOriginalFileSafety(OriginalFileSafety.UNTOUCHED);
                    task.setErrorSummary("同名冲突已取消，原文件保持完整");
                    persistTaskRecord(task);
                    notifyListeners(task);
                    return;
                }
                if (decision.action() == ConflictAction.SKIP) {
                    task.setStatus(UploadStatus.SKIPPED);
                    task.setFinishedAt(Instant.now());
                    task.setOriginalFileSafety(OriginalFileSafety.UNTOUCHED);
                    task.setErrorSummary("远程同名文件已跳过（未创建临时文件，原文件保持完整）");
                    persistTaskRecord(task);
                    notifyListeners(task);
                    return;
                }
                if (decision.action() == ConflictAction.OVERWRITE) {
                    overwriteApproved = true;
                    retainBackup = decision.retainBackup();
                    break;
                }
                if (decision.action() == ConflictAction.RENAME) {
                    String newName = decision.newFileName();
                    if (newName == null || newName.isBlank() || newName.contains("/") || newName.contains("\\")) {
                        failTask(task, "无效的重命名文件名（原文件保持完整）", OriginalFileSafety.UNTOUCHED);
                        return;
                    }
                    task.setTargetFileName(newName.trim());
                    targetExistedBeforeUpload = false;
                }
            }

            if (task.isCancelRequested()) {
                task.setStatus(UploadStatus.CANCELLED);
                task.setFinishedAt(Instant.now());
                task.setOriginalFileSafety(targetExistedBeforeUpload
                        ? OriginalFileSafety.UNTOUCHED : OriginalFileSafety.NOT_APPLICABLE);
                task.setErrorSummary(targetExistedBeforeUpload ? "用户取消，原文件保持完整" : "用户取消");
                persistTaskRecord(task);
                notifyListeners(task);
                return;
            }

            task.setStatus(UploadStatus.UPLOADING);
            task.setTransferredBytes(0L);
            persistTaskRecord(task);
            notifyListeners(task);

            boolean verifySha256ForTask;
            boolean requireSha256Strict;
            if (task.getResumeMode() == ResumeMode.SHA256_VERIFIED) {
                verifySha256ForTask = true;
                requireSha256Strict = true;
            } else if (task.getResumeMode() == ResumeMode.SIZE_ONLY) {
                verifySha256ForTask = false;
                requireSha256Strict = false;
            } else {
                verifySha256ForTask = isVerifySha256Enabled();
                requireSha256Strict = false;
            }

            SafeUploadOptions options = new SafeUploadOptions(
                    overwriteApproved,
                    retainBackup,
                    getBackupRetentionDays(),
                    verifySha256ForTask,
                    isAllowReadOnlyHashCommand(),
                    requireSha256Strict,
                    task.getResumeCandidateTempPath(),
                    tempPath -> {
                        task.setTempRemotePath(tempPath);
                        persistTaskRecord(task);
                    },
                    checkpoint -> persistPublishCheckpointStrict(task, checkpoint),
                    () -> {
                        task.setStatus(UploadStatus.VERIFYING);
                        task.setTransferredBytes(task.getTotalBytes());
                        persistTaskRecord(task);
                        notifyListeners(task);
                    },
                    () -> {
                        task.setStatus(UploadStatus.REPLACING);
                        persistTaskRecord(task);
                        notifyListeners(task);
                    }
            );

            final long[] lastNotifyTime = {0L};
            SafeUploadResult result = gateway.uploadFileSafely(
                    localFile,
                    task.getTargetFullPath(),
                    options,
                    task.getCancelFlag(),
                    bytes -> {
                        task.setTransferredBytes(bytes);
                        long now = System.currentTimeMillis();
                        if (now - lastNotifyTime[0] >= 80 || bytes >= task.getTotalBytes()) {
                            lastNotifyTime[0] = now;
                            notifyListeners(task);
                        }
                    });

            task.setTransferredBytes(result.verifiedBytes());
            task.setTempRemotePath(null); // Published cleanly — no leftover temp file
            task.setBackupRemotePath(result.backupRemotePath());
            task.setVerificationStatus(result.verificationStatus());
            task.setVerificationMethod(result.verificationMethod());
            task.setLocalSha256(result.localSha256());
            task.setRemoteSha256(result.remoteSha256());
            task.setOriginalFileSafety(result.originalFileSafety());
            task.setPublished(result.published());
            task.setResumedFromTemp(result.resumedFromTemp());
            task.setResultSummary(prefixNote + result.toUserSummary());
            task.setStatus(UploadStatus.COMPLETED);
            task.setFinishedAt(Instant.now());
            task.setErrorSummary("");
            persistTaskRecord(task);
            if (task.getResumedSourceJobId() != null && uploadJobRepository != null) {
                uploadJobRepository.clearTempRemotePath(task.getResumedSourceJobId(), "已由安全续传任务完成并发布");
                notifyHistoryListeners();
            }
            notifyListeners(task);
            log.info("Safely uploaded {} to {} ({})",
                    localFile.getFileName(), task.getTargetFullPath(), task.getResultSummary());
        } catch (CancellationException e) {
            task.setStatus(UploadStatus.CANCELLED);
            task.setFinishedAt(Instant.now());
            task.setTempRemotePath(null); // Cleaned during cancel
            if (task.getResumedSourceJobId() != null && uploadJobRepository != null) {
                uploadJobRepository.clearTempRemotePath(task.getResumedSourceJobId(), "续传取消时已清理临时文件");
                notifyHistoryListeners();
            }
            task.setOriginalFileSafety(targetExistedBeforeUpload
                    ? OriginalFileSafety.UNTOUCHED : OriginalFileSafety.NOT_APPLICABLE);
            String msg = (e.getMessage() != null && !e.getMessage().isBlank())
                    ? e.getMessage()
                    : (targetExistedBeforeUpload ? "上传已取消：已清理临时文件，原文件保持完整" : "上传已取消：已清理临时文件");
            task.setErrorSummary(msg);
            persistTaskRecord(task);
            notifyListeners(task);
        } catch (SftpException e) {
            if (!task.isRecoveryRequired()
                    && (e.getKind() == SftpException.ErrorKind.VERIFICATION_FAILED
                    || e.getKind() == SftpException.ErrorKind.CONFLICT
                    || e.getKind() == SftpException.ErrorKind.LOCAL_FILE_ERROR)) {
                task.setTempRemotePath(null); // Already removed before throwing
            }
            OriginalFileSafety safety = inferSafetyFromMessage(e.getUserMessage(), targetExistedBeforeUpload);
            failTask(task, task.getTargetFileName() + " → " + task.getTargetFullPath() + "：" + e.getUserMessage(), safety);
            if (e.getKind() == SftpException.ErrorKind.TRANSFER_INTERRUPTED) {
                connectionService.checkHealthAsync();
            }
        } catch (Exception e) {
            String safetyHint = targetExistedBeforeUpload ? "（原文件保持完整）" : "";
            failTask(task, task.getTargetFileName() + " → " + task.getTargetFullPath() + "：上传失败（" + e.getMessage() + "）" + safetyHint,
                    targetExistedBeforeUpload ? OriginalFileSafety.UNTOUCHED : OriginalFileSafety.NOT_APPLICABLE);
        } finally {
            currentRunningTask = null;
        }
    }

    private OriginalFileSafety inferSafetyFromMessage(String msg, boolean targetExisted) {
        if (!targetExisted) {
            return OriginalFileSafety.NOT_APPLICABLE;
        }
        if (msg != null && msg.contains("已自动从备份恢复")) {
            return OriginalFileSafety.RESTORED_FROM_BACKUP;
        }
        if (msg != null && msg.contains("自动恢复受阻")) {
            return OriginalFileSafety.VERIFY_BACKUP;
        }
        return OriginalFileSafety.UNTOUCHED;
    }

    private ConflictDecision resolveConflict(UploadTask task) {
        if (conflictResolver == null) {
            return ConflictDecision.skip();
        }
        return conflictResolver.apply(task, suggestRenamedFileName(task.getTargetFileName()));
    }

    public static String suggestRenamedFileName(String original) {
        int dot = original.lastIndexOf('.');
        if (dot > 0) {
            return original.substring(0, dot) + " (1)" + original.substring(dot);
        }
        return original + " (1)";
    }

    private void failTask(UploadTask task, String reason, OriginalFileSafety safety) {
        task.setOriginalFileSafety(safety);
        task.setStatus(UploadStatus.FAILED);
        task.setFinishedAt(Instant.now());
        task.setErrorSummary(reason);
        persistTaskRecord(task);
        notifyListeners(task);
        log.warn("Upload failed: {}", reason);
    }

    private void persistPublishCheckpointStrict(UploadTask task, PublishPlanCheckpoint checkpoint) {
        if (checkpoint == null) return;
        Consumer<PublishPlanCheckpoint> hook = this.prePublishPersistHook;
        if (hook != null) {
            hook.accept(checkpoint);
        }
        task.setPublishPhase(checkpoint.phase());
        task.setTargetExistedBeforePublish(checkpoint.targetExistedBeforePublish());
        task.setTempRemotePath(checkpoint.tempRemotePath());
        task.setBackupRemotePath(checkpoint.backupRemotePath());
        task.setRecoveryRequired(checkpoint.recoveryRequired());
        task.setRecoveryReason(checkpoint.recoveryReason());
        task.setRecoveryUpdatedAt(Instant.now());
        if (uploadJobRepository != null) {
            uploadJobRepository.save(task.toJobRecord());
            notifyHistoryListeners();
        }
    }

    private void persistTaskRecord(UploadTask task) {
        if (uploadJobRepository == null || task == null) return;
        try {
            uploadJobRepository.save(task.toJobRecord());
            notifyHistoryListeners();
        } catch (Exception e) {
            log.debug("Failed to persist upload job {}: {}", task.getId(), e.getMessage());
        }
    }

    private void notifyListeners(UploadTask task) {
        for (Consumer<UploadTask> listener : taskListeners) {
            listener.accept(task);
        }
    }

    private void notifyHistoryListeners() {
        for (Runnable listener : historyListeners) {
            try {
                listener.run();
            } catch (Exception ignored) {}
        }
    }
}
