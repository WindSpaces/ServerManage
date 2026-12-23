package com.opsassistant.domain.transfer;

/**
 * Live remote filesystem inspection result for an upload job requiring publish crash recovery.
 */
public record PublishRecoveryInspection(
        UploadJobRecord job,
        Scenario scenario,
        boolean targetExists,
        long targetSize,
        boolean backupExists,
        long backupSize,
        boolean tempExists,
        long tempSize,
        String diagnosticSummary,
        String recommendedAction
) {
    public enum Scenario {
        TARGET_EXISTS_AND_BACKUP_EXISTS,
        TARGET_MISSING_AND_BACKUP_EXISTS,
        TARGET_MISSING_AND_BACKUP_MISSING,
        TARGET_EXISTS_BACKUP_MISSING_TEMP_EXISTS,
        ALREADY_CLEAN
    }
}
