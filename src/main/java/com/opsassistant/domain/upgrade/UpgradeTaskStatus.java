package com.opsassistant.domain.upgrade;

public enum UpgradeTaskStatus {
    IN_PROGRESS("进行中"),
    SUCCEEDED("成功"),
    FAILED("失败"),
    ROLLED_BACK("已回滚"),
    CANCELLED("已取消");

    private final String displayName;

    UpgradeTaskStatus(String displayName) {
        this.displayName = displayName;
    }

    public String getDisplayName() {
        return displayName;
    }

    public boolean isTerminal() {
        return this != IN_PROGRESS;
    }
}
