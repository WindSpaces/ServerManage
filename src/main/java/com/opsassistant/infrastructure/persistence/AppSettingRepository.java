package com.opsassistant.infrastructure.persistence;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;

public class AppSettingRepository {
    public static final String KEY_ACTIVE_CHAT_PROVIDER = "active_chat_provider_id";
    public static final String KEY_ACTIVE_EMBEDDING_PROVIDER = "active_embedding_provider_id";
    public static final String KEY_RAG_TOP_K = "rag_top_k";
    public static final String KEY_UI_THEME = "ui_theme";
    public static final String KEY_WALLPAPER_CONFIG = "wallpaper_config";
    public static final String KEY_UI_APPEARANCE_MODE = "ui_appearance_mode";
    public static final String KEY_KB_SPLIT_DIVIDER = "kb_split_divider";
    public static final String KEY_AUTO_RECONNECT_ENABLED = "auto_reconnect_enabled";
    public static final String KEY_BACKUP_RETENTION_DAYS = "backup_retention_days";
    public static final String KEY_UPLOAD_VERIFY_SHA256 = "upload_verify_sha256";
    public static final String KEY_UPLOAD_ALLOW_READONLY_HASH_CMD = "upload_allow_readonly_hash_cmd";
    public static final String KEY_UPLOAD_HISTORY_RETENTION_DAYS = "upload_history_retention_days";
    public static final String KEY_DIR_UPLOAD_EXCLUDES = "dir_upload_excludes";

    private final DatabaseManager dbManager;

    public AppSettingRepository(DatabaseManager dbManager) {
        this.dbManager = dbManager;
    }

    public Optional<String> get(String key) {
        String sql = "SELECT value FROM app_setting WHERE key = ?";
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.ofNullable(rs.getString("value")) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取应用设置失败: " + e.getMessage(), e);
        }
    }

    public void set(String key, String value) {
        if (value == null) {
            delete(key);
            return;
        }
        String sql = """
                INSERT INTO app_setting(key, value) VALUES (?, ?)
                ON CONFLICT(key) DO UPDATE SET value = excluded.value
                """;
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, key);
            ps.setString(2, value);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("保存应用设置失败: " + e.getMessage(), e);
        }
    }

    public void delete(String key) {
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement("DELETE FROM app_setting WHERE key = ?")) {
            ps.setString(1, key);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("删除应用设置失败: " + e.getMessage(), e);
        }
    }

    public int getInt(String key, int defaultValue) {
        return get(key).map(v -> {
            try {
                return Integer.parseInt(v);
            } catch (NumberFormatException e) {
                return defaultValue;
            }
        }).orElse(defaultValue);
    }
}
