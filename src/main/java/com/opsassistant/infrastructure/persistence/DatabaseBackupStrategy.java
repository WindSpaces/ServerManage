package com.opsassistant.infrastructure.persistence;

import org.sqlite.SQLiteConfig;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * Mandatory pre-migration database backup strategy.
 * Any failure must abort migration without modifying the original database.
 */
public interface DatabaseBackupStrategy {

    Path createVerifiedBackup(Connection sourceConn,
                              Path sourceDbFile,
                              Path backupTargetPath,
                              int expectedSchemaVersion) throws IOException, SQLException;

    /**
     * Production SQLite consistent backup strategy:
     * 1. Checkpoints WAL cleanly on source connection.
     * 2. Creates a consistent standalone snapshot via SQLite VACUUM INTO a sibling .tmp file.
     * 3. Opens an independent read-only connection to verify PRAGMA integrity_check == 'ok'
     *    and schema_version == expectedSchemaVersion.
     * 4. Atomically renames .tmp to the final backup path.
     */
    static DatabaseBackupStrategy defaultSqliteStrategy() {
        return (sourceConn, sourceDbFile, backupTargetPath, expectedSchemaVersion) -> {
            if (sourceDbFile == null || !Files.isRegularFile(sourceDbFile)) {
                throw new IOException("源数据库文件不存在，无法创建迁移前备份：" + sourceDbFile);
            }
            Path normalizedTarget = backupTargetPath.toAbsolutePath().normalize();
            if (Files.isDirectory(normalizedTarget)) {
                throw new IOException("备份目标路径已被同名目录占用，无法写入备份：" + normalizedTarget);
            }
            Path parent = normalizedTarget.getParent();
            if (parent == null || !Files.isDirectory(parent)) {
                throw new IOException("备份目标父目录不存在：" + parent);
            }

            Path tempBackup = normalizedTarget.resolveSibling(normalizedTarget.getFileName() + ".tmp");
            if (Files.isDirectory(tempBackup)) {
                throw new IOException("备份临时路径已被同名目录占用：" + tempBackup);
            }

            try {
                Files.deleteIfExists(tempBackup);

                // 1. Flush WAL frames so source DB and WAL are cleanly synchronized before snapshot
                try (Statement stmt = sourceConn.createStatement()) {
                    stmt.execute("PRAGMA wal_checkpoint(TRUNCATE);");
                }

                // 2. Write standalone transactional consistent snapshot into sibling .tmp file
                String escapedTempPath = tempBackup.toAbsolutePath().normalize().toString().replace("'", "''");
                try (Statement stmt = sourceConn.createStatement()) {
                    stmt.execute("VACUUM INTO '" + escapedTempPath + "'");
                }

                // 3. Verify snapshot independently via read-only connection
                verifyBackupIntegrityAndVersion(tempBackup, expectedSchemaVersion);

                // 4. Atomically promote verified temp snapshot to final backup path
                try {
                    Files.move(tempBackup, normalizedTarget,
                            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tempBackup, normalizedTarget, StandardCopyOption.REPLACE_EXISTING);
                }
                return normalizedTarget;
            } catch (IOException | SQLException | RuntimeException ex) {
                try {
                    Files.deleteIfExists(tempBackup);
                } catch (Exception ignored) {
                    // Best-effort temp cleanup; never touch source DB or pre-existing backup
                }
                throw ex;
            }
        };
    }

    static void verifyBackupIntegrityAndVersion(Path backupFile, int expectedSchemaVersion)
            throws IOException, SQLException {
        if (!Files.isRegularFile(backupFile) || Files.size(backupFile) <= 0L) {
            throw new IOException("备份文件不存在或为空：" + backupFile);
        }
        SQLiteConfig readOnlyConfig = new SQLiteConfig();
        readOnlyConfig.setReadOnly(true);
        String url = "jdbc:sqlite:" + backupFile.toAbsolutePath().normalize();
        try (Connection verifyConn = DriverManager.getConnection(url, readOnlyConfig.toProperties());
             Statement stmt = verifyConn.createStatement()) {
            List<String> checkRows = new ArrayList<>();
            try (ResultSet rs = stmt.executeQuery("PRAGMA integrity_check")) {
                while (rs.next()) {
                    String val = rs.getString(1);
                    if (val != null) {
                        checkRows.add(val.trim());
                    }
                }
            }
            if (checkRows.size() != 1 || !"ok".equalsIgnoreCase(checkRows.get(0))) {
                throw new SQLException("迁移备份完整性校验失败（PRAGMA integrity_check）：" + checkRows);
            }

            try (ResultSet rs = stmt.executeQuery("SELECT COALESCE(MAX(version), 0) FROM schema_version")) {
                int backupVersion = rs.next() ? rs.getInt(1) : 0;
                if (backupVersion != expectedSchemaVersion) {
                    throw new SQLException("迁移备份 schema_version 不一致（期望 V" + expectedSchemaVersion
                            + "，实际 V" + backupVersion + "）");
                }
            }
        }
    }
}
