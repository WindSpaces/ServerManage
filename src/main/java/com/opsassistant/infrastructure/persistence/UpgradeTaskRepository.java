package com.opsassistant.infrastructure.persistence;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opsassistant.domain.knowledge.KnowledgeStatus;
import com.opsassistant.domain.upgrade.UpgradeChecklistItem;
import com.opsassistant.domain.upgrade.UpgradeTask;
import com.opsassistant.domain.upgrade.UpgradeTaskStatus;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public class UpgradeTaskRepository {
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<UpgradeChecklistItem>> CHECKLIST_TYPE = new TypeReference<>() {};

    private final DatabaseManager dbManager;
    private final ObjectMapper objectMapper;

    public UpgradeTaskRepository(DatabaseManager dbManager, ObjectMapper objectMapper) {
        this.dbManager = dbManager;
        this.objectMapper = objectMapper;
    }

    public void save(UpgradeTask task) {
        Instant now = Instant.now();
        if (task.getCreatedAt() == null) task.setCreatedAt(now);
        task.setUpdatedAt(now);

        String sql = """
                INSERT INTO upgrade_task (
                    id, manual_id, manual_title_snapshot, manual_version, manual_status_snapshot,
                    manual_snapshot, manual_snapshot_at, server_id, server_name_snapshot, server_tags_snapshot,
                    app_name, source_version, target_version, remote_directory,
                    local_files_json, upload_job_ids_json, checklist_json, rollback_notes,
                    operator_name, status, failure_reason, notes, evidence_paths_json,
                    manually_verified, created_at, updated_at, completed_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(id) DO UPDATE SET
                    manual_id = excluded.manual_id,
                    manual_title_snapshot = excluded.manual_title_snapshot,
                    manual_version = excluded.manual_version,
                    manual_status_snapshot = excluded.manual_status_snapshot,
                    manual_snapshot = excluded.manual_snapshot,
                    manual_snapshot_at = excluded.manual_snapshot_at,
                    server_id = excluded.server_id,
                    server_name_snapshot = excluded.server_name_snapshot,
                    server_tags_snapshot = excluded.server_tags_snapshot,
                    app_name = excluded.app_name,
                    source_version = excluded.source_version,
                    target_version = excluded.target_version,
                    remote_directory = excluded.remote_directory,
                    local_files_json = excluded.local_files_json,
                    upload_job_ids_json = excluded.upload_job_ids_json,
                    checklist_json = excluded.checklist_json,
                    rollback_notes = excluded.rollback_notes,
                    operator_name = excluded.operator_name,
                    status = excluded.status,
                    failure_reason = excluded.failure_reason,
                    notes = excluded.notes,
                    evidence_paths_json = excluded.evidence_paths_json,
                    manually_verified = excluded.manually_verified,
                    updated_at = excluded.updated_at,
                    completed_at = excluded.completed_at
                """;
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, task.getId());
            ps.setString(2, task.getManualId());
            ps.setString(3, task.getManualTitleSnapshot());
            ps.setInt(4, task.getManualVersion());
            ps.setString(5, task.getManualStatusSnapshot().name());
            ps.setString(6, task.getManualSnapshot());
            ps.setString(7, task.getManualSnapshotAt() == null ? null : task.getManualSnapshotAt().toString());
            ps.setString(8, task.getServerId());
            ps.setString(9, task.getServerNameSnapshot());
            ps.setString(10, toJson(task.getServerTagsSnapshot()));
            ps.setString(11, task.getAppName());
            ps.setString(12, task.getSourceVersion());
            ps.setString(13, task.getTargetVersion());
            ps.setString(14, task.getRemoteDirectory());
            ps.setString(15, toJson(task.getLocalFiles()));
            ps.setString(16, toJson(task.getUploadJobIds()));
            ps.setString(17, toJson(task.getChecklistItems()));
            ps.setString(18, task.getRollbackNotes());
            ps.setString(19, task.getOperatorName());
            ps.setString(20, task.getStatus().name());
            ps.setString(21, task.getFailureReason());
            ps.setString(22, task.getNotes());
            ps.setString(23, toJson(task.getEvidencePaths()));
            ps.setInt(24, task.isManuallyVerified() ? 1 : 0);
            ps.setString(25, task.getCreatedAt().toString());
            ps.setString(26, task.getUpdatedAt().toString());
            ps.setString(27, task.getCompletedAt() == null ? null : task.getCompletedAt().toString());
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("保存升级任务失败: " + e.getMessage(), e);
        }
    }

    public List<UpgradeTask> findAll() {
        String sql = "SELECT * FROM upgrade_task ORDER BY updated_at DESC";
        List<UpgradeTask> out = new ArrayList<>();
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(mapRow(rs));
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("查询升级任务失败: " + e.getMessage(), e);
        }
    }

    public Optional<UpgradeTask> findById(String id) {
        String sql = "SELECT * FROM upgrade_task WHERE id = ?";
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRow(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("查询升级任务失败: " + e.getMessage(), e);
        }
    }

    public void deleteById(String id) {
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement("DELETE FROM upgrade_task WHERE id = ?")) {
            ps.setString(1, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("删除升级任务失败: " + e.getMessage(), e);
        }
    }

    private UpgradeTask mapRow(ResultSet rs) throws SQLException {
        UpgradeTask t = new UpgradeTask();
        t.setId(rs.getString("id"));
        t.setManualId(rs.getString("manual_id"));
        t.setManualTitleSnapshot(rs.getString("manual_title_snapshot"));
        t.setManualVersion(rs.getInt("manual_version"));
        t.setManualStatusSnapshot(parseKnowledgeStatus(rs.getString("manual_status_snapshot")));
        t.setManualSnapshot(rs.getString("manual_snapshot"));
        t.setManualSnapshotAt(parseInstant(rs.getString("manual_snapshot_at")));
        t.setServerId(rs.getString("server_id"));
        t.setServerNameSnapshot(rs.getString("server_name_snapshot"));
        t.setServerTagsSnapshot(fromJson(rs.getString("server_tags_snapshot"), STRING_LIST_TYPE));
        t.setAppName(rs.getString("app_name"));
        t.setSourceVersion(rs.getString("source_version"));
        t.setTargetVersion(rs.getString("target_version"));
        t.setRemoteDirectory(rs.getString("remote_directory"));
        t.setLocalFiles(fromJson(rs.getString("local_files_json"), STRING_LIST_TYPE));
        t.setUploadJobIds(fromJson(rs.getString("upload_job_ids_json"), STRING_LIST_TYPE));
        t.setChecklistItems(fromJson(rs.getString("checklist_json"), CHECKLIST_TYPE));
        t.setRollbackNotes(rs.getString("rollback_notes"));
        t.setOperatorName(rs.getString("operator_name"));
        t.setStatus(parseTaskStatus(rs.getString("status")));
        t.setFailureReason(rs.getString("failure_reason"));
        t.setNotes(rs.getString("notes"));
        t.setEvidencePaths(fromJson(rs.getString("evidence_paths_json"), STRING_LIST_TYPE));
        t.setManuallyVerified(rs.getInt("manually_verified") != 0);
        t.setCreatedAt(parseInstant(rs.getString("created_at")));
        t.setUpdatedAt(parseInstant(rs.getString("updated_at")));
        t.setCompletedAt(parseInstant(rs.getString("completed_at")));
        return t;
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value == null ? List.of() : value);
        } catch (Exception e) {
            return "[]";
        }
    }

    private <T> List<T> fromJson(String json, TypeReference<List<T>> type) {
        if (json == null || json.isBlank()) return List.of();
        try {
            List<T> parsed = objectMapper.readValue(json, type);
            return parsed == null ? List.of() : parsed;
        } catch (Exception e) {
            return List.of();
        }
    }

    private KnowledgeStatus parseKnowledgeStatus(String raw) {
        try { return KnowledgeStatus.valueOf(raw); } catch (Exception e) { return KnowledgeStatus.DRAFT; }
    }

    private UpgradeTaskStatus parseTaskStatus(String raw) {
        try { return UpgradeTaskStatus.valueOf(raw); } catch (Exception e) { return UpgradeTaskStatus.IN_PROGRESS; }
    }

    private Instant parseInstant(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try { return Instant.parse(raw); } catch (Exception e) { return null; }
    }
}
