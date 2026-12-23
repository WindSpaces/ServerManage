package com.opsassistant.domain.transfer;

public enum OriginalFileSafety {
    NOT_APPLICABLE("新建目标文件"),
    UNTOUCHED("原文件保持完整"),
    RESTORED_FROM_BACKUP("发布失败，已从备份恢复原文件"),
    BACKUP_RETAINED("已发布新文件并保留旧文件备份"),
    REPLACED_ATOMICALLY("已原子替换为新文件"),
    VERIFY_BACKUP("发布异常，请检查同目录备份文件");

    private final String displayName;

    OriginalFileSafety(String displayName) {
        this.displayName = displayName;
    }

    public String getDisplayName() {
        return displayName;
    }
}
