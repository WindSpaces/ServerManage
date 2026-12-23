package com.opsassistant.infrastructure.persistence;

import com.opsassistant.domain.transfer.HistoryPurgeResult;
import com.opsassistant.domain.transfer.PublishPhase;
import com.opsassistant.domain.transfer.UploadJobRecord;
import com.opsassistant.domain.transfer.UploadVerificationMethod;
import com.opsassistant.domain.transfer.UploadVerificationStatus;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

public class UploadJobRepository {
    private static final String PROTECTED_RECOVERY_WHERE = """
            (
                recovery_required = 1
                OR publish_phase IN ('BACKUP_CREATING', 'BACKUP_READY', 'TARGET_REPLACING', 'NEED_RECOVERY')
                OR (temp_remote_path IS NOT NULL AND temp_remote_path != ''
                    AND status IN ('INTERRUPTED', 'FAILED', 'CANCELLED'))
            )
            """;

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
                    created_at, started_at, finished_at, error_summary,
                    publish_phase, target_existed_before_publish, final_remote_path,
                    recovery_required, recovery_reason, recovery_updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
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
                    error_summary = excluded.error_summary,
                    publish_phase = excluded.publish_phase,
                    target_existed_before_publish = excluded.target_existed_before_publish,
                    final_remote_path = excluded.final_remote_path,
                    recovery_required = excluded.recovery_required,
                    recovery_reason = excluded.recovery_reason,
                    recovery_updated_at = excluded.recovery_updated_at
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
            ps.setString(22, (rec.publishPhase() == null ? PublishPhase.NONE : rec.publishPhase()).name());
            ps.setInt(23, rec.targetExistedBeforePublish() ? 1 : 0);
            ps.setString(24, rec.targetFullPath());
            ps.setInt(25, rec.recoveryRequired() ? 1 : 0);
            ps.setString(26, rec.recoveryReason());
            ps.setString(27, rec.recoveryUpdatedAt() == null ? null : rec.recoveryUpdatedAt().toString());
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
     * Any job that exited while inside publish phases (BACKUP_CREATING / BACKUP_READY / TARGET_REPLACING)
     * is escalated to NEED_RECOVERY with recovery_required = 1 so the user can restore or finalize explicitly.
     */
    public int markUnfinishedAsInterruptedOnStartup() {
        String nowStr = Instant.now().toString();
        String escalatePublishSql = """
                UPDATE upload_job
                SET status = 'INTERRUPTED',
                    publish_phase = 'NEED_RECOVERY',
                    recovery_required = 1,
                    recovery_reason = COALESCE(NULLIF(recovery_reason, ''), '应用在覆盖发布阶段异常退出，旧文件备份仍保留，请连接服务器核查并恢复'),
                    recovery_updated_at = ?,
                    finished_at = COALESCE(finished_at, ?),
                    error_summary = CASE
                        WHEN error_summary IS NULL OR error_summary = '' THEN '发布未完成，旧文件备份仍在，请先恢复'
                        ELSE error_summary
                    END
                WHERE publish_phase IN ('BACKUP_CREATING', 'BACKUP_READY', 'TARGET_REPLACING')
                   OR (status = 'REPLACING' AND backup_remote_path IS NOT NULL AND backup_remote_path != '')
                """;
        String markOtherSql = """
                UPDATE upload_job
                SET status = 'INTERRUPTED',
                    finished_at = COALESCE(finished_at, ?),
                    error_summary = CASE
                        WHEN error_summary IS NULL OR error_summary = '' THEN '应用上次异常退出导致传输中断，请连接服务器核查或清理临时文件'
                        ELSE error_summary
                    END
                WHERE status IN ('PENDING', 'CHECKING', 'CONFLICT_WAIT', 'UPLOADING', 'VERIFYING', 'REPLACING')
                """;
        try (Connection conn = dbManager.openConnection()) {
            int count = 0;
            try (PreparedStatement ps = conn.prepareStatement(escalatePublishSql)) {
                ps.setString(1, nowStr);
                ps.setString(2, nowStr);
                count += ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement(markOtherSql)) {
                ps.setString(1, nowStr);
                count += ps.executeUpdate();
            }
            return count;
        } catch (SQLException e) {
            throw new IllegalStateException("标记未完成上传任务失败: " + e.getMessage(), e);
        }
    }

    /**
     * Returns ALL unresolved jobs requiring user attention (publish recovery OR leftover .part temp files).
     * Never truncated by the normal history display limit or retention window.
     */
    public List<UploadJobRecord> findUnresolvedRecoveryJobs() {
        String sql = "SELECT * FROM upload_job WHERE " + PROTECTED_RECOVERY_WHERE
                + " ORDER BY recovery_required DESC, created_at DESC";
        List<UploadJobRecord> list = new ArrayList<>();
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                list.add(mapRow(rs));
            }
            return list;
        } catch (SQLException e) {
            throw new IllegalStateException("查询未决恢复与遗留临时任务失败: " + e.getMessage(), e);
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

    /**
     * Returns remote backup paths belonging to unresolved recovery plans that MUST NOT be deleted by expired-backup cleanup.
     */
    public Set<String> findProtectedBackupPaths() {
        String sql = """
                SELECT backup_remote_path FROM upload_job
                WHERE backup_remote_path IS NOT NULL AND backup_remote_path != ''
                  AND (recovery_required = 1
                       OR publish_phase IN ('BACKUP_CREATING', 'BACKUP_READY', 'TARGET_REPLACING', 'NEED_RECOVERY'))
                """;
        Set<String> paths = new HashSet<>();
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String p = rs.getString(1);
                if (p != null && !p.isBlank()) {
                    paths.add(p);
                }
            }
            return paths;
        } catch (SQLException e) {
            throw new IllegalStateException("查询受保护恢复备份路径失败: " + e.getMessage(), e);
        }
    }

    public void clearTempRemotePath(String id, String noteSuffix) {
        String sql = """
                UPDATE upload_job
                SET temp_remote_path = NULL,
                    recovery_updated_at = ?,
                    error_summary = CASE
                        WHEN error_summary IS NULL OR error_summary = '' THEN ?
                        ELSE error_summary || '；' || ?
                    END
                WHERE id = ?
                """;
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            String note = noteSuffix == null ? "已清理遗留临时文件" : noteSuffix;
            ps.setString(1, Instant.now().toString());
            ps.setString(2, note);
            ps.setString(3, note);
            ps.setString(4, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("更新遗留临时文件记录失败: " + e.getMessage(), e);
        }
    }

    public void markRecoveryResolved(String id,
                                     String finalStatus,
                                     PublishPhase finalPhase,
                                     String resolutionNote,
                                     boolean clearTemp,
                                     boolean clearBackup) {
        String sql = """
                UPDATE upload_job
                SET status = COALESCE(?, status),
                    publish_phase = ?,
                    recovery_required = 0,
                    recovery_reason = ?,
                    recovery_updated_at = ?,
                    temp_remote_path = CASE WHEN ? = 1 THEN NULL ELSE temp_remote_path END,
                    backup_remote_path = CASE WHEN ? = 1 THEN NULL ELSE backup_remote_path END,
                    error_summary = CASE
                        WHEN error_summary IS NULL OR error_summary = '' THEN ?
                        ELSE error_summary || '；' || ?
                    END
                WHERE id = ?
                """;
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            String note = resolutionNote == null ? "已完成恢复处理" : resolutionNote;
            ps.setString(1, finalStatus);
            ps.setString(2, (finalPhase == null ? PublishPhase.COMPLETED : finalPhase).name());
            ps.setString(3, note);
            ps.setString(4, Instant.now().toString());
            ps.setInt(5, clearTemp ? 1 : 0);
            ps.setInt(6, clearBackup ? 1 : 0);
            ps.setString(7, note);
            ps.setString(8, note);
            ps.setString(9, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("更新发布恢复状态失败: " + e.getMessage(), e);
        }
    }

    public int deleteOlderThan(Instant cutoff) {
        return deleteOlderThanWithReport(cutoff).deletedCount();
    }

    /**
     * Purges expired history rows while strictly preserving any row with unresolved recovery plans or leftover temp files.
     */
    public HistoryPurgeResult deleteOlderThanWithReport(Instant cutoff) {
        String countProtectedSql = "SELECT COUNT(*) FROM upload_job WHERE created_at < ? AND " + PROTECTED_RECOVERY_WHERE;
        String deleteSql = "DELETE FROM upload_job WHERE created_at < ? AND NOT " + PROTECTED_RECOVERY_WHERE;
        try (Connection conn = dbManager.openConnection()) {
            int protectedCount = 0;
            try (PreparedStatement ps = conn.prepareStatement(countProtectedSql)) {
                ps.setString(1, cutoff.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        protectedCount = rs.getInt(1);
                    }
                }
            }
            int deleted;
            try (PreparedStatement ps = conn.prepareStatement(deleteSql)) {
                ps.setString(1, cutoff.toString());
                deleted = ps.executeUpdate();
            }
            return new HistoryPurgeResult(deleted, protectedCount);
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
                rs.getString("error_summary"),
                parsePublishPhase(rs.getString("publish_phase")),
                rs.getInt("target_existed_before_publish") != 0,
                rs.getString("final_remote_path"),
                rs.getInt("recovery_required") != 0,
                rs.getString("recovery_reason"),
                parseInstant(rs.getString("recovery_updated_at"))
        );
    }

    private PublishPhase parsePublishPhase(String raw) {
        if (raw == null || raw.isBlank()) return PublishPhase.NONE;
        try {
            return PublishPhase.valueOf(raw);
        } catch (IllegalArgumentException e) {
            return PublishPhase.NONE;
        }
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
