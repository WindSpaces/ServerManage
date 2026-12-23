package com.opsassistant.infrastructure.persistence;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

public class SchemaMigrator {
    private static final Logger log = LoggerFactory.getLogger(SchemaMigrator.class);

    private record Migration(int version, String description, String resourcePath) {}

    private static final List<Migration> MIGRATIONS = List.of(
            new Migration(1, "Initial schema", "/db/migration/V1__init.sql"),
            new Migration(2, "Upload job history and recovery", "/db/migration/V2__upload_history.sql"),
            new Migration(3, "Recoverable overwrite publish plan", "/db/migration/V3__recoverable_publish_plan.sql"),
            new Migration(4, "Upgrade tasks, KB governance and RAG feedback", "/db/migration/V4__upgrade_tasks_and_kb_governance.sql")
    );

    private final DatabaseManager dbManager;
    private final DatabaseBackupStrategy backupStrategy;

    public SchemaMigrator(DatabaseManager dbManager) {
        this(dbManager, DatabaseBackupStrategy.defaultSqliteStrategy());
    }

    public SchemaMigrator(DatabaseManager dbManager, DatabaseBackupStrategy backupStrategy) {
        this.dbManager = Objects.requireNonNull(dbManager, "dbManager");
        this.backupStrategy = Objects.requireNonNull(backupStrategy, "backupStrategy");
    }

    public void migrate() {
        try (Connection conn = dbManager.openConnection()) {
            int currentVersion = readCurrentVersionWithoutWriting(conn);
            List<Migration> pending = MIGRATIONS.stream()
                    .filter(m -> m.version() > currentVersion)
                    .toList();
            if (pending.isEmpty()) {
                return;
            }
            if (currentVersion > 0) {
                // Mandatory precondition: backup MUST succeed & pass integrity check before ANY DDL runs
                int firstPendingVersion = pending.get(0).version();
                backupDatabaseOrAbort(conn, currentVersion, firstPendingVersion);
            }
            ensureVersionTable(conn);
            for (Migration m : pending) {
                applyMigration(conn, m);
            }
        } catch (IllegalStateException e) {
            throw e;
        } catch (SQLException | IOException e) {
            throw new IllegalStateException("数据库迁移失败: " + e.getMessage(), e);
        }
    }

    private void backupDatabaseOrAbort(Connection conn, int currentVersion, int nextVersion) {
        Path dbFile = dbManager.getDbFile();
        if (dbFile == null) {
            throw new IllegalStateException("数据库迁移前备份失败：未配置数据库路径，已中止迁移，原数据库未做任何修改。");
        }
        Path backupTarget = dbFile.resolveSibling(dbFile.getFileName() + ".pre-v" + nextVersion + ".bak");
        try {
            Path verified = backupStrategy.createVerifiedBackup(conn, dbFile, backupTarget, currentVersion);
            log.info("Created verified consistent pre-migration database backup: {}", verified.getFileName());
        } catch (Exception e) {
            throw new IllegalStateException(
                    "数据库迁移前一致性备份失败，已中止迁移，原数据库未做任何修改（目标备份：" + backupTarget
                            + "）：" + e.getMessage(), e);
        }
    }

    private int readCurrentVersionWithoutWriting(Connection conn) throws SQLException {
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(
                     "SELECT name FROM sqlite_master WHERE type='table' AND name='schema_version'")) {
            if (!rs.next()) {
                return 0;
            }
        }
        return getCurrentVersion(conn);
    }

    private void ensureVersionTable(Connection conn) throws SQLException {
        try (Statement stmt = conn.createStatement()) {
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS schema_version (
                        version INTEGER PRIMARY KEY,
                        description TEXT NOT NULL,
                        applied_at TEXT NOT NULL
                    )
                    """);
        }
    }

    public int getCurrentVersion(Connection conn) throws SQLException {
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT COALESCE(MAX(version), 0) FROM schema_version")) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    private void applyMigration(Connection conn, Migration migration) throws SQLException, IOException {
        String sql = readResource(migration.resourcePath());
        conn.setAutoCommit(false);
        try {
            for (String statement : splitSqlStatements(sql)) {
                if (!statement.isBlank()) {
                    try (Statement stmt = conn.createStatement()) {
                        stmt.execute(statement);
                    }
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO schema_version(version, description, applied_at) VALUES (?, ?, ?)")) {
                ps.setInt(1, migration.version());
                ps.setString(2, migration.description());
                ps.setString(3, Instant.now().toString());
                ps.executeUpdate();
            }
            conn.commit();
            log.info("Applied DB migration V{}: {}", migration.version(), migration.description());
        } catch (SQLException e) {
            conn.rollback();
            throw e;
        } finally {
            conn.setAutoCommit(true);
        }
    }

    private String readResource(String path) throws IOException {
        try (InputStream in = getClass().getResourceAsStream(path)) {
            if (in == null) {
                throw new IOException("Migration resource not found: " + path);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private List<String> splitSqlStatements(String sql) {
        StringBuilder cleaned = new StringBuilder();
        for (String line : sql.split("\\R")) {
            String trimmed = line.trim();
            if (!trimmed.startsWith("--")) {
                cleaned.append(line).append('\n');
            }
        }
        return List.of(cleaned.toString().split(";"));
    }
}
