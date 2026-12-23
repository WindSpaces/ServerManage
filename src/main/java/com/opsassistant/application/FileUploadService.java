package com.opsassistant.application;

import com.opsassistant.domain.server.ServerProfile;
import com.opsassistant.domain.transfer.ConflictAction;
import com.opsassistant.domain.transfer.ConflictDecision;
import com.opsassistant.domain.transfer.DirectoryUploadPlan;
import com.opsassistant.domain.transfer.OriginalFileSafety;
import com.opsassistant.domain.transfer.SafeUploadOptions;
import com.opsassistant.domain.transfer.SafeUploadResult;
import com.opsassistant.domain.transfer.UploadJobRecord;
import com.opsassistant.domain.transfer.UploadStatus;
import com.opsassistant.domain.transfer.UploadTask;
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

    // ---------- P2-3: History, Re-Upload, Orphan Temp Cleanup & Controlled Resume ----------

    public List<UploadJobRecord> listUploadHistory(int limit) {
        if (uploadJobRepository == null) return List.of();
        return uploadJobRepository.findRecent(limit);
    }

    public List<UploadJobRecord> listUnresolvedInterruptedTempJobs() {
        if (uploadJobRepository == null) return List.of();
        return uploadJobRepository.findUnresolvedInterruptedTempJobs();
    }

    public int purgeExpiredHistory() {
        if (uploadJobRepository == null) return 0;
        Instant cutoff = Instant.now().minus(Duration.ofDays(getUploadHistoryRetentionDays()));
        int deleted = uploadJobRepository.deleteOlderThan(cutoff);
        if (deleted > 0) {
            notifyHistoryListeners();
        }
        return deleted;
    }

    public void cleanupInterruptedTempJob(UploadJobRecord record) {
        if (record == null || record.tempRemotePath() == null || record.tempRemotePath().isBlank()) {
            return;
        }
        if (!connectionService.isConnected()) {
            throw new SftpException(SftpException.ErrorKind.NOT_CONNECTED,
                    "请先连接到对应服务器后再清理遗留临时文件。", "Not connected");
        }
        ServerProfile active = connectionService.getActiveServer();
        if (record.serverId() != null && active != null && !record.serverId().equals(active.getId())) {
            throw new SftpException(SftpException.ErrorKind.REMOTE_PATH_ERROR,
                    "当前连接的服务器 [" + active.getName() + "] 与历史记录服务器 [" + record.serverNameSnapshot()
                            + "] 不一致，请先切换连接后再清理。",
                    "Server mismatch on temp cleanup");
        }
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
     * Re-uploads from a history record. Always requires an active connection and re-runs full conflict checks.
     */
    public UploadTask reuploadFromHistory(UploadJobRecord record) {
        if (record == null) {
            throw new IllegalArgumentException("历史记录不能为空。");
        }
        if (!connectionService.isConnected()) {
            throw new SftpException(SftpException.ErrorKind.NOT_CONNECTED,
                    "从历史再次上传前，请先连接目标服务器。", "Not connected");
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
     * Controlled resume from an interrupted history job's own .part temporary file.
     * Verifies server ID, remote path, local size, and local mtime; falls back to fresh upload if source changed.
     */
    public UploadTask resumeFromHistory(UploadJobRecord record) {
        if (record == null) {
            throw new IllegalArgumentException("历史记录不能为空。");
        }
        if (!connectionService.isConnected()) {
            throw new SftpException(SftpException.ErrorKind.NOT_CONNECTED,
                    "续传前请先连接目标服务器。", "Not connected");
        }
        ServerProfile active = connectionService.getActiveServer();
        if (record.serverId() != null && active != null && !record.serverId().equals(active.getId())) {
            throw new SftpException(SftpException.ErrorKind.REMOTE_PATH_ERROR,
                    "当前连接服务器与中断任务所属服务器不一致，禁止跨服务器续传。", "Server mismatch");
        }
        Path localFile = Path.of(record.localPath());
        if (!Files.exists(localFile) || !Files.isRegularFile(localFile)) {
            throw new SftpException(SftpException.ErrorKind.LOCAL_FILE_ERROR,
                    "本地源文件不存在，无法续传：" + record.localPath(), "Missing local file");
        }

        UploadTask task = createTaskWithMetadata(localFile, record.remoteDirectory(), null, record.finalName());
        boolean canResumeTemp = false;
        String candidateTemp = record.tempRemotePath();
        if (candidateTemp != null && RemoteTempBackupNaming.isUploadTempFileName(candidateTemp)) {
            try {
                long currSize = Files.size(localFile);
                long currMtime = Files.getLastModifiedTime(localFile).toMillis();
                if (currSize == record.totalBytes() && currMtime == record.localLastModifiedMs()) {
                    canResumeTemp = true;
                } else {
                    // Source file changed -> must clean old temp (best effort) and upload from scratch
                    try {
                        SftpGateway gw = connectionService.getActiveGateway();
                        if (gw.exists(candidateTemp)) {
                            gw.deleteManagedTempFile(candidateTemp);
                        }
                    } catch (Exception ignored) {}
                    if (uploadJobRepository != null) {
                        uploadJobRepository.clearTempRemotePath(record.id(), "源文件已变更，已放弃旧临时文件并重新上传");
                    }
                    task.setResultSummary("检测到源文件已变化，已自动从头上传");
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
        return gateway.cleanupExpiredBackups(remoteDir, getBackupRetentionDays(), now);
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

            SafeUploadOptions options = new SafeUploadOptions(
                    overwriteApproved,
                    retainBackup,
                    getBackupRetentionDays(),
                    isVerifySha256Enabled(),
                    isAllowReadOnlyHashCommand(),
                    task.getResumeCandidateTempPath(),
                    tempPath -> {
                        task.setTempRemotePath(tempPath);
                        persistTaskRecord(task);
                    },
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
            if (e.getKind() == SftpException.ErrorKind.VERIFICATION_FAILED
                    || e.getKind() == SftpException.ErrorKind.CONFLICT) {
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
