package com.opsassistant.infrastructure.persistence;

import com.opsassistant.domain.transfer.UploadJobRecord;
import com.opsassistant.domain.transfer.UploadVerificationMethod;
import com.opsassistant.domain.transfer.UploadVerificationStatus;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public class UploadJobRepository {
    private final DatabaseManager dbManager;

    public UploadJobRepository(DatabaseManager dbManager) {
        this.dbManager = dbManager;
    }

    public void save(UploadJobRecord rec) {
        String sql = """
                INSERT INTO upload_job (
                    id, batch_id, server_id, server_name_snapshot, local_path, local_last_modified_ms,
                    remote_directory, final_name, total_bytes, transferred_bytes,
                    temp_remote_path, backup_remote_path, status, verification_status,
                    local_sha256, remote_sha256, verification_method,
                    created_at, started_at, finished_at, error_summary
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(id) DO UPDATE SET
                    batch_id = excluded.batch_id,
                    server_id = excluded.server_id,
                    server_name_snapshot = excluded.server_name_snapshot,
                    local_path = excluded.local_path,
                    local_last_modified_ms = excluded.local_last_modified_ms,
                    remote_directory = excluded.remote_directory,
                    final_name = excluded.final_name,
                    total_bytes = excluded.total_bytes,
                    transferred_bytes = excluded.transferred_bytes,
                    temp_remote_path = excluded.temp_remote_path,
                    backup_remote_path = excluded.backup_remote_path,
                    status = excluded.status,
                    verification_status = excluded.verification_status,
                    local_sha256 = excluded.local_sha256,
                    remote_sha256 = excluded.remote_sha256,
                    verification_method = excluded.verification_method,
                    started_at = excluded.started_at,
                    finished_at = excluded.finished_at,
                    error_summary = excluded.error_summary
                """;
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, rec.id());
            ps.setString(2, rec.batchId());
            ps.setString(3, rec.serverId());
            ps.setString(4, rec.serverNameSnapshot() == null ? "未知服务器" : rec.serverNameSnapshot());
            ps.setString(5, rec.localPath());
            ps.setLong(6, rec.localLastModifiedMs());
            ps.setString(7, rec.remoteDirectory());
            ps.setString(8, rec.finalName());
            ps.setLong(9, rec.totalBytes());
            ps.setLong(10, rec.transferredBytes());
            ps.setString(11, rec.tempRemotePath());
            ps.setString(12, rec.backupRemotePath());
            ps.setString(13, rec.status());
            ps.setString(14, (rec.verificationStatus() == null ? UploadVerificationStatus.NONE : rec.verificationStatus()).name());
            ps.setString(15, rec.localSha256());
            ps.setString(16, rec.remoteSha256());
            ps.setString(17, (rec.verificationMethod() == null ? UploadVerificationMethod.NONE : rec.verificationMethod()).name());
            ps.setString(18, (rec.createdAt() == null ? Instant.now() : rec.createdAt()).toString());
            ps.setString(19, rec.startedAt() == null ? null : rec.startedAt().toString());
            ps.setString(20, rec.finishedAt() == null ? null : rec.finishedAt().toString());
            ps.setString(21, rec.errorSummary());
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("保存上传历史记录失败: " + e.getMessage(), e);
        }
    }

    public List<UploadJobRecord> findRecent(int limit) {
        String sql = "SELECT * FROM upload_job ORDER BY created_at DESC LIMIT ?";
        List<UploadJobRecord> list = new ArrayList<>();
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, Math.max(1, limit));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(mapRow(rs));
                }
            }
            return list;
        } catch (SQLException e) {
            throw new IllegalStateException("读取上传历史记录失败: " + e.getMessage(), e);
        }
    }

    public Optional<UploadJobRecord> findById(String id) {
        String sql = "SELECT * FROM upload_job WHERE id = ?";
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRow(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("查询上传任务失败: " + e.getMessage(), e);
        }
    }

    /**
     * Marks any in-flight tasks left over from an abrupt previous exit as INTERRUPTED (never auto-resumes).
     */
    public int markUnfinishedAsInterruptedOnStartup() {
        String sql = """
                UPDATE upload_job
                SET status = 'INTERRUPTED',
                    finished_at = COALESCE(finished_at, ?),
                    error_summary = CASE
                        WHEN error_summary IS NULL OR error_summary = '' THEN '应用上次异常退出导致传输中断，请连接服务器核查或清理临时文件'
                        ELSE error_summary
                    END
                WHERE status IN ('PENDING', 'CHECKING', 'CONFLICT_WAIT', 'UPLOADING', 'VERIFYING', 'REPLACING')
                """;
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, Instant.now().toString());
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("标记未完成上传任务失败: " + e.getMessage(), e);
        }
    }

    public List<UploadJobRecord> findUnresolvedInterruptedTempJobs() {
        String sql = """
                SELECT * FROM upload_job
                WHERE temp_remote_path IS NOT NULL AND temp_remote_path != ''
                  AND status IN ('INTERRUPTED', 'FAILED', 'CANCELLED')
                ORDER BY created_at DESC
                """;
        List<UploadJobRecord> list = new ArrayList<>();
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                list.add(mapRow(rs));
            }
            return list;
        } catch (SQLException e) {
            throw new IllegalStateException("查询遗留临时文件任务失败: " + e.getMessage(), e);
        }
    }

    public void clearTempRemotePath(String id, String noteSuffix) {
        String sql = """
                UPDATE upload_job
                SET temp_remote_path = NULL,
                    error_summary = CASE
                        WHEN error_summary IS NULL OR error_summary = '' THEN ?
                        ELSE error_summary || '；' || ?
                    END
                WHERE id = ?
                """;
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            String note = noteSuffix == null ? "已清理遗留临时文件" : noteSuffix;
            ps.setString(1, note);
            ps.setString(2, note);
            ps.setString(3, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("更新遗留临时文件记录失败: " + e.getMessage(), e);
        }
    }

    public int deleteOlderThan(Instant cutoff) {
        String sql = "DELETE FROM upload_job WHERE created_at < ?";
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, cutoff.toString());
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("清理过期上传历史失败: " + e.getMessage(), e);
        }
    }

    private UploadJobRecord mapRow(ResultSet rs) throws SQLException {
        return new UploadJobRecord(
                rs.getString("id"),
                rs.getString("batch_id"),
                rs.getString("server_id"),
                rs.getString("server_name_snapshot"),
                rs.getString("local_path"),
                rs.getLong("local_last_modified_ms"),
                rs.getString("remote_directory"),
                rs.getString("final_name"),
                rs.getLong("total_bytes"),
                rs.getLong("transferred_bytes"),
                rs.getString("temp_remote_path"),
                rs.getString("backup_remote_path"),
                rs.getString("status"),
                parseVerificationStatus(rs.getString("verification_status")),
                rs.getString("local_sha256"),
                rs.getString("remote_sha256"),
                parseVerificationMethod(rs.getString("verification_method")),
                parseInstant(rs.getString("created_at")),
                parseInstant(rs.getString("started_at")),
                parseInstant(rs.getString("finished_at")),
                rs.getString("error_summary")
        );
    }

    private UploadVerificationStatus parseVerificationStatus(String raw) {
        if (raw == null || raw.isBlank()) return UploadVerificationStatus.NONE;
        try {
            return UploadVerificationStatus.valueOf(raw);
        } catch (IllegalArgumentException e) {
            return UploadVerificationStatus.NONE;
        }
    }

    private UploadVerificationMethod parseVerificationMethod(String raw) {
        if (raw == null || raw.isBlank()) return UploadVerificationMethod.NONE;
        try {
            return UploadVerificationMethod.valueOf(raw);
        } catch (IllegalArgumentException e) {
            return UploadVerificationMethod.NONE;
        }
    }

    private Instant parseInstant(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return Instant.parse(raw);
        } catch (Exception e) {
            return null;
        }
    }
}
