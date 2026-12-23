package com.opsassistant.domain.transfer;

public record ConflictDecision(ConflictAction action, String newFileName, boolean retainBackup) {
    public ConflictDecision(ConflictAction action, String newFileName) {
        this(action, newFileName, true);
    }

    public static ConflictDecision overwrite() {
        return new ConflictDecision(ConflictAction.OVERWRITE, null, true);
    }

    public static ConflictDecision overwrite(boolean retainBackup) {
        return new ConflictDecision(ConflictAction.OVERWRITE, null, retainBackup);
    }

    public static ConflictDecision skip() {
        return new ConflictDecision(ConflictAction.SKIP, null, true);
    }

    public static ConflictDecision rename(String newFileName) {
        return new ConflictDecision(ConflictAction.RENAME, newFileName, true);
    }

    public static ConflictDecision cancel() {
        return new ConflictDecision(ConflictAction.CANCEL, null, true);
    }
}
