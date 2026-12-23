package com.opsassistant.domain.transfer;

public enum DownloadStatus {
    PENDING("等待中"),
    CHECKING("检查目标"),
    DOWNLOADING("下载中"),
    VERIFYING("校验中"),
    REPLACING("替换中"),
    COMPLETED("已完成"),
    CANCELLED("已取消"),
    FAILED("失败");

    private final String displayName;

    DownloadStatus(String displayName) {
        this.displayName = displayName;
    }

    public String getDisplayName() {
        return displayName;
    }

    public boolean isActive() {
        return this == PENDING || this == CHECKING || this == DOWNLOADING
                || this == VERIFYING || this == REPLACING;
    }
}
