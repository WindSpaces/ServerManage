package com.opsassistant.infrastructure.sftp;

import com.opsassistant.domain.server.RemoteFileEntry;
import com.opsassistant.domain.server.ServerProfile;
import com.opsassistant.domain.transfer.SafeDownloadOptions;
import com.opsassistant.domain.transfer.SafeDownloadResult;
import com.opsassistant.domain.transfer.SafeUploadOptions;
import com.opsassistant.domain.transfer.SafeUploadResult;
import com.opsassistant.domain.transfer.UploadVerificationMethod;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

public interface SftpGateway extends AutoCloseable {
    void connect(ServerProfile profile, String password, String passphrase, HostKeyPromptCallback callback);

    void disconnect();

    boolean isConnected();

    /**
     * Lightweight read-only liveness check for detecting silently dropped SSH/SFTP sessions.
     * Never blocks active transfers.
     */
    default boolean checkHealth() {
        return isConnected();
    }

    String resolveInitialDirectory(String preferredDir);

    List<RemoteFileEntry> listDirectory(String remotePath);

    void createDirectory(String remotePath);

    /**
     * Removes a remote directory ONLY if it is empty (POSIX rmdir semantics). Used for safe batch rollback.
     */
    void removeEmptyDirectory(String remotePath);

    boolean exists(String remotePath);

    long getRemoteFileSizeIfExists(String remotePath);

    boolean isDirectoryWritable(String remoteDir);

    SafeUploadResult uploadFileSafely(Path localFile,
                                      String remoteFullPath,
                                      SafeUploadOptions options,
                                      AtomicBoolean cancelFlag,
                                      LongConsumer bytesTransferredCallback);

    default void uploadFile(Path localFile, String remoteFullPath, AtomicBoolean cancelFlag, LongConsumer bytesTransferredCallback) {
        uploadFileSafely(localFile, remoteFullPath,
                SafeUploadOptions.defaults(true, true, RemoteTempBackupNaming.DEFAULT_BACKUP_RETENTION_DAYS),
                cancelFlag, bytesTransferredCallback);
    }

    SafeDownloadResult downloadFileSafely(String remoteFullPath,
                                          Path localFile,
                                          SafeDownloadOptions options,
                                          AtomicBoolean cancelFlag,
                                          LongConsumer bytesTransferredCallback);

    default void downloadFile(String remoteFullPath, Path localFile, AtomicBoolean cancelFlag, LongConsumer bytesTransferredCallback) {
        downloadFileSafely(remoteFullPath, localFile,
                SafeDownloadOptions.defaults(true, false),
                cancelFlag, bytesTransferredCallback);
    }

    void deleteFile(String remoteFullPath);

    /**
     * Deletes a leftover application-managed upload temp file (.servermanage-upload-*.part) after explicit user confirmation.
     */
    void deleteManagedTempFile(String remoteTempFullPath);

    /**
     * Probes the server's real SHA-256 verification capability (SFTP extension -> fixed read-only command -> SIZE_ONLY).
     */
    default UploadVerificationMethod probeSha256Capability(boolean allowReadOnlyHashCommand) {
        return UploadVerificationMethod.SIZE_ONLY;
    }

    /**
     * Restores a remote target file from an application-managed backup (.servermanage-backup-*.bak).
     */
    void restoreFromManagedBackup(String backupRemotePath, String targetRemotePath, boolean overwriteExistingTarget);

    /**
     * Re-verifies an existing remote .part temporary file and finishes publishing it to targetRemotePath.
     */
    SafeUploadResult continuePublishFromVerifiedTemp(Path localFile,
                                                     String tempRemotePath,
                                                     String targetRemotePath,
                                                     String backupRemotePath,
                                                     boolean verifySha256,
                                                     boolean allowReadOnlyHashCommand);

    /**
     * Cleans up expired application-managed backup files (.servermanage-backup-*.bak) in the given directory.
     *
     * @return list of removed remote backup paths
     */
    default List<String> cleanupExpiredBackups(String remoteDir, int retentionDays, Instant now) {
        return cleanupExpiredBackups(remoteDir, retentionDays, now, Set.of());
    }

    List<String> cleanupExpiredBackups(String remoteDir, int retentionDays, Instant now, Set<String> protectedBackupPaths);

    SshShellSession openShellSession(Consumer<String> onOutput, Consumer<String> onClosed);

    String executeReadOnlyCommand(String command, Duration timeout);

    @Override
    default void close() {
        disconnect();
    }
}
