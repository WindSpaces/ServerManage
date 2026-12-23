package com.opsassistant.domain.transfer;

public enum PublishPhase {
    NONE("未进入发布"),
    TEMP_WRITTEN("新文件临时写入完成，原文件尚未改变"),
    TEMP_VERIFIED("新文件校验通过，原文件尚未改变"),
    BACKUP_CREATING("正在创建旧文件备份"),
    BACKUP_READY("旧文件安全备份完成，正在替换正式文件"),
    TARGET_REPLACING("正在替换正式文件"),
    COMPLETED("新文件已发布"),
    NEED_RECOVERY("发布未完成，旧文件备份仍在，请先恢复");

    private final String displayName;

    PublishPhase(String displayName) {
        this.displayName = displayName;
    }

    public String getDisplayName() {
        return displayName;
    }

    public boolean isInFlightPublish() {
        return this == BACKUP_CREATING
                || this == BACKUP_READY
                || this == TARGET_REPLACING
                || this == NEED_RECOVERY;
    }
}
