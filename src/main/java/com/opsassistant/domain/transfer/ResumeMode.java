package com.opsassistant.domain.transfer;

/**
 * Explicit resume verification risk level (never an ambiguous boolean).
 */
public enum ResumeMode {
    SHA256_VERIFIED("安全续传（SHA-256 内容校验已开启）"),
    SIZE_ONLY("仅按大小续传（仅校验总大小，不能证明内容一致）");

    private final String displayName;

    ResumeMode(String displayName) {
        this.displayName = displayName;
    }

    public String getDisplayName() {
        return displayName;
    }
}
