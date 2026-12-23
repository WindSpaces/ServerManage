package com.opsassistant.domain.transfer;

public record SafeUploadResult(
        String finalRemotePath,
        String tempRemotePath,
        String backupRemotePath,
        long verifiedBytes,
        UploadVerificationStatus verificationStatus,
        UploadVerificationMethod verificationMethod,
        String localSha256,
        String remoteSha256,
        OriginalFileSafety originalFileSafety,
        boolean published,
        boolean atomicReplaceUsed,
        boolean resumedFromTemp
) {
    public SafeUploadResult(String finalRemotePath,
                            String tempRemotePath,
                            String backupRemotePath,
                            long verifiedBytes,
                            UploadVerificationStatus verificationStatus,
                            OriginalFileSafety originalFileSafety,
                            boolean published,
                            boolean atomicReplaceUsed) {
        this(finalRemotePath, tempRemotePath, backupRemotePath, verifiedBytes,
                verificationStatus, UploadVerificationMethod.SIZE_ONLY,
                null, null, originalFileSafety, published, atomicReplaceUsed, false);
    }

    public boolean hasBackup() {
        return backupRemotePath != null && !backupRemotePath.isBlank();
    }

    public String toUserSummary() {
        StringBuilder sb = new StringBuilder();
        if (published) {
            sb.append("已发布为正式文件");
        } else {
            sb.append("未发布");
        }
        if (verificationStatus == UploadVerificationStatus.SHA256_VERIFIED) {
            sb.append(" · SHA-256 校验通过");
            if (verificationMethod != null && verificationMethod != UploadVerificationMethod.NONE) {
                sb.append("（").append(verificationMethod.getDisplayName()).append("）");
            }
        } else if (verificationStatus == UploadVerificationStatus.SIZE_VERIFIED) {
            sb.append(" · 仅完成大小校验");
        } else if (verificationStatus != null && verificationStatus != UploadVerificationStatus.NONE) {
            sb.append(" · ").append(verificationStatus.getDisplayName());
        }
        if (resumedFromTemp) {
            if (verificationStatus == UploadVerificationStatus.SHA256_VERIFIED) {
                sb.append(" · 已安全续传（SHA-256 内容校验已开启）");
            } else {
                sb.append(" · 仅按大小续传（仅校验总大小，不能证明内容一致）");
            }
        }
        if (hasBackup()) {
            sb.append(" · 已保留旧文件备份");
        } else if (originalFileSafety == OriginalFileSafety.REPLACED_ATOMICALLY) {
            sb.append(" · 已原子替换");
        }
        return sb.toString();
    }
}
