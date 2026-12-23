package com.opsassistant.infrastructure.persistence;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opsassistant.domain.knowledge.KnowledgeChunk;
import com.opsassistant.domain.knowledge.KnowledgeEntry;
import com.opsassistant.domain.knowledge.KnowledgeSource;
import com.opsassistant.domain.knowledge.KnowledgeStatus;
import com.opsassistant.infrastructure.rag.VectorCodec;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public class KnowledgeRepository {
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};
    private final DatabaseManager dbManager;
    private final ObjectMapper objectMapper;

    public KnowledgeRepository(DatabaseManager dbManager, ObjectMapper objectMapper) {
        this.dbManager = dbManager;
        this.objectMapper = objectMapper;
    }

    public List<KnowledgeEntry> findAllEntries() {
        String sql = "SELECT * FROM knowledge_entry ORDER BY updated_at DESC";
        List<KnowledgeEntry> result = new ArrayList<>();
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                result.add(mapEntry(rs));
            }
            return result;
        } catch (SQLException e) {
            throw new IllegalStateException("查询知识库条目失败: " + e.getMessage(), e);
        }
    }

    public Optional<KnowledgeEntry> findEntryById(String id) {
        String sql = "SELECT * FROM knowledge_entry WHERE id = ?";
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapEntry(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("查询知识库条目失败: " + e.getMessage(), e);
        }
    }

    /**
     * Atomically saves the knowledge entry and replaces all its chunks in a single transaction.
     */
    public void saveEntryWithChunks(KnowledgeEntry entry, List<KnowledgeChunk> chunks) {
        Instant now = Instant.now();
        if (entry.getCreatedAt() == null) {
            entry.setCreatedAt(now);
        }
        entry.setUpdatedAt(now);

        String tagsJson;
        try {
            tagsJson = objectMapper.writeValueAsString(entry.getServerTags());
        } catch (Exception e) {
            tagsJson = "[]";
        }

        String upsertEntrySql = """
                INSERT INTO knowledge_entry (
                    id, title, app_name, server_tags, applicable_version, status,
                    content_markdown, source, notes, created_at, updated_at, last_verified_at,
                    review_due_at, review_interval_days, content_sha256, current_version
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(id) DO UPDATE SET
                    title = excluded.title,
                    app_name = excluded.app_name,
                    server_tags = excluded.server_tags,
                    applicable_version = excluded.applicable_version,
                    status = excluded.status,
                    content_markdown = excluded.content_markdown,
                    source = excluded.source,
                    notes = excluded.notes,
                    updated_at = excluded.updated_at,
                    last_verified_at = excluded.last_verified_at,
                    review_due_at = excluded.review_due_at,
                    review_interval_days = excluded.review_interval_days,
                    content_sha256 = excluded.content_sha256,
                    current_version = excluded.current_version
                """;
        String deleteChunksSql = "DELETE FROM knowledge_chunk WHERE entry_id = ?";
        String insertChunkSql = """
                INSERT INTO knowledge_chunk (
                    id, entry_id, chunk_index, section_title, content, char_offset,
                    embedding_blob, embedding_provider_id, embedding_model, embedding_dim, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;

        try (Connection conn = dbManager.openConnection()) {
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement ps = conn.prepareStatement(upsertEntrySql)) {
                    ps.setString(1, entry.getId());
                    ps.setString(2, entry.getTitle());
                    ps.setString(3, entry.getAppName());
                    ps.setString(4, tagsJson);
                    ps.setString(5, entry.getApplicableVersion());
                    ps.setString(6, entry.getStatus().name());
                    ps.setString(7, entry.getContentMarkdown());
                    ps.setString(8, entry.getSource().name());
                    ps.setString(9, entry.getNotes());
                    ps.setString(10, entry.getCreatedAt().toString());
                    ps.setString(11, entry.getUpdatedAt().toString());
                    if (entry.getLastVerifiedAt() != null) {
                        ps.setString(12, entry.getLastVerifiedAt().toString());
                    } else {
                        ps.setNull(12, Types.VARCHAR);
                    }
                    if (entry.getReviewDueAt() != null) {
                        ps.setString(13, entry.getReviewDueAt().toString());
                    } else {
                        ps.setNull(13, Types.VARCHAR);
                    }
                    if (entry.getReviewIntervalDays() != null) {
                        ps.setInt(14, entry.getReviewIntervalDays());
                    } else {
                        ps.setNull(14, Types.INTEGER);
                    }
                    ps.setString(15, entry.getContentSha256());
                    ps.setInt(16, Math.max(1, entry.getCurrentVersion()));
                    ps.executeUpdate();
                }

                try (PreparedStatement del = conn.prepareStatement(deleteChunksSql)) {
                    del.setString(1, entry.getId());
                    del.executeUpdate();
                }

                if (chunks != null && !chunks.isEmpty()) {
                    try (PreparedStatement ins = conn.prepareStatement(insertChunkSql)) {
                        for (KnowledgeChunk chunk : chunks) {
                            bindChunk(ins, entry.getId(), chunk, now);
                            ins.addBatch();
                        }
                        ins.executeBatch();
                    }
                }
                conn.commit();
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("保存知识条目与索引失败: " + e.getMessage(), e);
        }
    }

    public void replaceChunksForEntry(String entryId, List<KnowledgeChunk> chunks) {
        Instant now = Instant.now();
        String deleteChunksSql = "DELETE FROM knowledge_chunk WHERE entry_id = ?";
        String insertChunkSql = """
                INSERT INTO knowledge_chunk (
                    id, entry_id, chunk_index, section_title, content, char_offset,
                    embedding_blob, embedding_provider_id, embedding_model, embedding_dim, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (Connection conn = dbManager.openConnection()) {
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement del = conn.prepareStatement(deleteChunksSql)) {
                    del.setString(1, entryId);
                    del.executeUpdate();
                }
                if (chunks != null && !chunks.isEmpty()) {
                    try (PreparedStatement ins = conn.prepareStatement(insertChunkSql)) {
                        for (KnowledgeChunk chunk : chunks) {
                            bindChunk(ins, entryId, chunk, now);
                            ins.addBatch();
                        }
                        ins.executeBatch();
                    }
                }
                conn.commit();
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("更新知识分块失败: " + e.getMessage(), e);
        }
    }

    public void deleteEntryById(String id) {
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement("DELETE FROM knowledge_entry WHERE id = ?")) {
            ps.setString(1, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("删除知识条目失败: " + e.getMessage(), e);
        }
    }

    public void replaceAllEntriesAndChunksInTransaction(Connection conn,
                                                        List<KnowledgeEntry> entries,
                                                        java.util.Map<String, List<KnowledgeChunk>> chunksByEntry) throws SQLException {
        Instant now = Instant.now();
        try (PreparedStatement delChunks = conn.prepareStatement("DELETE FROM knowledge_chunk");
             PreparedStatement delEntries = conn.prepareStatement("DELETE FROM knowledge_entry")) {
            delChunks.executeUpdate();
            delEntries.executeUpdate();
        }
        String insertEntrySql = """
                INSERT INTO knowledge_entry (
                    id, title, app_name, server_tags, applicable_version, status,
                    content_markdown, source, notes, created_at, updated_at, last_verified_at,
                    review_due_at, review_interval_days, content_sha256, current_version
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        String insertChunkSql = """
                INSERT INTO knowledge_chunk (
                    id, entry_id, chunk_index, section_title, content, char_offset,
                    embedding_blob, embedding_provider_id, embedding_model, embedding_dim, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        if (entries != null && !entries.isEmpty()) {
            try (PreparedStatement ps = conn.prepareStatement(insertEntrySql);
                 PreparedStatement chunkPs = conn.prepareStatement(insertChunkSql)) {
                for (KnowledgeEntry entry : entries) {
                    String tagsJson;
                    try {
                        tagsJson = objectMapper.writeValueAsString(entry.getServerTags());
                    } catch (Exception e) {
                        tagsJson = "[]";
                    }
                    ps.setString(1, entry.getId());
                    ps.setString(2, entry.getTitle());
                    ps.setString(3, entry.getAppName());
                    ps.setString(4, tagsJson);
                    ps.setString(5, entry.getApplicableVersion() == null ? "" : entry.getApplicableVersion());
                    ps.setString(6, entry.getStatus().name());
                    ps.setString(7, entry.getContentMarkdown() == null ? "" : entry.getContentMarkdown());
                    ps.setString(8, entry.getSource().name());
                    ps.setString(9, entry.getNotes() == null ? "" : entry.getNotes());
                    ps.setString(10, (entry.getCreatedAt() == null ? now : entry.getCreatedAt()).toString());
                    ps.setString(11, (entry.getUpdatedAt() == null ? now : entry.getUpdatedAt()).toString());
                    if (entry.getLastVerifiedAt() != null) {
                        ps.setString(12, entry.getLastVerifiedAt().toString());
                    } else {
                        ps.setNull(12, Types.VARCHAR);
                    }
                    if (entry.getReviewDueAt() != null) {
                        ps.setString(13, entry.getReviewDueAt().toString());
                    } else {
                        ps.setNull(13, Types.VARCHAR);
                    }
                    if (entry.getReviewIntervalDays() != null) {
                        ps.setInt(14, entry.getReviewIntervalDays());
                    } else {
                        ps.setNull(14, Types.INTEGER);
                    }
                    ps.setString(15, entry.getContentSha256());
                    ps.setInt(16, Math.max(1, entry.getCurrentVersion()));
                    ps.addBatch();

                    List<KnowledgeChunk> entryChunks = chunksByEntry == null ? null : chunksByEntry.get(entry.getId());
                    if (entryChunks != null) {
                        for (KnowledgeChunk chunk : entryChunks) {
                            bindChunk(chunkPs, entry.getId(), chunk, now);
                            chunkPs.addBatch();
                        }
                    }
                }
                ps.executeBatch();
                chunkPs.executeBatch();
            }
        }
    }

    public List<KnowledgeChunk> findAllChunks() {
        String sql = "SELECT * FROM knowledge_chunk ORDER BY entry_id, chunk_index ASC";
        List<KnowledgeChunk> result = new ArrayList<>();
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                result.add(mapChunk(rs));
            }
            return result;
        } catch (SQLException e) {
            throw new IllegalStateException("查询知识分块失败: " + e.getMessage(), e);
        }
    }

    public List<KnowledgeChunk> findChunksByEntryId(String entryId) {
        String sql = "SELECT * FROM knowledge_chunk WHERE entry_id = ? ORDER BY chunk_index ASC";
        List<KnowledgeChunk> result = new ArrayList<>();
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entryId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(mapChunk(rs));
                }
            }
            return result;
        } catch (SQLException e) {
            throw new IllegalStateException("查询知识分块失败: " + e.getMessage(), e);
        }
    }

    /**
     * Lightweight SQL-only check for index mismatch without deserializing any embedding BLOBs.
     */
    public boolean hasUnindexedOrMismatchedChunks(String activeProviderId, String activeModel) {
        String activeEntriesSql = "SELECT 1 FROM knowledge_entry WHERE status <> 'ARCHIVED' LIMIT 1";
        String anyChunkSql = """
                SELECT 1 FROM knowledge_chunk c
                JOIN knowledge_entry e ON e.id = c.entry_id
                WHERE e.status <> 'ARCHIVED' LIMIT 1
                """;
        String mismatchSql = """
                SELECT 1 FROM knowledge_chunk c
                JOIN knowledge_entry e ON e.id = c.entry_id
                WHERE e.status <> 'ARCHIVED'
                  AND (c.embedding_blob IS NULL
                       OR c.embedding_provider_id IS NULL OR c.embedding_provider_id <> ?
                       OR c.embedding_model IS NULL OR c.embedding_model <> ?)
                LIMIT 1
                """;
        try (Connection conn = dbManager.openConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(activeEntriesSql);
                 ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return false;
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(anyChunkSql);
                 ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return true;
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(mismatchSql)) {
                ps.setString(1, activeProviderId);
                ps.setString(2, activeModel);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("检查向量索引状态失败: " + e.getMessage(), e);
        }
    }

    private void bindChunk(PreparedStatement ins, String entryId, KnowledgeChunk chunk, Instant now) throws SQLException {
        ins.setString(1, chunk.getId());
        ins.setString(2, entryId);
        ins.setInt(3, chunk.getChunkIndex());
        ins.setString(4, chunk.getSectionTitle() == null ? "" : chunk.getSectionTitle());
        ins.setString(5, chunk.getContent());
        ins.setInt(6, chunk.getCharOffset());
        byte[] blob = VectorCodec.encode(chunk.getEmbedding());
        if (blob != null) {
            ins.setBytes(7, blob);
        } else {
            ins.setNull(7, Types.BLOB);
        }
        if (chunk.getEmbeddingProviderId() != null) {
            ins.setString(8, chunk.getEmbeddingProviderId());
        } else {
            ins.setNull(8, Types.VARCHAR);
        }
        if (chunk.getEmbeddingModel() != null) {
            ins.setString(9, chunk.getEmbeddingModel());
        } else {
            ins.setNull(9, Types.VARCHAR);
        }
        if (chunk.getEmbeddingDim() != null) {
            ins.setInt(10, chunk.getEmbeddingDim());
        } else {
            ins.setNull(10, Types.INTEGER);
        }
        ins.setString(11, (chunk.getUpdatedAt() != null ? chunk.getUpdatedAt() : now).toString());
    }

    private KnowledgeEntry mapEntry(ResultSet rs) throws SQLException {
        KnowledgeEntry e = new KnowledgeEntry();
        e.setId(rs.getString("id"));
        e.setTitle(rs.getString("title"));
        e.setAppName(rs.getString("app_name"));
        String tagsJson = rs.getString("server_tags");
        if (tagsJson != null && !tagsJson.isBlank()) {
            try {
                e.setServerTags(objectMapper.readValue(tagsJson, STRING_LIST_TYPE));
            } catch (Exception ignored) {
                e.setServerTags(List.of());
            }
        }
        e.setApplicableVersion(rs.getString("applicable_version"));
        e.setStatus(KnowledgeStatus.valueOf(rs.getString("status")));
        e.setContentMarkdown(rs.getString("content_markdown"));
        e.setSource(KnowledgeSource.valueOf(rs.getString("source")));
        e.setNotes(rs.getString("notes"));
        e.setCreatedAt(Instant.parse(rs.getString("created_at")));
        e.setUpdatedAt(Instant.parse(rs.getString("updated_at")));
        String verified = rs.getString("last_verified_at");
        if (verified != null && !verified.isBlank()) {
            e.setLastVerifiedAt(Instant.parse(verified));
        }
        String reviewDue = rs.getString("review_due_at");
        if (reviewDue != null && !reviewDue.isBlank()) {
            e.setReviewDueAt(Instant.parse(reviewDue));
        }
        int intervalDays = rs.getInt("review_interval_days");
        e.setReviewIntervalDays(rs.wasNull() ? null : intervalDays);
        String sha = rs.getString("content_sha256");
        e.setContentSha256(sha == null ? "" : sha);
        int ver = rs.getInt("current_version");
        e.setCurrentVersion(rs.wasNull() || ver < 1 ? 1 : ver);
        return e;
    }

    private KnowledgeChunk mapChunk(ResultSet rs) throws SQLException {
        KnowledgeChunk c = new KnowledgeChunk();
        c.setId(rs.getString("id"));
        c.setEntryId(rs.getString("entry_id"));
        c.setChunkIndex(rs.getInt("chunk_index"));
        c.setSectionTitle(rs.getString("section_title"));
        c.setContent(rs.getString("content"));
        c.setCharOffset(rs.getInt("char_offset"));
        byte[] blob = rs.getBytes("embedding_blob");
        c.setEmbedding(VectorCodec.decode(blob));
        c.setEmbeddingProviderId(rs.getString("embedding_provider_id"));
        c.setEmbeddingModel(rs.getString("embedding_model"));
        int dim = rs.getInt("embedding_dim");
        c.setEmbeddingDim(rs.wasNull() ? null : dim);
        c.setUpdatedAt(Instant.parse(rs.getString("updated_at")));
        return c;
    }
}
