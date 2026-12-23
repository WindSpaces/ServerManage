package com.opsassistant.infrastructure.sftp;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Naming, detection, and retention utilities for application-managed temporary and backup files.
 * All cleanup operations MUST verify filenames through these helpers so user files are never touched.
 */
public final class RemoteTempBackupNaming {
    public static final String UPLOAD_TEMP_PREFIX = ".servermanage-upload-";
    public static final String DOWNLOAD_TEMP_PREFIX = ".servermanage-download-";
    public static final String TEMP_SUFFIX = ".part";

    public static final String BACKUP_PREFIX = ".servermanage-backup-";
    public static final String BACKUP_SUFFIX = ".bak";

    public static final int DEFAULT_BACKUP_RETENTION_DAYS = 7;
    public static final int MIN_BACKUP_RETENTION_DAYS = 1;
    public static final int MAX_BACKUP_RETENTION_DAYS = 30;

    private static final DateTimeFormatter BACKUP_TS_FMT =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneOffset.UTC);

    // Matches: .servermanage-backup-<safeName>-<yyyyMMddHHmmss>-<hexId>.bak
    private static final Pattern BACKUP_PATTERN = Pattern.compile(
            "^\\.servermanage-backup-.+-(\\d{14})-[0-9a-fA-F]{6,32}\\.bak$");

    private RemoteTempBackupNaming() {}

    public static String newRemoteUploadTempPath(String remoteFullPath) {
        return newRemoteUploadTempPath(parentRemoteDir(remoteFullPath), UUID.randomUUID().toString());
    }

    public static String newRemoteUploadTempPath(String remoteDir, String uuid) {
        String id = (uuid == null || uuid.isBlank()) ? UUID.randomUUID().toString() : uuid.trim();
        return joinRemotePath(remoteDir, UPLOAD_TEMP_PREFIX + id + TEMP_SUFFIX);
    }

    public static String newRemoteBackupPath(String remoteFullPath, Instant timestamp) {
        String parent = parentRemoteDir(remoteFullPath);
        String fileName = remoteFileName(remoteFullPath);
        String shortId = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        return newRemoteBackupPath(parent, fileName, timestamp == null ? Instant.now() : timestamp, shortId);
    }

    public static String newRemoteBackupPath(String remoteDir, String originalFileName, Instant timestamp, String shortId) {
        String safeName = sanitizeNameSegment(originalFileName);
        String ts = BACKUP_TS_FMT.format(timestamp == null ? Instant.now() : timestamp);
        String id = (shortId == null || shortId.isBlank())
                ? UUID.randomUUID().toString().replace("-", "").substring(0, 8)
                : shortId.replaceAll("[^0-9a-fA-F]", "");
        if (id.length() < 6) {
            id = (id + "000000").substring(0, 6);
        }
        return joinRemotePath(remoteDir, BACKUP_PREFIX + safeName + "-" + ts + "-" + id + BACKUP_SUFFIX);
    }

    public static Path newLocalDownloadTempPath(Path targetFile) {
        Path abs = targetFile.toAbsolutePath().normalize();
        Path parent = abs.getParent();
        String name = DOWNLOAD_TEMP_PREFIX + UUID.randomUUID() + TEMP_SUFFIX;
        return parent == null ? Path.of(name) : parent.resolve(name);
    }

    public static Path newLocalBackupPath(Path targetFile, Instant timestamp) {
        Path abs = targetFile.toAbsolutePath().normalize();
        Path parent = abs.getParent();
        String safeName = sanitizeNameSegment(abs.getFileName() == null ? "file" : abs.getFileName().toString());
        String ts = BACKUP_TS_FMT.format(timestamp == null ? Instant.now() : timestamp);
        String shortId = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String name = BACKUP_PREFIX + safeName + "-" + ts + "-" + shortId + BACKUP_SUFFIX;
        return parent == null ? Path.of(name) : parent.resolve(name);
    }

    public static boolean isUploadTempFileName(String fileName) {
        if (fileName == null) return false;
        String base = remoteFileName(fileName);
        return base.startsWith(UPLOAD_TEMP_PREFIX) && base.endsWith(TEMP_SUFFIX)
                && base.length() > UPLOAD_TEMP_PREFIX.length() + TEMP_SUFFIX.length();
    }

    public static boolean isDownloadTempFileName(String fileName) {
        if (fileName == null) return false;
        String base = remoteFileName(fileName);
        return base.startsWith(DOWNLOAD_TEMP_PREFIX) && base.endsWith(TEMP_SUFFIX)
                && base.length() > DOWNLOAD_TEMP_PREFIX.length() + TEMP_SUFFIX.length();
    }

    public static boolean isBackupFileName(String fileName) {
        if (fileName == null) return false;
        String base = remoteFileName(fileName);
        return BACKUP_PATTERN.matcher(base).matches();
    }

    public static boolean isManagedTempOrBackup(String fileName) {
        return isUploadTempFileName(fileName) || isBackupFileName(fileName);
    }

    public static Optional<Instant> parseBackupTimestamp(String fileName) {
        if (fileName == null) return Optional.empty();
        String base = remoteFileName(fileName);
        Matcher m = BACKUP_PATTERN.matcher(base);
        if (!m.matches()) {
            return Optional.empty();
        }
        try {
            return Optional.of(BACKUP_TS_FMT.parse(m.group(1), Instant::from));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    public static boolean isExpiredBackup(String fileName, Instant now, int retentionDays) {
        Optional<Instant> tsOpt = parseBackupTimestamp(fileName);
        if (tsOpt.isEmpty()) {
            return false;
        }
        Instant refNow = now == null ? Instant.now() : now;
        if (retentionDays <= 0) {
            return true;
        }
        return tsOpt.get().plus(Duration.ofDays(retentionDays)).isBefore(refNow);
    }

    public static int clampRetentionDays(int days) {
        if (days <= 0) return 0;
        return Math.max(MIN_BACKUP_RETENTION_DAYS, Math.min(MAX_BACKUP_RETENTION_DAYS, days));
    }

    public static String parentRemoteDir(String remoteFullPath) {
        if (remoteFullPath == null || remoteFullPath.isBlank() || "/".equals(remoteFullPath.trim())) {
            return "/";
        }
        String p = remoteFullPath.trim();
        while (p.length() > 1 && p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        int idx = p.lastIndexOf('/');
        if (idx <= 0) {
            return "/";
        }
        return p.substring(0, idx);
    }

    public static String remoteFileName(String remoteFullPath) {
        if (remoteFullPath == null || remoteFullPath.isBlank()) {
            return "";
        }
        String p = remoteFullPath.trim().replace('\\', '/');
        while (p.length() > 1 && p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        int idx = p.lastIndexOf('/');
        return idx < 0 ? p : p.substring(idx + 1);
    }

    public static String joinRemotePath(String dir, String name) {
        String d = (dir == null || dir.isBlank()) ? "/" : dir.trim();
        if ("/".equals(d)) {
            return "/" + name;
        }
        return d.endsWith("/") ? d + name : d + "/" + name;
    }

    private static String sanitizeNameSegment(String name) {
        if (name == null || name.isBlank()) {
            return "file";
        }
        String cleaned = name.replaceAll("[^a-zA-Z0-9._-]", "_");
        while (cleaned.startsWith(".")) {
            cleaned = cleaned.substring(1);
        }
        if (cleaned.isBlank()) {
            cleaned = "file";
        }
        return cleaned.length() > 48 ? cleaned.substring(0, 48) : cleaned;
    }
}
