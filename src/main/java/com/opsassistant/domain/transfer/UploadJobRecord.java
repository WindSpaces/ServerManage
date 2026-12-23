package com.opsassistant.domain.transfer;

import java.time.Instant;

/**
 * Persisted upload history record stored in SQLite (table: upload_job).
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
        String errorSummary
) {
    public String targetFullPath() {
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

    public long durationMillis() {
        if (startedAt == null || finishedAt == null) return 0L;
        return Math.max(0L, finishedAt.toEpochMilli() - startedAt.toEpochMilli());
    }
}
