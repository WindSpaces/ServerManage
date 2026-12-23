package com.opsassistant.domain.transfer;

import java.time.Instant;

/**
 * Persisted upload history & recoverable publish plan record stored in SQLite (table: upload_job).
 * Never stores any password, passphrase, or API key.
 */
public record UploadJobRecord(
        String id,
        String batchId,
        String serverId,
        String serverNameSnapshot,
        String localPath,
        long localLastModifiedMs,
        String remoteDirectory,
        String finalName,
        long totalBytes,
        long transferredBytes,
        String tempRemotePath,
        String backupRemotePath,
        String status,
        UploadVerificationStatus verificationStatus,
        String localSha256,
        String remoteSha256,
        UploadVerificationMethod verificationMethod,
        Instant createdAt,
        Instant startedAt,
        Instant finishedAt,
        String errorSummary,
        PublishPhase publishPhase,
        boolean targetExistedBeforePublish,
        String finalRemotePath,
        boolean recoveryRequired,
        String recoveryReason,
        Instant recoveryUpdatedAt
) {
    /**
     * Backward-compatible constructor for V2-shaped callers/tests.
     */
    public UploadJobRecord(
            String id,
            String batchId,
            String serverId,
            String serverNameSnapshot,
            String localPath,
            long localLastModifiedMs,
            String remoteDirectory,
            String finalName,
            long totalBytes,
            long transferredBytes,
            String tempRemotePath,
            String backupRemotePath,
            String status,
            UploadVerificationStatus verificationStatus,
            String localSha256,
            String remoteSha256,
            UploadVerificationMethod verificationMethod,
            Instant createdAt,
            Instant startedAt,
            Instant finishedAt,
            String errorSummary
    ) {
        this(id, batchId, serverId, serverNameSnapshot, localPath, localLastModifiedMs,
                remoteDirectory, finalName, totalBytes, transferredBytes, tempRemotePath, backupRemotePath,
                status, verificationStatus, localSha256, remoteSha256, verificationMethod,
                createdAt, startedAt, finishedAt, errorSummary,
                PublishPhase.NONE, false, null, false, null, null);
    }

    public UploadJobRecord {
        publishPhase = publishPhase == null ? PublishPhase.NONE : publishPhase;
    }

    public String targetFullPath() {
        if (finalRemotePath != null && !finalRemotePath.isBlank()) {
            return finalRemotePath;
        }
        if (remoteDirectory == null || remoteDirectory.isBlank() || "/".equals(remoteDirectory)) {
            return "/" + finalName;
        }
        return remoteDirectory.endsWith("/")
                ? remoteDirectory + finalName
                : remoteDirectory + "/" + finalName;
    }

    public boolean hasLeftoverTempFile() {
        return tempRemotePath != null && !tempRemotePath.isBlank()
                && ("INTERRUPTED".equals(status) || "FAILED".equals(status) || "CANCELLED".equals(status));
    }

    public boolean needsPublishRecovery() {
        return recoveryRequired || (publishPhase != null && publishPhase.isInFlightPublish());
    }

    public boolean needsAttention() {
        return needsPublishRecovery() || hasLeftoverTempFile();
    }

    public long durationMillis() {
        if (startedAt == null || finishedAt == null) return 0L;
        return Math.max(0L, finishedAt.toEpochMilli() - startedAt.toEpochMilli());
    }
}
