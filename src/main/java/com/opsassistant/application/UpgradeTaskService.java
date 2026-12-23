package com.opsassistant.application;

import com.opsassistant.domain.knowledge.KnowledgeEntry;
import com.opsassistant.domain.knowledge.KnowledgeStatus;
import com.opsassistant.domain.server.ServerProfile;
import com.opsassistant.domain.transfer.UploadJobRecord;
import com.opsassistant.domain.upgrade.UpgradeTask;
import com.opsassistant.domain.upgrade.UpgradeTaskStatus;
import com.opsassistant.infrastructure.persistence.KnowledgeRepository;
import com.opsassistant.infrastructure.persistence.UpgradeTaskRepository;
import com.opsassistant.infrastructure.persistence.UploadJobRepository;
import com.opsassistant.infrastructure.rag.KnowledgeDiffUtil;
import com.opsassistant.infrastructure.rag.KnowledgeDuplicateDetector;
import com.opsassistant.infrastructure.rag.ManualChecklistExtractor;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Upgrade Task workflow orchestration service (P3-1).
 * Strictly organizational and manual-verification-driven:
 * - NEVER executes server commands or invokes AI to run commands.
 * - Locks an immutable manual snapshot at creation; detects newer manual versions without mutating the task snapshot.
 * - Only updates source manual last_verified_at after explicit human confirmation on a SUCCEEDED task;
 *   FAILED/ROLLED_BACK tasks require a failure reason and NEVER promote or mark a manual verified.
 */
public class UpgradeTaskService {
    private final UpgradeTaskRepository taskRepository;
    private final KnowledgeRepository knowledgeRepository;
    private final KnowledgeService knowledgeService;
    private final UploadJobRepository uploadJobRepository;

    public UpgradeTaskService(UpgradeTaskRepository taskRepository,
                              KnowledgeRepository knowledgeRepository,
                              KnowledgeService knowledgeService,
                              UploadJobRepository uploadJobRepository) {
        this.taskRepository = taskRepository;
        this.knowledgeRepository = knowledgeRepository;
        this.knowledgeService = knowledgeService;
        this.uploadJobRepository = uploadJobRepository;
    }

    public List<UpgradeTask> listAll() {
        return taskRepository.findAll();
    }

    public Optional<UpgradeTask> findById(String id) {
        return taskRepository.findById(id);
    }

    public UpgradeTask createFromManual(String manualId,
                                        ServerProfile server,
                                        String sourceVersion,
                                        String targetVersion,
                                        String remoteDirectory,
                                        String operatorName) {
        KnowledgeEntry manual = knowledgeRepository.findEntryById(manualId)
                .orElseThrow(() -> new IllegalArgumentException("未找到指定的升级手册。"));
        if (manual.getStatus() == KnowledgeStatus.ARCHIVED) {
            throw new IllegalArgumentException("已归档手册不可用于创建新升级任务。");
        }
        UpgradeTask task = new UpgradeTask();
        applyManualSnapshot(task, manual);
        applyServerMetadata(task, server);
        task.setSourceVersion(sourceVersion);
        task.setTargetVersion(targetVersion != null && !targetVersion.isBlank()
                ? targetVersion : manual.getApplicableVersion());
        task.setRemoteDirectory(remoteDirectory != null && !remoteDirectory.isBlank()
                ? remoteDirectory
                : (server != null && server.getDefaultRemoteDir() != null ? server.getDefaultRemoteDir() : "/"));
        task.setOperatorName((operatorName == null || operatorName.isBlank())
                ? System.getProperty("user.name", "ops") : operatorName.trim());
        task.setStatus(UpgradeTaskStatus.IN_PROGRESS);
        taskRepository.save(task);
        return task;
    }

    public UpgradeTask createManualTask(String appName,
                                        ServerProfile server,
                                        String sourceVersion,
                                        String targetVersion,
                                        String remoteDirectory,
                                        String operatorName) {
        if (appName == null || appName.isBlank()) {
            throw new IllegalArgumentException("应用名称不能为空。");
        }
        UpgradeTask task = new UpgradeTask();
        task.setAppName(appName.trim());
        applyServerMetadata(task, server);
        task.setSourceVersion(sourceVersion);
        task.setTargetVersion(targetVersion);
        task.setRemoteDirectory(remoteDirectory != null && !remoteDirectory.isBlank()
                ? remoteDirectory
                : (server != null && server.getDefaultRemoteDir() != null ? server.getDefaultRemoteDir() : "/"));
        task.setOperatorName((operatorName == null || operatorName.isBlank())
                ? System.getProperty("user.name", "ops") : operatorName.trim());
        task.setChecklistItems(ManualChecklistExtractor.extract("").items());
        task.setStatus(UpgradeTaskStatus.IN_PROGRESS);
        taskRepository.save(task);
        return task;
    }

    public UpgradeTask bindManualToTask(String taskId, String manualId) {
        UpgradeTask task = taskRepository.findById(taskId)
                .orElseThrow(() -> new IllegalArgumentException("未找到指定的升级任务。"));
        KnowledgeEntry manual = knowledgeRepository.findEntryById(manualId)
                .orElseThrow(() -> new IllegalArgumentException("未找到指定的升级手册。"));
        if (manual.getStatus() == KnowledgeStatus.ARCHIVED) {
            throw new IllegalArgumentException("已归档手册不可绑定到升级任务。");
        }
        applyManualSnapshot(task, manual);
        taskRepository.save(task);
        return task;
    }

    public void saveProgress(UpgradeTask task) {
        if (task == null) throw new IllegalArgumentException("升级任务不能为空。");
        taskRepository.save(task);
    }

    public UpgradeTask linkUploadJobs(String taskId, List<String> jobIds) {
        UpgradeTask task = taskRepository.findById(taskId)
                .orElseThrow(() -> new IllegalArgumentException("未找到指定的升级任务。"));
        Set<String> merged = new LinkedHashSet<>(task.getUploadJobIds());
        if (jobIds != null) {
            jobIds.stream().filter(id -> id != null && !id.isBlank()).forEach(merged::add);
        }
        task.setUploadJobIds(new ArrayList<>(merged));
        taskRepository.save(task);
        return task;
    }

    public List<UploadJobRecord> listLinkedUploadJobs(UpgradeTask task) {
        if (task == null || uploadJobRepository == null || task.getUploadJobIds().isEmpty()) {
            return List.of();
        }
        List<UploadJobRecord> out = new ArrayList<>();
        for (String id : task.getUploadJobIds()) {
            uploadJobRepository.findById(id).ifPresent(out::add);
        }
        return out;
    }

    public boolean hasNewerManualVersion(UpgradeTask task) {
        if (task == null || task.getManualId() == null || task.getManualId().isBlank()) {
            return false;
        }
        Optional<KnowledgeEntry> latestOpt = knowledgeRepository.findEntryById(task.getManualId());
        if (latestOpt.isEmpty()) {
            return false;
        }
        KnowledgeEntry latest = latestOpt.get();
        if (latest.getCurrentVersion() > task.getManualVersion()) {
            return true;
        }
        String snapSha = KnowledgeDuplicateDetector.computeContentSha256(task.getManualSnapshot());
        String latestSha = KnowledgeDuplicateDetector.computeContentSha256(latest.getContentMarkdown());
        return !snapSha.equals(latestSha);
    }

    public String diffTaskSnapshotWithLatestManual(UpgradeTask task) {
        if (task == null || task.getManualId() == null || task.getManualId().isBlank()) {
            throw new IllegalArgumentException("该升级任务尚未绑定知识库手册。");
        }
        KnowledgeEntry latest = knowledgeRepository.findEntryById(task.getManualId())
                .orElseThrow(() -> new IllegalArgumentException("原知识库手册已不存在。"));
        return KnowledgeDiffUtil.formatUnifiedText(
                "任务创建时快照（v" + task.getManualVersion() + " · " + task.getManualTitleSnapshot() + "）",
                task.getManualSnapshot(),
                "知识库最新手册（v" + latest.getCurrentVersion() + " · " + latest.getTitle() + "）",
                latest.getContentMarkdown()
        );
    }

    /**
     * Finalizes an upgrade task with strict P3-1 safety constraints:
     * - FAILED / ROLLED_BACK require non-blank failureReason and NEVER update or promote the source manual.
     * - SUCCEEDED only updates source manual's last_verified_at & server tags if userConfirmedManualVerification
     *   AND updateManualMetadata are both explicitly true (and never silently converts a DRAFT manual to VERIFIED).
     */
    public UpgradeTask completeTask(String taskId,
                                    UpgradeTaskStatus finalStatus,
                                    String failureReason,
                                    boolean userConfirmedManualVerification,
                                    boolean updateManualMetadata) {
        if (finalStatus == null || !finalStatus.isTerminal()) {
            throw new IllegalArgumentException("请选择有效的任务终态（成功 / 失败 / 已回滚 / 取消）。");
        }
        UpgradeTask task = taskRepository.findById(taskId)
                .orElseThrow(() -> new IllegalArgumentException("未找到指定的升级任务。"));

        if (finalStatus == UpgradeTaskStatus.FAILED || finalStatus == UpgradeTaskStatus.ROLLED_BACK) {
            if (failureReason == null || failureReason.isBlank()) {
                throw new IllegalArgumentException("失败或已回滚任务必须填写失败/回滚原因，以便后续复盘。");
            }
            task.setFailureReason(failureReason.trim());
            task.setManuallyVerified(false);
        } else if (finalStatus == UpgradeTaskStatus.SUCCEEDED) {
            task.setManuallyVerified(userConfirmedManualVerification);
            if (failureReason != null && !failureReason.isBlank()) {
                task.setFailureReason(failureReason.trim());
            }
        } else {
            task.setManuallyVerified(false);
        }

        task.setStatus(finalStatus);
        task.setCompletedAt(Instant.now());
        taskRepository.save(task);

        // Strictly ONLY on SUCCEEDED + explicit human confirmation + opt-in metadata update
        if (finalStatus == UpgradeTaskStatus.SUCCEEDED
                && userConfirmedManualVerification
                && updateManualMetadata
                && task.getManualId() != null && !task.getManualId().isBlank()) {
            knowledgeRepository.findEntryById(task.getManualId()).ifPresent(manual -> {
                // Never auto-promote DRAFT/OUTDATED/ARCHIVED to VERIFIED — only refresh verification time & server tag
                if (manual.getStatus() == KnowledgeStatus.VERIFIED) {
                    manual.setLastVerifiedAt(Instant.now());
                    if (manual.getReviewIntervalDays() != null && manual.getReviewIntervalDays() > 0) {
                        manual.setReviewDueAt(Instant.now().plus(Duration.ofDays(manual.getReviewIntervalDays())));
                    }
                    if (task.getServerNameSnapshot() != null && !task.getServerNameSnapshot().isBlank()) {
                        Set<String> tags = new LinkedHashSet<>(manual.getServerTags());
                        tags.add(task.getServerNameSnapshot());
                        manual.setServerTags(new ArrayList<>(tags));
                    }
                    knowledgeService.saveEntry(manual,
                            "由已人工验证的升级任务更新验证时间（服务器：" + task.getServerNameSnapshot() + "）");
                }
            });
        }
        return task;
    }

    public void deleteTask(String taskId) {
        taskRepository.deleteById(taskId);
    }

    private void applyManualSnapshot(UpgradeTask task, KnowledgeEntry manual) {
        task.setManualId(manual.getId());
        task.setManualTitleSnapshot(manual.getTitle());
        task.setManualVersion(manual.getCurrentVersion());
        task.setManualStatusSnapshot(manual.getStatus());
        task.setManualSnapshot(manual.getContentMarkdown());
        task.setManualSnapshotAt(Instant.now());
        if (task.getAppName() == null || task.getAppName().isBlank()) {
            task.setAppName(manual.getAppName());
        }
        ManualChecklistExtractor.ExtractedPlan plan = ManualChecklistExtractor.extract(manual.getContentMarkdown());
        task.setChecklistItems(plan.items());
        task.setRollbackNotes(plan.rollbackNotes());
    }

    private void applyServerMetadata(UpgradeTask task, ServerProfile server) {
        if (server != null) {
            task.setServerId(server.getId());
            task.setServerNameSnapshot(server.getName());
            task.setServerTagsSnapshot(List.of(server.getName()));
        } else {
            task.setServerId(null);
            task.setServerNameSnapshot("未指定服务器");
            task.setServerTagsSnapshot(List.of());
        }
    }
}
