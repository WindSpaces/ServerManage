package com.opsassistant.domain.transfer;

import java.nio.file.Path;

public record SafeDownloadResult(
        Path localPath,
        Path tempLocalPath,
        Path backupLocalPath,
        long verifiedBytes,
        boolean atomicReplaceUsed,
        OriginalFileSafety originalFileSafety
) {
    public boolean hasBackup() {
        return backupLocalPath != null;
    }

    public String toUserSummary() {
        StringBuilder sb = new StringBuilder("下载完成并完成大小校验");
        if (hasBackup()) {
            sb.append(" · 已保留原文件备份（").append(backupLocalPath.getFileName()).append("）");
        } else if (atomicReplaceUsed) {
            sb.append(" · 已原子替换目标文件");
        }
        return sb.toString();
    }
}
