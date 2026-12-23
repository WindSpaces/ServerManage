package com.opsassistant.domain.transfer;

import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

public class UploadTask {
    private final String id;
    private final String batchId;
    private final Path localFile;
    private final String remoteDirectory;
    private final Instant createdAt;
    private volatile String serverId;
    private volatile String serverNameSnapshot;
    private volatile long localLastModifiedMs;
    private volatile String targetFileName;
    private volatile long totalBytes;
    private volatile long transferredBytes;
    private volatile UploadStatus status;
    private volatile String errorSummary;
    private volatile String tempRemotePath;
    private volatile String backupRemotePath;
    private volatile UploadVerificationStatus verificationStatus = UploadVerificationStatus.NONE;
    private volatile UploadVerificationMethod verificationMethod = UploadVerificationMethod.NONE;
    private volatile String localSha256;
    private volatile String remoteSha256;
    private volatile OriginalFileSafety originalFileSafety = OriginalFileSafety.NOT_APPLICABLE;
    private volatile boolean published;
    private volatile boolean resumedFromTemp;
    private volatile String resumeCandidateTempPath;
    private volatile String resumedSourceJobId;
    private volatile ResumeMode resumeMode;
    private volatile PublishPhase publishPhase = PublishPhase.NONE;
    private volatile boolean targetExistedBeforePublish;
    private volatile boolean recoveryRequired;
    private volatile String recoveryReason;
    private volatile Instant recoveryUpdatedAt;
    private volatile String resultSummary = "";
    private volatile Instant startedAt;
    private volatile Instant finishedAt;
    private final AtomicBoolean cancelRequested = new AtomicBoolean(false);

    public UploadTask(Path localFile, String remoteDirectory, long totalBytes) {
        this(localFile, remoteDirectory, totalBytes, null);
    }

    public UploadTask(Path localFile, String remoteDirectory, long totalBytes, String batchId) {
        this.id = UUID.randomUUID().toString();
        this.batchId = batchId;
        this.localFile = localFile;
        this.remoteDirectory = remoteDirectory;
        this.createdAt = Instant.now();
        this.targetFileName = localFile.getFileName().toString();
        this.totalBytes = totalBytes;
        this.transferredBytes = 0L;
        this.status = UploadStatus.PENDING;
        this.errorSummary = "";
    }

    public String getId() { return id; }
    public String getBatchId() { return batchId; }
    public Path getLocalFile() { return localFile; }
    public String getRemoteDirectory() { return remoteDirectory; }
    public Instant getCreatedAt() { return createdAt; }

    public String getServerId() { return serverId; }
    public void setServerId(String serverId) { this.serverId = serverId; }

    public String getServerNameSnapshot() { return serverNameSnapshot; }
    public void setServerNameSnapshot(String serverNameSnapshot) { this.serverNameSnapshot = serverNameSnapshot; }

    public long getLocalLastModifiedMs() { return localLastModifiedMs; }
    public void setLocalLastModifiedMs(long localLastModifiedMs) { this.localLastModifiedMs = localLastModifiedMs; }

    public String getTargetFileName() { return targetFileName; }
    public void setTargetFileName(String targetFileName) { this.targetFileName = targetFileName; }

    public String getTargetFullPath() {
        if (remoteDirectory == null || remoteDirectory.isBlank() || "/".equals(remoteDirectory)) {
            return "/" + targetFileName;
        }
        return remoteDirectory.endsWith("/")
                ? remoteDirectory + targetFileName
                : remoteDirectory + "/" + targetFileName;
    }

    public long getTotalBytes() { return totalBytes; }
    public void setTotalBytes(long totalBytes) { this.totalBytes = totalBytes; }

    public long getTransferredBytes() { return transferredBytes; }
    public void setTransferredBytes(long transferredBytes) { this.transferredBytes = transferredBytes; }

    public double getProgress() {
        if (status == UploadStatus.COMPLETED) return 1.0;
        if (status == UploadStatus.VERIFYING || status == UploadStatus.REPLACING) return 0.98;
        if (totalBytes <= 0) return 0.0;
        return Math.min(0.95, (double) transferredBytes / (double) totalBytes);
    }

    public UploadStatus getStatus() { return status; }
    public void setStatus(UploadStatus status) { this.status = status; }

    public String getErrorSummary() { return errorSummary; }
    public void setErrorSummary(String errorSummary) { this.errorSummary = errorSummary; }

    public String getTempRemotePath() { return tempRemotePath; }
    public void setTempRemotePath(String tempRemotePath) { this.tempRemotePath = tempRemotePath; }

    public String getBackupRemotePath() { return backupRemotePath; }
    public void setBackupRemotePath(String backupRemotePath) { this.backupRemotePath = backupRemotePath; }

    public UploadVerificationStatus getVerificationStatus() { return verificationStatus; }
    public void setVerificationStatus(UploadVerificationStatus verificationStatus) {
        this.verificationStatus = verificationStatus == null ? UploadVerificationStatus.NONE : verificationStatus;
    }

    public UploadVerificationMethod getVerificationMethod() { return verificationMethod; }
    public void setVerificationMethod(UploadVerificationMethod verificationMethod) {
        this.verificationMethod = verificationMethod == null ? UploadVerificationMethod.NONE : verificationMethod;
    }

    public String getLocalSha256() { return localSha256; }
    public void setLocalSha256(String localSha256) { this.localSha256 = localSha256; }

    public String getRemoteSha256() { return remoteSha256; }
    public void setRemoteSha256(String remoteSha256) { this.remoteSha256 = remoteSha256; }

    public OriginalFileSafety getOriginalFileSafety() { return originalFileSafety; }
    public void setOriginalFileSafety(OriginalFileSafety originalFileSafety) {
        this.originalFileSafety = originalFileSafety == null ? OriginalFileSafety.NOT_APPLICABLE : originalFileSafety;
    }

    public boolean isPublished() { return published; }
    public void setPublished(boolean published) { this.published = published; }

    public boolean isResumedFromTemp() { return resumedFromTemp; }
    public void setResumedFromTemp(boolean resumedFromTemp) { this.resumedFromTemp = resumedFromTemp; }

    public String getResumeCandidateTempPath() { return resumeCandidateTempPath; }
    public void setResumeCandidateTempPath(String resumeCandidateTempPath) { this.resumeCandidateTempPath = resumeCandidateTempPath; }

    public String getResumedSourceJobId() { return resumedSourceJobId; }
    public void setResumedSourceJobId(String resumedSourceJobId) { this.resumedSourceJobId = resumedSourceJobId; }

    public ResumeMode getResumeMode() { return resumeMode; }
    public void setResumeMode(ResumeMode resumeMode) { this.resumeMode = resumeMode; }

    public PublishPhase getPublishPhase() { return publishPhase; }
    public void setPublishPhase(PublishPhase publishPhase) {
        this.publishPhase = publishPhase == null ? PublishPhase.NONE : publishPhase;
    }

    public boolean isTargetExistedBeforePublish() { return targetExistedBeforePublish; }
    public void setTargetExistedBeforePublish(boolean targetExistedBeforePublish) {
        this.targetExistedBeforePublish = targetExistedBeforePublish;
    }

    public boolean isRecoveryRequired() { return recoveryRequired; }
    public void setRecoveryRequired(boolean recoveryRequired) { this.recoveryRequired = recoveryRequired; }

    public String getRecoveryReason() { return recoveryReason; }
    public void setRecoveryReason(String recoveryReason) { this.recoveryReason = recoveryReason; }

    public Instant getRecoveryUpdatedAt() { return recoveryUpdatedAt; }
    public void setRecoveryUpdatedAt(Instant recoveryUpdatedAt) { this.recoveryUpdatedAt = recoveryUpdatedAt; }

    public String getResultSummary() { return resultSummary; }
    public void setResultSummary(String resultSummary) { this.resultSummary = resultSummary == null ? "" : resultSummary; }

    public Instant getStartedAt() { return startedAt; }
    public void setStartedAt(Instant startedAt) { this.startedAt = startedAt; }

    public Instant getFinishedAt() { return finishedAt; }
    public void setFinishedAt(Instant finishedAt) { this.finishedAt = finishedAt; }

    public void requestCancel() {
        this.cancelRequested.set(true);
    }

    public boolean isCancelRequested() {
        return this.cancelRequested.get();
    }

    public AtomicBoolean getCancelFlag() {
        return this.cancelRequested;
    }

    public void resetForRetry() {
        this.cancelRequested.set(false);
        this.transferredBytes = 0L;
        this.errorSummary = "";
        this.tempRemotePath = null;
        this.backupRemotePath = null;
        this.verificationStatus = UploadVerificationStatus.NONE;
        this.verificationMethod = UploadVerificationMethod.NONE;
        this.localSha256 = null;
        this.remoteSha256 = null;
        this.originalFileSafety = OriginalFileSafety.NOT_APPLICABLE;
        this.published = false;
        this.resumedFromTemp = false;
        this.publishPhase = PublishPhase.NONE;
        this.targetExistedBeforePublish = false;
        this.recoveryRequired = false;
        this.recoveryReason = null;
        this.recoveryUpdatedAt = null;
        this.resultSummary = "";
        this.startedAt = null;
        this.finishedAt = null;
        this.status = UploadStatus.PENDING;
    }

    public UploadJobRecord toJobRecord() {
        return new UploadJobRecord(
                id,
                batchId,
                serverId,
                serverNameSnapshot == null ? "未知服务器" : serverNameSnapshot,
                localFile.toAbsolutePath().normalize().toString(),
                localLastModifiedMs,
                remoteDirectory,
                targetFileName,
                totalBytes,
                transferredBytes,
                tempRemotePath,
                backupRemotePath,
                status.name(),
                verificationStatus,
                localSha256,
                remoteSha256,
                verificationMethod,
                createdAt,
                startedAt,
                finishedAt,
                (errorSummary != null && !errorSummary.isBlank()) ? errorSummary : resultSummary,
                publishPhase,
                targetExistedBeforePublish,
                getTargetFullPath(),
                recoveryRequired,
                recoveryReason,
                recoveryUpdatedAt
        );
    }
}
