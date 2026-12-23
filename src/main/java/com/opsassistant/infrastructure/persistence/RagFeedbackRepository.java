package com.opsassistant.infrastructure.persistence;

import com.opsassistant.domain.ai.FeedbackType;
import com.opsassistant.domain.ai.RagFeedbackRecord;
import com.opsassistant.domain.ai.RagMissedQueryRecord;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Local-only persistence for RAG user feedback and missed queries (P3-3).
 * Never uploaded to any external service unless explicitly exported by the user.
 */
public class RagFeedbackRepository {
    private final DatabaseManager dbManager;

    public RagFeedbackRepository(DatabaseManager dbManager) {
        this.dbManager = dbManager;
    }

    public RagFeedbackRecord saveFeedback(String question,
                                          String answerSummary,
                                          FeedbackType type,
                                          String comment,
                                          String searchMode,
                                          boolean verifiedKnowledgeUsed) {
        RagFeedbackRecord rec = new RagFeedbackRecord(
                UUID.randomUUID().toString(),
                question == null ? "" : question.trim(),
                answerSummary == null ? "" : answerSummary.trim(),
                type == null ? FeedbackType.OTHER : type,
                comment == null ? "" : comment.trim(),
                searchMode == null ? "" : searchMode,
                verifiedKnowledgeUsed,
                Instant.now()
        );
        String sql = """
                INSERT INTO rag_feedback (
                    id, question, answer_summary, feedback_type, comment, search_mode, verified_knowledge_used, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, rec.id());
            ps.setString(2, rec.question());
            ps.setString(3, rec.answerSummary());
            ps.setString(4, rec.feedbackType().name());
            ps.setString(5, rec.comment());
            ps.setString(6, rec.searchMode());
            ps.setInt(7, rec.verifiedKnowledgeUsed() ? 1 : 0);
            ps.setString(8, rec.createdAt().toString());
            ps.executeUpdate();
            return rec;
        } catch (SQLException e) {
            throw new IllegalStateException("保存本地回答反馈失败: " + e.getMessage(), e);
        }
    }

    public List<RagFeedbackRecord> findRecentFeedback(int limit) {
        String sql = "SELECT * FROM rag_feedback ORDER BY created_at DESC LIMIT ?";
        List<RagFeedbackRecord> list = new ArrayList<>();
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, Math.max(1, limit));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(new RagFeedbackRecord(
                            rs.getString("id"),
                            rs.getString("question"),
                            rs.getString("answer_summary"),
                            parseFeedbackType(rs.getString("feedback_type")),
                            rs.getString("comment"),
                            rs.getString("search_mode"),
                            rs.getInt("verified_knowledge_used") != 0,
                            Instant.parse(rs.getString("created_at"))
                    ));
                }
            }
            return list;
        } catch (SQLException e) {
            throw new IllegalStateException("查询本地反馈失败: " + e.getMessage(), e);
        }
    }

    public void recordMissedQuery(String question, String appFilter, String serverFilter, String versionFilter) {
        if (question == null || question.isBlank()) return;
        String cleanQ = question.trim();
        String normQ = cleanQ.replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
        String nowStr = Instant.now().toString();
        String sql = """
                INSERT INTO rag_missed_query (
                    id, question, normalized_question, app_filter, server_filter, version_filter, hit_count, last_asked_at
                ) VALUES (?, ?, ?, ?, ?, ?, 1, ?)
                ON CONFLICT(normalized_question) DO UPDATE SET
                    hit_count = hit_count + 1,
                    last_asked_at = excluded.last_asked_at,
                    app_filter = CASE WHEN excluded.app_filter != '' THEN excluded.app_filter ELSE app_filter END,
                    server_filter = CASE WHEN excluded.server_filter != '' THEN excluded.server_filter ELSE server_filter END,
                    version_filter = CASE WHEN excluded.version_filter != '' THEN excluded.version_filter ELSE version_filter END,
                    resolved_entry_id = NULL
                """;
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, UUID.randomUUID().toString());
            ps.setString(2, cleanQ);
            ps.setString(3, normQ);
            ps.setString(4, appFilter == null ? "" : appFilter.trim());
            ps.setString(5, serverFilter == null ? "" : serverFilter.trim());
            ps.setString(6, versionFilter == null ? "" : versionFilter.trim());
            ps.setString(7, nowStr);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("记录未命中问题失败: " + e.getMessage(), e);
        }
    }

    public List<RagMissedQueryRecord> findUnresolvedMissedQueries(int limit) {
        String sql = """
                SELECT * FROM rag_missed_query
                WHERE resolved_entry_id IS NULL OR resolved_entry_id = ''
                ORDER BY hit_count DESC, last_asked_at DESC
                LIMIT ?
                """;
        List<RagMissedQueryRecord> list = new ArrayList<>();
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, Math.max(1, limit));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(new RagMissedQueryRecord(
                            rs.getString("id"),
                            rs.getString("question"),
                            rs.getString("app_filter"),
                            rs.getString("server_filter"),
                            rs.getString("version_filter"),
                            rs.getInt("hit_count"),
                            Instant.parse(rs.getString("last_asked_at")),
                            rs.getString("resolved_entry_id")
                    ));
                }
            }
            return list;
        } catch (SQLException e) {
            throw new IllegalStateException("查询未命中问题列表失败: " + e.getMessage(), e);
        }
    }

    public void markMissedQueryResolved(String queryId, String entryId) {
        String sql = "UPDATE rag_missed_query SET resolved_entry_id = ? WHERE id = ?";
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entryId == null ? "RESOLVED" : entryId);
            ps.setString(2, queryId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("更新未命中问题状态失败: " + e.getMessage(), e);
        }
    }

    public int exportFeedbackToMarkdown(Path targetFile) throws IOException {
        List<RagFeedbackRecord> all = findRecentFeedback(500);
        if (targetFile.getParent() != null) {
            Files.createDirectories(targetFile.getParent());
        }
        StringBuilder sb = new StringBuilder();
        sb.append("# 本地知识助手回答反馈导出\n\n");
        sb.append("导出时间：").append(Instant.now()).append("\n");
        sb.append("共 ").append(all.size()).append(" 条本地反馈记录（本文件仅由用户主动导出，未上传任何第三方）。\n\n");
        for (RagFeedbackRecord r : all) {
            sb.append("## ").append(r.feedbackType().getDisplayName()).append(" · ").append(r.createdAt()).append("\n");
            sb.append("- **问题**：").append(r.question()).append("\n");
            sb.append("- **检索模式**：").append(r.searchMode())
                    .append("（已验证知识：").append(r.verifiedKnowledgeUsed() ? "是" : "否").append("）\n");
            if (!r.comment().isBlank()) {
                sb.append("- **补充说明**：").append(r.comment()).append("\n");
            }
            if (!r.answerSummary().isBlank()) {
                sb.append("- **回答摘要**：").append(r.answerSummary()).append("\n");
            }
            sb.append("\n");
        }
        Files.writeString(targetFile, sb.toString(), StandardCharsets.UTF_8);
        return all.size();
    }

    private FeedbackType parseFeedbackType(String raw) {
        try { return FeedbackType.valueOf(raw); } catch (Exception e) { return FeedbackType.OTHER; }
    }
}
