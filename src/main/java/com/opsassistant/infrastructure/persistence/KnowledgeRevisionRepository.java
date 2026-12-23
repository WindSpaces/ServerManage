package com.opsassistant.infrastructure.persistence;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opsassistant.domain.knowledge.KnowledgeEntry;
import com.opsassistant.domain.knowledge.KnowledgeRevision;
import com.opsassistant.domain.knowledge.KnowledgeStatus;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public class KnowledgeRevisionRepository {
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};
    private final DatabaseManager dbManager;
    private final ObjectMapper objectMapper;

    public KnowledgeRevisionRepository(DatabaseManager dbManager, ObjectMapper objectMapper) {
        this.dbManager = dbManager;
        this.objectMapper = objectMapper;
    }

    public KnowledgeRevision save(KnowledgeRevision rev) {
        String tagsJson;
        try {
            tagsJson = objectMapper.writeValueAsString(rev.serverTags());
        } catch (Exception e) {
            tagsJson = "[]";
        }
        String sql = """
                INSERT INTO knowledge_revision (
                    id, entry_id, version_number, title, app_name, server_tags, applicable_version,
                    status, content_markdown, notes, change_summary, content_sha256, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(id) DO UPDATE SET
                    change_summary = excluded.change_summary
                """;
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, rev.id());
            ps.setString(2, rev.entryId());
            ps.setInt(3, rev.versionNumber());
            ps.setString(4, rev.title());
            ps.setString(5, rev.appName());
            ps.setString(6, tagsJson);
            ps.setString(7, rev.applicableVersion());
            ps.setString(8, rev.status().name());
            ps.setString(9, rev.contentMarkdown());
            ps.setString(10, rev.notes());
            ps.setString(11, rev.changeSummary());
            ps.setString(12, rev.contentSha256());
            ps.setString(13, (rev.createdAt() == null ? Instant.now() : rev.createdAt()).toString());
            ps.executeUpdate();
            return rev;
        } catch (SQLException e) {
            throw new IllegalStateException("保存知识库修订版本失败: " + e.getMessage(), e);
        }
    }

    public KnowledgeRevision createSnapshotFromEntry(KnowledgeEntry entry, int versionNumber, String changeSummary) {
        KnowledgeRevision rev = new KnowledgeRevision(
                UUID.randomUUID().toString(),
                entry.getId(),
                versionNumber,
                entry.getTitle(),
                entry.getAppName(),
                entry.getServerTags(),
                entry.getApplicableVersion(),
                entry.getStatus(),
                entry.getContentMarkdown(),
                entry.getNotes(),
                changeSummary == null ? "" : changeSummary,
                entry.getContentSha256(),
                Instant.now()
        );
        return save(rev);
    }

    public List<KnowledgeRevision> findByEntryId(String entryId) {
        String sql = "SELECT * FROM knowledge_revision WHERE entry_id = ? ORDER BY version_number DESC";
        List<KnowledgeRevision> list = new ArrayList<>();
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entryId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(mapRow(rs));
                }
            }
            return list;
        } catch (SQLException e) {
            throw new IllegalStateException("查询知识库历史版本失败: " + e.getMessage(), e);
        }
    }

    public List<KnowledgeRevision> findAll() {
        String sql = "SELECT * FROM knowledge_revision ORDER BY entry_id, version_number ASC";
        List<KnowledgeRevision> list = new ArrayList<>();
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                list.add(mapRow(rs));
            }
            return list;
        } catch (SQLException e) {
            throw new IllegalStateException("查询全部知识库修订历史失败: " + e.getMessage(), e);
        }
    }

    public Optional<KnowledgeRevision> findByEntryIdAndVersion(String entryId, int versionNumber) {
        String sql = "SELECT * FROM knowledge_revision WHERE entry_id = ? AND version_number = ? LIMIT 1";
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entryId);
            ps.setInt(2, versionNumber);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRow(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("查询指定版本失败: " + e.getMessage(), e);
        }
    }

    public int findMaxVersionNumber(String entryId) {
        String sql = "SELECT COALESCE(MAX(version_number), 0) FROM knowledge_revision WHERE entry_id = ?";
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entryId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("查询最大版本号失败: " + e.getMessage(), e);
        }
    }

    public int countAll() {
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM knowledge_revision");
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getInt(1) : 0;
        } catch (SQLException e) {
            throw new IllegalStateException("统计修订记录数失败: " + e.getMessage(), e);
        }
    }

    public void replaceAllInTransaction(Connection conn, List<KnowledgeRevision> revisions) throws SQLException {
        try (PreparedStatement del = conn.prepareStatement("DELETE FROM knowledge_revision")) {
            del.executeUpdate();
        }
        if (revisions == null || revisions.isEmpty()) {
            return;
        }
        String sql = """
                INSERT INTO knowledge_revision (
                    id, entry_id, version_number, title, app_name, server_tags, applicable_version,
                    status, content_markdown, notes, change_summary, content_sha256, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (KnowledgeRevision rev : revisions) {
                String tagsJson;
                try {
                    tagsJson = objectMapper.writeValueAsString(rev.serverTags());
                } catch (Exception e) {
                    tagsJson = "[]";
                }
                ps.setString(1, rev.id());
                ps.setString(2, rev.entryId());
                ps.setInt(3, rev.versionNumber());
                ps.setString(4, rev.title());
                ps.setString(5, rev.appName());
                ps.setString(6, tagsJson);
                ps.setString(7, rev.applicableVersion());
                ps.setString(8, rev.status().name());
                ps.setString(9, rev.contentMarkdown());
                ps.setString(10, rev.notes());
                ps.setString(11, rev.changeSummary());
                ps.setString(12, rev.contentSha256());
                ps.setString(13, (rev.createdAt() == null ? Instant.now() : rev.createdAt()).toString());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private KnowledgeRevision mapRow(ResultSet rs) throws SQLException {
        List<String> tags = List.of();
        String tagsJson = rs.getString("server_tags");
        if (tagsJson != null && !tagsJson.isBlank()) {
            try {
                tags = objectMapper.readValue(tagsJson, STRING_LIST_TYPE);
            } catch (Exception ignored) {}
        }
        return new KnowledgeRevision(
                rs.getString("id"),
                rs.getString("entry_id"),
                rs.getInt("version_number"),
                rs.getString("title"),
                rs.getString("app_name"),
                tags,
                rs.getString("applicable_version"),
                KnowledgeStatus.valueOf(rs.getString("status")),
                rs.getString("content_markdown"),
                rs.getString("notes"),
                rs.getString("change_summary"),
                rs.getString("content_sha256"),
                Instant.parse(rs.getString("created_at"))
        );
    }
}
