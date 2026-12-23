package com.opsassistant.domain.transfer;

public enum UploadVerificationStatus {
    NONE("未校验"),
    SIZE_VERIFIED("大小校验通过"),
    SHA256_VERIFIED("SHA-256 校验通过"),
    SERVER_ACK_ONLY("仅服务端返回完成");

    private final String displayName;

    UploadVerificationStatus(String displayName) {
        this.displayName = displayName;
    }

    public String getDisplayName() {
        return displayName;
    }
}
