package com.opsassistant.domain.transfer;

public enum UploadVerificationMethod {
    NONE("未校验"),
    SIZE_ONLY("仅完成大小校验"),
    SFTP_CHECK_FILE_EXTENSION("SFTP 扩展 SHA-256"),
    READONLY_EXEC_SHA256("受控只读命令 SHA-256");

    private final String displayName;

    UploadVerificationMethod(String displayName) {
        this.displayName = displayName;
    }

    public String getDisplayName() {
        return displayName;
    }
}
