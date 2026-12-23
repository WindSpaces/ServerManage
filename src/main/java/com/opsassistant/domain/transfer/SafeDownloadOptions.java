package com.opsassistant.domain.transfer;

public record SafeDownloadOptions(
        boolean overwriteExisting,
        boolean retainLocalBackup,
        Runnable onVerifying,
        Runnable onReplacing
) {
    public static SafeDownloadOptions defaults(boolean overwriteExisting, boolean retainLocalBackup) {
        return new SafeDownloadOptions(overwriteExisting, retainLocalBackup, null, null);
    }

    public SafeDownloadOptions withCallbacks(Runnable onVerifying, Runnable onReplacing) {
        return new SafeDownloadOptions(overwriteExisting, retainLocalBackup, onVerifying, onReplacing);
    }
}
