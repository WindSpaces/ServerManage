package com.opsassistant.domain.knowledge;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public class KnowledgeEntry {
    private String id;
    private String title;
    private String appName;
    private List<String> serverTags = new ArrayList<>();
    private String applicableVersion = "";
    private KnowledgeStatus status = KnowledgeStatus.DRAFT;
    private String contentMarkdown = "";
    private KnowledgeSource source = KnowledgeSource.MANUAL;
    private String notes = "";
    private Instant createdAt;
    private Instant updatedAt;
    private Instant lastVerifiedAt;
    private Instant reviewDueAt;
    private Integer reviewIntervalDays;
    private String contentSha256 = "";
    private int currentVersion = 1;

    public KnowledgeEntry() {
        this.id = UUID.randomUUID().toString();
        Instant now = Instant.now();
        this.createdAt = now;
        this.updatedAt = now;
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }

    public String getAppName() { return appName; }
    public void setAppName(String appName) { this.appName = appName; }

    public List<String> getServerTags() { return serverTags; }
    public void setServerTags(List<String> serverTags) {
        this.serverTags = serverTags == null ? new ArrayList<>() : new ArrayList<>(serverTags);
    }

    public String getApplicableVersion() { return applicableVersion; }
    public void setApplicableVersion(String applicableVersion) { this.applicableVersion = applicableVersion; }

    public KnowledgeStatus getStatus() { return status; }
    public void setStatus(KnowledgeStatus status) { this.status = status; }

    public String getContentMarkdown() { return contentMarkdown; }
    public void setContentMarkdown(String contentMarkdown) { this.contentMarkdown = contentMarkdown; }

    public KnowledgeSource getSource() { return source; }
    public void setSource(KnowledgeSource source) { this.source = source; }

    public String getNotes() { return notes; }
    public void setNotes(String notes) { this.notes = notes; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }

    public Instant getLastVerifiedAt() { return lastVerifiedAt; }
    public void setLastVerifiedAt(Instant lastVerifiedAt) { this.lastVerifiedAt = lastVerifiedAt; }

    public Instant getReviewDueAt() { return reviewDueAt; }
    public void setReviewDueAt(Instant reviewDueAt) { this.reviewDueAt = reviewDueAt; }

    public Integer getReviewIntervalDays() { return reviewIntervalDays; }
    public void setReviewIntervalDays(Integer reviewIntervalDays) { this.reviewIntervalDays = reviewIntervalDays; }

    public String getContentSha256() { return contentSha256; }
    public void setContentSha256(String contentSha256) { this.contentSha256 = contentSha256 == null ? "" : contentSha256; }

    public int getCurrentVersion() { return currentVersion; }
    public void setCurrentVersion(int currentVersion) { this.currentVersion = Math.max(1, currentVersion); }

    /**
     * Returns true when reviewDueAt has passed for a non-archived manual.
     * Advisory only — NEVER mutates status to OUTDATED or ERROR.
     */
    public boolean isReviewDue(Instant now) {
        if (reviewDueAt == null || status == KnowledgeStatus.ARCHIVED) {
            return false;
        }
        Instant ref = now == null ? Instant.now() : now;
        return !ref.isBefore(reviewDueAt);
    }

    public String getSummary(int maxLen) {
        if (contentMarkdown == null || contentMarkdown.isBlank()) {
            return "";
        }
        String flat = contentMarkdown.replaceAll("#+\\s*", "")
                .replaceAll("\\s+", " ")
                .trim();
        return flat.length() <= maxLen ? flat : flat.substring(0, maxLen) + "...";
    }
}
