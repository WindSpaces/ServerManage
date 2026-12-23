package com.opsassistant.domain.upgrade;

import com.opsassistant.domain.knowledge.KnowledgeStatus;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Traceable personal upgrade task linking a locked manual snapshot, target server,
 * uploaded files/jobs, manual checklists with copyable plaintext commands, and verified outcome (P3-1).
 */
public class UpgradeTask {
    private String id;
    private String manualId;
    private String manualTitleSnapshot = "";
    private int manualVersion = 0;
    private KnowledgeStatus manualStatusSnapshot = KnowledgeStatus.DRAFT;
    private String manualSnapshot = "";
    private Instant manualSnapshotAt;
    private String serverId;
    private String serverNameSnapshot = "";
    private List<String> serverTagsSnapshot = new ArrayList<>();
    private String appName = "";
    private String sourceVersion = "";
    private String targetVersion = "";
    private String remoteDirectory = "/";
    private List<String> localFiles = new ArrayList<>();
    private List<String> uploadJobIds = new ArrayList<>();
    private List<UpgradeChecklistItem> checklistItems = new ArrayList<>();
    private String rollbackNotes = "";
    private String operatorName = "";
    private UpgradeTaskStatus status = UpgradeTaskStatus.IN_PROGRESS;
    private String failureReason = "";
    private String notes = "";
    private List<String> evidencePaths = new ArrayList<>();
    private boolean manuallyVerified;
    private Instant createdAt;
    private Instant updatedAt;
    private Instant completedAt;

    public UpgradeTask() {
        this.id = UUID.randomUUID().toString();
        Instant now = Instant.now();
        this.createdAt = now;
        this.updatedAt = now;
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getManualId() { return manualId; }
    public void setManualId(String manualId) { this.manualId = manualId; }

    public String getManualTitleSnapshot() { return manualTitleSnapshot; }
    public void setManualTitleSnapshot(String manualTitleSnapshot) {
        this.manualTitleSnapshot = manualTitleSnapshot == null ? "" : manualTitleSnapshot;
    }

    public int getManualVersion() { return manualVersion; }
    public void setManualVersion(int manualVersion) { this.manualVersion = Math.max(0, manualVersion); }

    public KnowledgeStatus getManualStatusSnapshot() { return manualStatusSnapshot; }
    public void setManualStatusSnapshot(KnowledgeStatus manualStatusSnapshot) {
        this.manualStatusSnapshot = manualStatusSnapshot == null ? KnowledgeStatus.DRAFT : manualStatusSnapshot;
    }

    public String getManualSnapshot() { return manualSnapshot; }
    public void setManualSnapshot(String manualSnapshot) {
        this.manualSnapshot = manualSnapshot == null ? "" : manualSnapshot;
    }

    public Instant getManualSnapshotAt() { return manualSnapshotAt; }
    public void setManualSnapshotAt(Instant manualSnapshotAt) { this.manualSnapshotAt = manualSnapshotAt; }

    public String getServerId() { return serverId; }
    public void setServerId(String serverId) { this.serverId = serverId; }

    public String getServerNameSnapshot() { return serverNameSnapshot; }
    public void setServerNameSnapshot(String serverNameSnapshot) {
        this.serverNameSnapshot = serverNameSnapshot == null ? "" : serverNameSnapshot;
    }

    public List<String> getServerTagsSnapshot() { return serverTagsSnapshot; }
    public void setServerTagsSnapshot(List<String> serverTagsSnapshot) {
        this.serverTagsSnapshot = serverTagsSnapshot == null ? new ArrayList<>() : new ArrayList<>(serverTagsSnapshot);
    }

    public String getAppName() { return appName; }
    public void setAppName(String appName) { this.appName = appName == null ? "" : appName; }

    public String getSourceVersion() { return sourceVersion; }
    public void setSourceVersion(String sourceVersion) { this.sourceVersion = sourceVersion == null ? "" : sourceVersion; }

    public String getTargetVersion() { return targetVersion; }
    public void setTargetVersion(String targetVersion) { this.targetVersion = targetVersion == null ? "" : targetVersion; }

    public String getRemoteDirectory() { return remoteDirectory; }
    public void setRemoteDirectory(String remoteDirectory) {
        this.remoteDirectory = (remoteDirectory == null || remoteDirectory.isBlank()) ? "/" : remoteDirectory.trim();
    }

    public List<String> getLocalFiles() { return localFiles; }
    public void setLocalFiles(List<String> localFiles) {
        this.localFiles = localFiles == null ? new ArrayList<>() : new ArrayList<>(localFiles);
    }

    public List<String> getUploadJobIds() { return uploadJobIds; }
    public void setUploadJobIds(List<String> uploadJobIds) {
        this.uploadJobIds = uploadJobIds == null ? new ArrayList<>() : new ArrayList<>(uploadJobIds);
    }

    public List<UpgradeChecklistItem> getChecklistItems() { return checklistItems; }
    public void setChecklistItems(List<UpgradeChecklistItem> checklistItems) {
        this.checklistItems = checklistItems == null ? new ArrayList<>() : new ArrayList<>(checklistItems);
    }

    public String getRollbackNotes() { return rollbackNotes; }
    public void setRollbackNotes(String rollbackNotes) { this.rollbackNotes = rollbackNotes == null ? "" : rollbackNotes; }

    public String getOperatorName() { return operatorName; }
    public void setOperatorName(String operatorName) { this.operatorName = operatorName == null ? "" : operatorName; }

    public UpgradeTaskStatus getStatus() { return status; }
    public void setStatus(UpgradeTaskStatus status) {
        this.status = status == null ? UpgradeTaskStatus.IN_PROGRESS : status;
    }

    public String getFailureReason() { return failureReason; }
    public void setFailureReason(String failureReason) { this.failureReason = failureReason == null ? "" : failureReason; }

    public String getNotes() { return notes; }
    public void setNotes(String notes) { this.notes = notes == null ? "" : notes; }

    public List<String> getEvidencePaths() { return evidencePaths; }
    public void setEvidencePaths(List<String> evidencePaths) {
        this.evidencePaths = evidencePaths == null ? new ArrayList<>() : new ArrayList<>(evidencePaths);
    }

    public boolean isManuallyVerified() { return manuallyVerified; }
    public void setManuallyVerified(boolean manuallyVerified) { this.manuallyVerified = manuallyVerified; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }

    public Instant getCompletedAt() { return completedAt; }
    public void setCompletedAt(Instant completedAt) { this.completedAt = completedAt; }

    public boolean isBasedOnDraftManual() {
        return manualId != null && !manualId.isBlank() && manualStatusSnapshot == KnowledgeStatus.DRAFT;
    }

    public boolean isBasedOnOutdatedManual() {
        return manualId != null && !manualId.isBlank() && manualStatusSnapshot == KnowledgeStatus.OUTDATED;
    }
}
