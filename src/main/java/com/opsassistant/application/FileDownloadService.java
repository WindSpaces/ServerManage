package com.opsassistant.application;

import com.opsassistant.domain.transfer.DownloadStatus;
import com.opsassistant.domain.transfer.DownloadTask;
import com.opsassistant.domain.transfer.OriginalFileSafety;
import com.opsassistant.domain.transfer.SafeDownloadOptions;
import com.opsassistant.domain.transfer.SafeDownloadResult;
import com.opsassistant.infrastructure.sftp.SftpException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

/**
 * Manages safe SFTP file downloads (temp file -> size verify -> atomic/backup replace)
 * and tracks active downloads so app exit can guard against interrupted transfers cleanly.
 */
public class FileDownloadService {
    private static final Logger log = LoggerFactory.getLogger(FileDownloadService.class);

    private final ServerConnectionService connectionService;
    private final List<DownloadTask> activeTasks = new CopyOnWriteArrayList<>();
    private final List<Consumer<DownloadTask>> listeners = new CopyOnWriteArrayList<>();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "sftp-download-worker");
        t.setDaemon(true);
        return t;
    });

    private volatile DownloadTask currentTask;
    private volatile Future<?> currentFuture;

    public FileDownloadService(ServerConnectionService connectionService) {
        this.connectionService = connectionService;
    }

    public void addTaskListener(Consumer<DownloadTask> listener) {
        listeners.add(listener);
    }

    public DownloadTask startDownload(String remoteFullPath,
                                      long expectedBytes,
                                      Path localTarget,
                                      boolean overwriteExisting,
                                      boolean retainLocalBackup,
                                      Consumer<DownloadTask> perTaskListener) {
        DownloadTask task = new DownloadTask(remoteFullPath, localTarget, expectedBytes);
        activeTasks.add(task);
        notifyTask(task, perTaskListener);
        currentFuture = executor.submit(() -> executeDownload(task, overwriteExisting, retainLocalBackup, perTaskListener));
        return task;
    }

    public SafeDownloadResult downloadSynchronously(String remoteFullPath,
                                                    long expectedBytes,
                                                    Path localTarget,
                                                    boolean overwriteExisting,
                                                    boolean retainLocalBackup,
                                                    Consumer<DownloadTask> perTaskListener) {
        DownloadTask task = new DownloadTask(remoteFullPath, localTarget, expectedBytes);
        activeTasks.add(task);
        return executeDownload(task, overwriteExisting, retainLocalBackup, perTaskListener);
    }

    private SafeDownloadResult executeDownload(DownloadTask task,
                                               boolean overwriteExisting,
                                               boolean retainLocalBackup,
                                               Consumer<DownloadTask> perTaskListener) {
        currentTask = task;
        boolean targetExisted = task.getLocalTarget() != null && Files.exists(task.getLocalTarget());
        try {
            if (task.isCancelRequested()) {
                task.setStatus(DownloadStatus.CANCELLED);
                task.setOriginalFileSafety(targetExisted ? OriginalFileSafety.UNTOUCHED : OriginalFileSafety.NOT_APPLICABLE);
                task.setErrorSummary(targetExisted ? "下载已取消，原本地文件保持完整" : "下载已取消");
                notifyTask(task, perTaskListener);
                throw new CancellationException(task.getErrorSummary());
            }

            task.setStatus(DownloadStatus.CHECKING);
            notifyTask(task, perTaskListener);

            task.setStatus(DownloadStatus.DOWNLOADING);
            notifyTask(task, perTaskListener);

            SafeDownloadOptions opts = new SafeDownloadOptions(
                    overwriteExisting,
                    retainLocalBackup,
                    () -> {
                        task.setStatus(DownloadStatus.VERIFYING);
                        notifyTask(task, perTaskListener);
                    },
                    () -> {
                        task.setStatus(DownloadStatus.REPLACING);
                        notifyTask(task, perTaskListener);
                    }
            );

            final long[] lastNotify = {0L};
            SafeDownloadResult res = connectionService.downloadFileSafely(
                    task.getRemoteFullPath(),
                    task.getLocalTarget(),
                    opts,
                    task.getCancelFlag(),
                    bytes -> {
                        task.setTransferredBytes(bytes);
                        long now = System.currentTimeMillis();
                        if (now - lastNotify[0] >= 80 || bytes >= task.getTotalBytes()) {
                            lastNotify[0] = now;
                            notifyTask(task, perTaskListener);
                        }
                    });

            task.setTransferredBytes(res.verifiedBytes());
            task.setTotalBytes(res.verifiedBytes());
            task.setBackupLocalPath(res.backupLocalPath());
            task.setOriginalFileSafety(res.originalFileSafety());
            task.setResultSummary(res.toUserSummary());
            task.setStatus(DownloadStatus.COMPLETED);
            task.setErrorSummary("");
            notifyTask(task, perTaskListener);
            log.info("Safely downloaded {} to {} ({})",
                    task.getRemoteFullPath(), task.getLocalTarget(), res.toUserSummary());
            return res;
        } catch (CancellationException e) {
            task.setStatus(DownloadStatus.CANCELLED);
            task.setOriginalFileSafety(targetExisted ? OriginalFileSafety.UNTOUCHED : OriginalFileSafety.NOT_APPLICABLE);
            task.setErrorSummary((e.getMessage() != null && !e.getMessage().isBlank())
                    ? e.getMessage()
                    : (targetExisted ? "下载已取消：已清理临时文件，原本地文件保持完整" : "下载已取消：已清理临时文件"));
            notifyTask(task, perTaskListener);
            throw e;
        } catch (SftpException e) {
            task.setStatus(DownloadStatus.FAILED);
            task.setOriginalFileSafety(inferSafety(e.getUserMessage(), targetExisted));
            task.setErrorSummary(e.getUserMessage());
            notifyTask(task, perTaskListener);
            throw e;
        } catch (RuntimeException e) {
            task.setStatus(DownloadStatus.FAILED);
            task.setOriginalFileSafety(targetExisted ? OriginalFileSafety.UNTOUCHED : OriginalFileSafety.NOT_APPLICABLE);
            task.setErrorSummary(e.getMessage() == null ? "下载失败" : e.getMessage());
            notifyTask(task, perTaskListener);
            throw e;
        } finally {
            currentTask = null;
            activeTasks.remove(task);
        }
    }

    private OriginalFileSafety inferSafety(String msg, boolean targetExisted) {
        if (!targetExisted) return OriginalFileSafety.NOT_APPLICABLE;
        if (msg != null && msg.contains("已自动从备份恢复")) return OriginalFileSafety.RESTORED_FROM_BACKUP;
        if (msg != null && msg.contains("自动恢复受阻")) return OriginalFileSafety.VERIFY_BACKUP;
        return OriginalFileSafety.UNTOUCHED;
    }

    public boolean hasActiveDownloads() {
        DownloadTask cur = currentTask;
        if (cur != null && cur.getStatus().isActive()) {
            return true;
        }
        return activeTasks.stream().anyMatch(t -> t.getStatus().isActive());
    }

    public void cancelCurrent() {
        DownloadTask cur = currentTask;
        if (cur != null) {
            cur.requestCancel();
        }
        Future<?> future = currentFuture;
        if (future != null && (cur == null || cur.getStatus() != DownloadStatus.REPLACING)) {
            future.cancel(true);
        }
    }

    public void cancelAll() {
        for (DownloadTask t : activeTasks) {
            t.requestCancel();
        }
        cancelCurrent();
    }

    public void shutdown() {
        cancelAll();
        executor.shutdownNow();
    }

    private void notifyTask(DownloadTask task, Consumer<DownloadTask> perTaskListener) {
        if (perTaskListener != null) {
            perTaskListener.accept(task);
        }
        for (Consumer<DownloadTask> l : listeners) {
            l.accept(task);
        }
    }
}
