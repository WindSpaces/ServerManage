package com.opsassistant.infrastructure.persistence;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

public class DatabaseManager {
    private static final Logger log = LoggerFactory.getLogger(DatabaseManager.class);

    private final Path dbFile;
    private final String jdbcUrl;

    public DatabaseManager(Path dbFile) {
        this.dbFile = dbFile;
        this.jdbcUrl = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    }

    public void initialize() {
        try {
            if (dbFile.getParent() != null) {
                Files.createDirectories(dbFile.getParent());
            }
        } catch (IOException e) {
            throw new IllegalStateException("无法创建数据库目录", e);
        }
        try (Connection conn = DriverManager.getConnection(jdbcUrl);
             Statement stmt = conn.createStatement()) {
            stmt.execute("PRAGMA journal_mode = WAL;");
            stmt.execute("PRAGMA synchronous = NORMAL;");
            stmt.execute("PRAGMA temp_store = MEMORY;");
        } catch (SQLException e) {
            log.warn("Failed to configure WAL pragmas: {}", e.getMessage());
        }
        new SchemaMigrator(this).migrate();
        log.info("SQLite database initialized at {}", dbFile.toAbsolutePath());
    }

    public Connection openConnection() throws SQLException {
        Connection conn = DriverManager.getConnection(jdbcUrl);
        try (Statement stmt = conn.createStatement()) {
            stmt.execute("PRAGMA foreign_keys = ON;");
            stmt.execute("PRAGMA busy_timeout = 5000;");
        }
        return conn;
    }

    public Path getDbFile() {
        return dbFile;
    }

    public void wipeAllData() {
        try (Connection conn = openConnection()) {
            conn.setAutoCommit(false);
            try (Statement stmt = conn.createStatement()) {
                stmt.executeUpdate("DELETE FROM rag_missed_query");
                stmt.executeUpdate("DELETE FROM rag_feedback");
                stmt.executeUpdate("DELETE FROM upgrade_task");
                stmt.executeUpdate("DELETE FROM knowledge_revision");
                stmt.executeUpdate("DELETE FROM upload_job");
                stmt.executeUpdate("DELETE FROM knowledge_chunk");
                stmt.executeUpdate("DELETE FROM knowledge_entry");
                stmt.executeUpdate("DELETE FROM server_profile");
                stmt.executeUpdate("DELETE FROM ai_provider_profile");
                stmt.executeUpdate("DELETE FROM app_setting");
                conn.commit();
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("清空本地数据库失败: " + e.getMessage(), e);
        }
    }
}
