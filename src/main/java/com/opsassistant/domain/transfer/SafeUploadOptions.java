package com.opsassistant.domain.transfer;

import java.util.function.Consumer;

public record SafeUploadOptions(
        boolean overwriteExisting,
        boolean retainBackupOnOverwrite,
        int backupRetentionDays,
        boolean verifySha256,
        boolean allowReadOnlyHashCommand,
        boolean requireSha256Strict,
        String resumeFromTempRemotePath,
        Consumer<String> onTempFileCreated,
        Consumer<PublishPlanCheckpoint> onPublishCheckpoint,
        Runnable onVerifying,
        Runnable onReplacing
) {
    public SafeUploadOptions(boolean overwriteExisting,
                             boolean retainBackupOnOverwrite,
                             int backupRetentionDays,
                             Runnable onVerifying,
                             Runnable onReplacing) {
        this(overwriteExisting, retainBackupOnOverwrite, backupRetentionDays,
                false, false, false, null, null, null, onVerifying, onReplacing);
    }

    public SafeUploadOptions(boolean overwriteExisting,
                             boolean retainBackupOnOverwrite,
                             int backupRetentionDays,
                             boolean verifySha256,
                             boolean allowReadOnlyHashCommand,
                             String resumeFromTempRemotePath,
                             Consumer<String> onTempFileCreated,
                             Runnable onVerifying,
                             Runnable onReplacing) {
        this(overwriteExisting, retainBackupOnOverwrite, backupRetentionDays,
                verifySha256, allowReadOnlyHashCommand, false, resumeFromTempRemotePath,
                onTempFileCreated, null, onVerifying, onReplacing);
    }

    public static SafeUploadOptions defaults(boolean overwriteExisting, boolean retainBackupOnOverwrite, int backupRetentionDays) {
        return new SafeUploadOptions(overwriteExisting, retainBackupOnOverwrite, backupRetentionDays,
                false, false, false, null, null, null, null, null);
    }

    public SafeUploadOptions withCallbacks(Runnable onVerifying, Runnable onReplacing) {
        return new SafeUploadOptions(overwriteExisting, retainBackupOnOverwrite, backupRetentionDays,
                verifySha256, allowReadOnlyHashCommand, requireSha256Strict, resumeFromTempRemotePath,
                onTempFileCreated, onPublishCheckpoint, onVerifying, onReplacing);
    }
}
