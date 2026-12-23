package com.opsassistant.domain.transfer;

import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

public class DownloadTask {
    private final String id;
    private final String remoteFullPath;
    private final Path localTarget;
    private volatile long totalBytes;
    private volatile long transferredBytes;
    private volatile DownloadStatus status = DownloadStatus.PENDING;
    private volatile String errorSummary = "";
    private volatile String resultSummary = "";
    private volatile OriginalFileSafety originalFileSafety = OriginalFileSafety.NOT_APPLICABLE;
    private volatile Path backupLocalPath;
    private final AtomicBoolean cancelRequested = new AtomicBoolean(false);

    public DownloadTask(String remoteFullPath, Path localTarget, long totalBytes) {
        this.id = UUID.randomUUID().toString();
        this.remoteFullPath = remoteFullPath;
        this.localTarget = localTarget;
        this.totalBytes = totalBytes;
    }

    public String getId() { return id; }
    public String getRemoteFullPath() { return remoteFullPath; }
    public Path getLocalTarget() { return localTarget; }
    public long getTotalBytes() { return totalBytes; }
    public void setTotalBytes(long totalBytes) { this.totalBytes = totalBytes; }
    public long getTransferredBytes() { return transferredBytes; }
    public void setTransferredBytes(long transferredBytes) { this.transferredBytes = transferredBytes; }
    public DownloadStatus getStatus() { return status; }
    public void setStatus(DownloadStatus status) { this.status = status; }
    public String getErrorSummary() { return errorSummary; }
    public void setErrorSummary(String errorSummary) { this.errorSummary = errorSummary; }
    public String getResultSummary() { return resultSummary; }
    public void setResultSummary(String resultSummary) { this.resultSummary = resultSummary; }
    public OriginalFileSafety getOriginalFileSafety() { return originalFileSafety; }
    public void setOriginalFileSafety(OriginalFileSafety originalFileSafety) {
        this.originalFileSafety = originalFileSafety == null ? OriginalFileSafety.NOT_APPLICABLE : originalFileSafety;
    }
    public Path getBackupLocalPath() { return backupLocalPath; }
    public void setBackupLocalPath(Path backupLocalPath) { this.backupLocalPath = backupLocalPath; }
    public void requestCancel() { cancelRequested.set(true); }
    public boolean isCancelRequested() { return cancelRequested.get(); }
    public AtomicBoolean getCancelFlag() { return cancelRequested; }
}
