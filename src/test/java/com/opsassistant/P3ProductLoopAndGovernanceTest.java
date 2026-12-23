package com.opsassistant;

import com.opsassistant.app.AppContext;
import com.opsassistant.application.KnowledgeBackupService;
import com.opsassistant.application.KnowledgeService;
import com.opsassistant.application.RagService;
import com.opsassistant.domain.ai.AiProviderProfile;
import com.opsassistant.domain.ai.AiProviderType;
import com.opsassistant.domain.ai.ConversationTurn;
import com.opsassistant.domain.ai.FeedbackType;
import com.opsassistant.domain.ai.RagAnswer;
import com.opsassistant.domain.ai.RagFeedbackRecord;
import com.opsassistant.domain.ai.RagMissedQueryRecord;
import com.opsassistant.domain.ai.RagQueryRequest;
import com.opsassistant.domain.ai.RagSearchMode;
import com.opsassistant.domain.knowledge.KnowledgeBackupPreview;
import com.opsassistant.domain.knowledge.KnowledgeDuplicateMatch;
import com.opsassistant.domain.knowledge.KnowledgeEntry;
import com.opsassistant.domain.knowledge.KnowledgeRevision;
import com.opsassistant.domain.knowledge.KnowledgeStatus;
import com.opsassistant.domain.server.AuthType;
import com.opsassistant.domain.server.ServerProfile;
import com.opsassistant.domain.transfer.PublishPhase;
import com.opsassistant.domain.transfer.UploadJobRecord;
import com.opsassistant.domain.transfer.UploadVerificationMethod;
import com.opsassistant.domain.transfer.UploadVerificationStatus;
import com.opsassistant.domain.upgrade.UpgradeChecklistItem;
import com.opsassistant.domain.upgrade.UpgradeTask;
import com.opsassistant.domain.upgrade.UpgradeTaskStatus;
import com.opsassistant.infrastructure.document.ParsedDocument;
import com.opsassistant.infrastructure.persistence.AppSettingRepository;
import com.opsassistant.infrastructure.persistence.DatabaseManager;
import com.opsassistant.infrastructure.persistence.SchemaMigrator;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteConfig;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end verification suite for Stage 4 (P3 — v2.0.0):
 * - P3-1: Upgrade Task workflow (immutable snapshot, draft warning, newer-manual diff, upload linking,
 *         strict manual verification & failure-reason gates, zero AI command execution)
 * - P3-2: KB Governance (revision history + line diff, pre-V4 baseline preservation, duplicate detection &
 *         import resolution, non-destructive review-due reminder, full ZIP backup excluding all credentials
 *         + SHA-256 verified atomic restore)
 * - P3-3: Multi-turn follow-up context (status policy enforcement + command-block preservation under budget),
 *         local-only feedback & export, and missed-query tracking
 * - V3 -> V4 schema migration with verified pre-v4 backup
 */
class P3ProductLoopAndGovernanceTest {

    @TempDir
    Path tempDir;

    private AppContext ctx;
    private ServerProfile prodServer;

    private static final String SAMPLE_MANUAL_V1 = """
            # 订单服务 2.4.0 升级手册

            ## 前置检查
            - 确认磁盘剩余空间大于 5GB
            - 备份现有 JAR 包到 /opt/backup/

            ## 升级步骤
            1. 上传 order-service-2.4.0.jar 到 /opt/order-service/
            ```bash
            cp /opt/order-service/app.jar /opt/backup/app.jar.bak
            systemctl restart order-service
            ```

            ## 验证方式
            - 检查健康接口返回 200
            ```bash
            curl -fsS http://127.0.0.1:8080/actuator/health
            ```

            ## 回滚方案
            如果启动失败，恢复备份包并重启：
            ```bash
            cp /opt/backup/app.jar.bak /opt/order-service/app.jar
            systemctl restart order-service
            ```
            """;

    @BeforeEach
    void setUp() {
        ctx = new AppContext(tempDir.resolve("p3-data"));
        prodServer = new ServerProfile();
        prodServer.setName("prod-order-01");
        prodServer.setHost("10.0.0.11");
        prodServer.setPort(22);
        prodServer.setUsername("deploy");
        prodServer.setAuthType(AuthType.PASSWORD);
        prodServer.setDefaultRemoteDir("/opt/order-service");
        ctx.getServerConnectionService().saveProfile(prodServer);
    }

    @AfterEach
    void tearDown() {
        if (ctx != null) {
            ctx.shutdown();
        }
    }

    private KnowledgeEntry createManual(String title, String app, String version, KnowledgeStatus status, String md) {
        KnowledgeEntry entry = new KnowledgeEntry();
        entry.setTitle(title);
        entry.setAppName(app);
        entry.setApplicableVersion(version);
        entry.setServerTags(List.of("prod-order-01"));
        entry.setStatus(status);
        entry.setContentMarkdown(md);
        return ctx.getKnowledgeService().saveEntry(entry, "初始创建").entry();
    }

    // ===================== P3-1: UPGRADE TASK WORKFLOW =====================

    @Test
    void p31_upgradeTaskLocksImmutableSnapshotDetectsNewerManualAndDiffs() {
        KnowledgeEntry manual = createManual("订单服务 2.4.0 升级手册", "order-service", "2.4.0",
                KnowledgeStatus.VERIFIED, SAMPLE_MANUAL_V1);

        UpgradeTask task = ctx.getUpgradeTaskService().createFromManual(
                manual.getId(), prodServer, "2.3.9", "2.4.0", "/opt/order-service", "tester");

        assertEquals(UpgradeTaskStatus.IN_PROGRESS, task.getStatus());
        assertFalse(task.isBasedOnDraftManual());
        assertEquals(1, task.getManualVersion());
        assertEquals(SAMPLE_MANUAL_V1, task.getManualSnapshot());
        assertFalse(task.getChecklistItems().isEmpty(), "Checklist must be extracted deterministically from manual");
        assertTrue(task.getChecklistItems().stream()
                        .anyMatch(it -> it.command().contains("systemctl restart order-service")),
                "Plaintext command must be extracted cleanly for manual copy");
        assertTrue(task.getRollbackNotes().contains("app.jar.bak"), "Rollback section must be captured");
        assertFalse(ctx.getUpgradeTaskService().hasNewerManualVersion(task));

        // Update source manual in KB to v2 -> task snapshot MUST remain immutable!
        String updatedMd = SAMPLE_MANUAL_V1.replace("systemctl restart order-service", "systemctl reload-or-restart order-service")
                + "\n- 额外补充检查：确认队列无积压\n";
        manual.setContentMarkdown(updatedMd);
        ctx.getKnowledgeService().saveEntry(manual, "改为 reload-or-restart 并补充队列检查");

        UpgradeTask reloaded = ctx.getUpgradeTaskService().findById(task.getId()).orElseThrow();
        assertEquals(SAMPLE_MANUAL_V1, reloaded.getManualSnapshot(), "Task snapshot must stay immutable after manual edits");
        assertEquals(1, reloaded.getManualVersion());
        assertTrue(ctx.getUpgradeTaskService().hasNewerManualVersion(reloaded), "Must detect newer manual version");

        String diff = ctx.getUpgradeTaskService().diffTaskSnapshotWithLatestManual(reloaded);
        assertTrue(diff.contains("- systemctl restart order-service"));
        assertTrue(diff.contains("+ systemctl reload-or-restart order-service"));
        assertTrue(diff.contains("+ - 额外补充检查：确认队列无积压"));
    }

    @Test
    void p31_draftManualWarningUploadLinkingAndStrictCompletionGates() {
        // 1. Task from DRAFT manual carries explicit warning flag and can NEVER auto-promote DRAFT -> VERIFIED
        KnowledgeEntry draftManual = createManual("草稿支付升级手册", "pay-service", "1.0.0",
                KnowledgeStatus.DRAFT, SAMPLE_MANUAL_V1);
        UpgradeTask draftTask = ctx.getUpgradeTaskService().createFromManual(
                draftManual.getId(), prodServer, "0.9.0", "1.0.0", "/opt/pay", "tester");
        assertTrue(draftTask.isBasedOnDraftManual(), "Task based on DRAFT manual must carry explicit draft warning");

        // Link an upload job record and verify persistence
        Instant now = Instant.now();
        UploadJobRecord job = new UploadJobRecord(
                "job-p3-001", null, prodServer.getId(), prodServer.getName(),
                "/local/pay-1.0.0.jar", 1234L, "/opt/pay", "pay-1.0.0.jar", 4096, 4096,
                null, null, "COMPLETED",
                UploadVerificationStatus.SHA256_VERIFIED, "abc", "abc", UploadVerificationMethod.SFTP_CHECK_FILE_EXTENSION,
                now, now, now, "ok",
                PublishPhase.COMPLETED, false, "/opt/pay/pay-1.0.0.jar", false, null, null);
        ctx.getUploadJobRepository().save(job);

        ctx.getUpgradeTaskService().linkUploadJobs(draftTask.getId(), List.of("job-p3-001"));
        UpgradeTask reloadedDraft = ctx.getUpgradeTaskService().findById(draftTask.getId()).orElseThrow();
        List<UploadJobRecord> linked = ctx.getUpgradeTaskService().listLinkedUploadJobs(reloadedDraft);
        assertEquals(1, linked.size());
        assertEquals("pay-1.0.0.jar", linked.get(0).finalName());

        // FAILED and ROLLED_BACK MUST require a failure reason
        assertThrows(IllegalArgumentException.class, () -> ctx.getUpgradeTaskService().completeTask(
                draftTask.getId(), UpgradeTaskStatus.FAILED, "   ", false, false));
        assertThrows(IllegalArgumentException.class, () -> ctx.getUpgradeTaskService().completeTask(
                draftTask.getId(), UpgradeTaskStatus.ROLLED_BACK, null, false, false));

        // Even completing a DRAFT-based task as SUCCEEDED with explicit confirmation must NEVER silently promote DRAFT to VERIFIED
        ctx.getUpgradeTaskService().completeTask(draftTask.getId(), UpgradeTaskStatus.SUCCEEDED, null, true, true);
        KnowledgeEntry draftAfter = ctx.getKnowledgeService().findById(draftManual.getId()).orElseThrow();
        assertEquals(KnowledgeStatus.DRAFT, draftAfter.getStatus(), "DRAFT manual must never be silently promoted to VERIFIED");

        // 2. Task from VERIFIED manual: verify strict manual verification gate & ROLLED_BACK isolation
        KnowledgeEntry verifiedManual = createManual("订单核心升级手册", "order-core", "3.0.0",
                KnowledgeStatus.VERIFIED, SAMPLE_MANUAL_V1);
        Instant thirtyDaysAgo = Instant.now().minus(30, ChronoUnit.DAYS);
        verifiedManual.setLastVerifiedAt(thirtyDaysAgo);
        verifiedManual.setReviewIntervalDays(90);
        ctx.getKnowledgeService().saveEntry(verifiedManual, "设置历史验证时间");

        // 2a. ROLLED_BACK with failure reason must NEVER touch lastVerifiedAt
        UpgradeTask rolledBackTask = ctx.getUpgradeTaskService().createFromManual(
                verifiedManual.getId(), prodServer, "2.9", "3.0.0", "/opt/order-core", "tester");
        ctx.getUpgradeTaskService().completeTask(
                rolledBackTask.getId(), UpgradeTaskStatus.ROLLED_BACK, "端口 8080 冲突导致启动失败，已恢复备份", false, true);
        KnowledgeEntry afterRollback = ctx.getKnowledgeService().findById(verifiedManual.getId()).orElseThrow();
        assertEquals(thirtyDaysAgo.truncatedTo(ChronoUnit.SECONDS),
                afterRollback.getLastVerifiedAt().truncatedTo(ChronoUnit.SECONDS),
                "ROLLED_BACK task must never refresh manual lastVerifiedAt");

        // 2b. SUCCEEDED WITHOUT explicit human verification must NEVER touch lastVerifiedAt
        UpgradeTask unverifiedSuccess = ctx.getUpgradeTaskService().createFromManual(
                verifiedManual.getId(), prodServer, "2.9", "3.0.0", "/opt/order-core", "tester");
        ctx.getUpgradeTaskService().completeTask(
                unverifiedSuccess.getId(), UpgradeTaskStatus.SUCCEEDED, null, false, true);
        KnowledgeEntry afterUnconfirmed = ctx.getKnowledgeService().findById(verifiedManual.getId()).orElseThrow();
        assertEquals(thirtyDaysAgo.truncatedTo(ChronoUnit.SECONDS),
                afterUnconfirmed.getLastVerifiedAt().truncatedTo(ChronoUnit.SECONDS),
                "Checking task SUCCEEDED without explicit human confirmation must not update lastVerifiedAt");

        // 2c. SUCCEEDED WITH explicit human verification refreshes lastVerifiedAt & server tags
        ServerProfile server2 = new ServerProfile();
        server2.setName("prod-order-02");
        server2.setHost("10.0.0.12");
        server2.setPort(22);
        server2.setUsername("deploy");
        server2.setAuthType(AuthType.PASSWORD);
        ctx.getServerConnectionService().saveProfile(server2);

        UpgradeTask verifiedSuccess = ctx.getUpgradeTaskService().createFromManual(
                verifiedManual.getId(), server2, "2.9", "3.0.0", "/opt/order-core", "tester");
        ctx.getUpgradeTaskService().completeTask(
                verifiedSuccess.getId(), UpgradeTaskStatus.SUCCEEDED, null, true, true);
        KnowledgeEntry afterConfirmed = ctx.getKnowledgeService().findById(verifiedManual.getId()).orElseThrow();
        assertTrue(afterConfirmed.getLastVerifiedAt().isAfter(thirtyDaysAgo.plus(1, ChronoUnit.DAYS)),
                "Explicitly verified SUCCEEDED task should refresh VERIFIED manual lastVerifiedAt");
        assertTrue(afterConfirmed.getServerTags().contains("prod-order-02"),
                "Verified task should record verified server tag on manual");
    }

    // ===================== P3-2: KB GOVERNANCE (REVISIONS, DUPES, REVIEW, BACKUP) =====================

    @Test
    void p32_revisionsBaselineUpgradeLineDiffAndReviewDueNonDestructive() throws Exception {
        KnowledgeEntry entry = createManual("Redis 7.2 升级规范", "redis", "7.2",
                KnowledgeStatus.VERIFIED, "## 步骤\n1. 执行 BGSAVE\n2. 替换二进制\n");
        assertEquals(1, entry.getCurrentVersion());

        entry.setContentMarkdown("## 步骤\n1. 执行 BGSAVE 并校验 RDB\n2. 替换二进制\n3. 检查主从复制延迟\n");
        entry.setReviewDueAt(Instant.now().minus(2, ChronoUnit.DAYS)); // Overdue review date
        KnowledgeEntry v2 = ctx.getKnowledgeService().saveEntry(entry, "补充 RDB 校验与主从延迟检查").entry();
        assertEquals(2, v2.getCurrentVersion());

        // Revisions recorded with change summaries and line-by-line diff
        List<KnowledgeRevision> revs = ctx.getKnowledgeService().listRevisions(entry.getId());
        assertEquals(2, revs.size());
        assertEquals(2, revs.get(0).versionNumber());
        assertEquals("补充 RDB 校验与主从延迟检查", revs.get(0).changeSummary());
        assertEquals(1, revs.get(1).versionNumber());

        String diff = ctx.getKnowledgeService().diffRevisions(entry.getId(), 1, 2);
        assertTrue(diff.contains("- 1. 执行 BGSAVE"));
        assertTrue(diff.contains("+ 1. 执行 BGSAVE 并校验 RDB"));
        assertTrue(diff.contains("+ 3. 检查主从复制延迟"));

        // Non-destructive review-due reminder: flagged as due, status STAYS VERIFIED!
        assertTrue(v2.isReviewDue(Instant.now()));
        assertEquals(KnowledgeStatus.VERIFIED, v2.getStatus(),
                "Review due reminder must NOT mutate VERIFIED status to OUTDATED");
        assertTrue(ctx.getKnowledgeService().listDueForReview(Instant.now()).stream()
                .anyMatch(e -> e.getId().equals(v2.getId())));

        // Pre-V4 baseline preservation: simulate legacy entry already in DB with zero revisions
        try (Connection c = ctx.getDatabaseManager().openConnection(); Statement st = c.createStatement()) {
            st.execute("""
                    INSERT INTO knowledge_entry (id, title, app_name, server_tags, applicable_version, status, content_markdown, source, notes, created_at, updated_at, current_version)
                    VALUES ('legacy-no-rev', '历史遗留手册', 'legacy-app', '[]', '', 'VERIFIED', '原始 V3 内容', 'MANUAL', '', '2026-03-01T00:00:00Z', '2026-03-01T00:00:00Z', 1)
                    """);
        }
        assertEquals(0, ctx.getKnowledgeService().listRevisions("legacy-no-rev").size());

        KnowledgeEntry legacy = ctx.getKnowledgeService().findById("legacy-no-rev").orElseThrow();
        legacy.setContentMarkdown("V4 更新后内容");
        ctx.getKnowledgeService().saveEntry(legacy, "V4 首次修改");
        List<KnowledgeRevision> legacyRevs = ctx.getKnowledgeService().listRevisions("legacy-no-rev");
        assertEquals(2, legacyRevs.size(), "Pre-V4 entry edit must auto-archive baseline v1 before saving v2");
        assertEquals("原始 V3 内容", legacyRevs.get(1).contentMarkdown());
        assertEquals("V4 更新后内容", legacyRevs.get(0).contentMarkdown());
    }

    @Test
    void p32_duplicateDetectionAndImportDecisions() {
        KnowledgeEntry existing = createManual("订单服务 2.4.0 升级手册", "order-service", "2.4.0",
                KnowledgeStatus.VERIFIED, SAMPLE_MANUAL_V1);

        // 1. Identical content hash
        List<KnowledgeDuplicateMatch> hashDup = ctx.getKnowledgeService().detectDuplicates(
                "另一个名字", "other-app", "9.9", SAMPLE_MANUAL_V1);
        assertFalse(hashDup.isEmpty());
        assertEquals(KnowledgeDuplicateMatch.MatchType.IDENTICAL_CONTENT_HASH, hashDup.get(0).matchType());

        // 2. Exact title
        List<KnowledgeDuplicateMatch> titleDup = ctx.getKnowledgeService().detectDuplicates(
                "订单服务 2.4.0 升级手册", "other-app", "1.0", "完全不同的短文本");
        assertFalse(titleDup.isEmpty());
        assertEquals(KnowledgeDuplicateMatch.MatchType.EXACT_TITLE, titleDup.get(0).matchType());

        // 3. Same app + version
        List<KnowledgeDuplicateMatch> appVerDup = ctx.getKnowledgeService().detectDuplicates(
                "不同标题", "order-service", "2.4.0", "不同短文本");
        assertFalse(appVerDup.isEmpty());
        assertEquals(KnowledgeDuplicateMatch.MatchType.SAME_APP_AND_VERSION, appVerDup.get(0).matchType());

        // 4. Similar content (minor tweak)
        String tweaked = SAMPLE_MANUAL_V1 + "\n# 小幅微调注释\n";
        List<KnowledgeDuplicateMatch> simDup = ctx.getKnowledgeService().detectDuplicates(
                "新版订单手册", "another-app", "2.5.0", tweaked);
        assertFalse(simDup.isEmpty());
        assertEquals(KnowledgeDuplicateMatch.MatchType.SIMILAR_CONTENT, simDup.get(0).matchType());

        ParsedDocument parsed = new ParsedDocument(
                "订单服务 2.4.0 升级手册", "order-service", "2.4.0", List.of("prod-order-01"),
                tweaked, "order-upgrade.md", "Markdown", List.of());

        // Decision A: SKIP_CANCEL
        assertNull(ctx.getKnowledgeService().importParsedDocumentWithDecision(
                parsed, "order-service", List.of(), KnowledgeStatus.DRAFT,
                titleDup.get(0), KnowledgeDuplicateMatch.DuplicateImportAction.SKIP_CANCEL));
        assertEquals(1, ctx.getKnowledgeService().listAll().size());

        // Decision B: REPLACE_EXISTING_AS_DRAFT -> updates existing entry as DRAFT and preserves old revision
        KnowledgeService.SaveResult replaced = ctx.getKnowledgeService().importParsedDocumentWithDecision(
                parsed, "order-service", List.of(), KnowledgeStatus.VERIFIED,
                titleDup.get(0), KnowledgeDuplicateMatch.DuplicateImportAction.REPLACE_EXISTING_AS_DRAFT);
        assertNotNull(replaced);
        assertEquals(existing.getId(), replaced.entry().getId());
        assertEquals(KnowledgeStatus.DRAFT, replaced.entry().getStatus());
        assertEquals(2, replaced.entry().getCurrentVersion());
        assertEquals(2, ctx.getKnowledgeService().listRevisions(existing.getId()).size());

        // Decision C: CREATE_NEW_VERSION -> creates separate entry
        KnowledgeService.SaveResult newVer = ctx.getKnowledgeService().importParsedDocumentWithDecision(
                parsed, "order-service", List.of(), KnowledgeStatus.DRAFT,
                titleDup.get(0), KnowledgeDuplicateMatch.DuplicateImportAction.CREATE_NEW_VERSION);
        assertNotNull(newVer);
        assertNotEquals(existing.getId(), newVer.entry().getId());
        assertTrue(newVer.entry().getTitle().contains("导入新版"));
        assertEquals(2, ctx.getKnowledgeService().listAll().size());
    }

    @Test
    void p32_fullZipBackupExcludesAllCredentialsVerifiesChecksumAndRestoresAtomically() throws Exception {
        // Store sensitive credentials in vault + profiles
        String secretSshPass = "SUPER-SECRET-SSH-PASS-999!";
        String secretApiKey = "sk-SUPER-SECRET-API-KEY-888";
        ctx.getServerConnectionService().saveServerPassword(prodServer.getId(), secretSshPass, true);

        AiProviderProfile provider = ctx.getAiProviderService().createPreset(AiProviderType.DEEPSEEK);
        provider.setName("My-DeepSeek");
        ctx.getAiProviderService().saveProvider(provider, secretApiKey);

        // Store KB entries + revisions + non-sensitive settings
        KnowledgeEntry e1 = createManual("Nginx 升级手册", "nginx", "1.26", KnowledgeStatus.VERIFIED, "nginx v1");
        e1.setContentMarkdown("nginx v2 updated");
        ctx.getKnowledgeService().saveEntry(e1, "更新到 v2");
        KnowledgeEntry e2 = createManual("PostgreSQL 升级手册", "postgres", "16.4", KnowledgeStatus.DRAFT, "pg upgrade");
        ctx.getAppSettingRepository().set(AppSettingRepository.KEY_RAG_TOP_K, "8");
        ctx.getAppSettingRepository().set(AppSettingRepository.KEY_BACKUP_RETENTION_DAYS, "14");

        // Export ZIP backup
        Path backupZip = tempDir.resolve("kb-backup.zip");
        KnowledgeBackupService.BackupManifest manifest = ctx.getKnowledgeBackupService().exportBackup(backupZip);
        assertTrue(Files.isRegularFile(backupZip));
        assertTrue(manifest.excludesCredentials());
        assertEquals(2, manifest.entryCount());
        assertEquals(3, manifest.revisionCount());

        // Verify ZERO credentials or vault files appear anywhere in the backup ZIP
        try (ZipFile zf = new ZipFile(backupZip.toFile(), StandardCharsets.UTF_8)) {
            var en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry ze = en.nextElement();
                String name = ze.getName().toLowerCase();
                assertFalse(name.contains("vault") || name.contains("secret") || name.contains("key"),
                        "Backup ZIP must not include secret/vault files: " + ze.getName());
                String content = new String(zf.getInputStream(ze).readAllBytes(), StandardCharsets.UTF_8);
                assertFalse(content.contains(secretSshPass), "Backup ZIP must NEVER contain SSH password");
                assertFalse(content.contains(secretApiKey), "Backup ZIP must NEVER contain AI API key");
            }
        }

        // Inspect backup preview
        KnowledgeBackupPreview preview = ctx.getKnowledgeBackupService().inspectBackup(backupZip);
        assertEquals(2, preview.backupEntryCount());
        assertEquals(3, preview.backupRevisionCount());
        assertEquals(2, preview.currentLocalEntryCount());
        assertEquals(2, preview.overlappingEntryTitles().size());
        assertTrue(preview.excludesCredentials());

        // Tamper 1 byte in entries.json -> MUST fail SHA-256 verification and reject restore
        Path tamperedZip = tempDir.resolve("kb-backup-tampered.zip");
        try (ZipFile srcZip = new ZipFile(backupZip.toFile(), StandardCharsets.UTF_8);
             ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(tamperedZip), StandardCharsets.UTF_8)) {
            var en = srcZip.entries();
            while (en.hasMoreElements()) {
                ZipEntry ze = en.nextElement();
                byte[] bytes = srcZip.getInputStream(ze).readAllBytes();
                if ("entries.json".equals(ze.getName())) {
                    String s = new String(bytes, StandardCharsets.UTF_8) + " ";
                    bytes = s.getBytes(StandardCharsets.UTF_8);
                }
                zos.putNextEntry(new ZipEntry(ze.getName()));
                zos.write(bytes);
                zos.closeEntry();
            }
        }
        assertThrows(IOException.class, () -> ctx.getKnowledgeBackupService().inspectBackup(tamperedZip));
        assertThrows(IOException.class, () -> ctx.getKnowledgeBackupService().restoreBackup(tamperedZip));

        // Mutate local KB & settings, then restore from valid backup
        ctx.getKnowledgeService().deleteEntry(e2.getId());
        ctx.getAppSettingRepository().set(AppSettingRepository.KEY_RAG_TOP_K, "3");
        assertEquals(1, ctx.getKnowledgeService().listAll().size());

        KnowledgeBackupService.RestoreResult restored = ctx.getKnowledgeBackupService().restoreBackup(backupZip);
        assertEquals(2, restored.restoredEntries());
        assertEquals(3, restored.restoredRevisions());
        assertEquals(2, ctx.getKnowledgeService().listAll().size());
        assertEquals(2, ctx.getKnowledgeService().listRevisions(e1.getId()).size());
        assertEquals("8", ctx.getAppSettingRepository().get(AppSettingRepository.KEY_RAG_TOP_K).orElse(""));

        // Credentials & servers remain completely untouched!
        assertEquals(secretSshPass, ctx.getServerConnectionService().getSessionPassword(prodServer.getId()).orElse(""));
        assertEquals(secretApiKey, ctx.getAiProviderService().getSessionApiKey(provider.getId()).orElse(""));
    }

    // ===================== P3-3: MULTI-TURN CONTEXT, FEEDBACK & MISSED QUERIES =====================

    @Test
    void p33_multiTurnContextPolicyEnforcementCommandPreservationMissedQueriesAndFeedback() throws Exception {
        // 1. Unit test status policy enforcement & command block preservation under tight budget
        String cmdBlock = "```bash\ncp /opt/order-service/app.jar /opt/backup/app.jar.bak\nsystemctl restart order-service\n```";
        String longProse = "这是一段非常详细的背景说明文字。".repeat(250);
        ConversationTurn verifiedTurn1 = new ConversationTurn(
                "如何安全升级订单服务 2.4.0？",
                longProse + "\n" + cmdBlock + "\n升级前务必检查磁盘空间。",
                List.of("[REF-1] 订单服务 2.4.0 升级手册 (已验证)"),
                Set.of(KnowledgeStatus.VERIFIED),
                true,
                Instant.now().minusSeconds(120));
        ConversationTurn draftTurn2 = new ConversationTurn(
                "草稿里提到的临时补丁怎么打？",
                "草稿内容不应泄漏到未开启草稿的后续提问。\n```bash\necho draft-only-cmd\n```",
                List.of("[REF-1] 草稿补丁 (草稿)"),
                Set.of(KnowledgeStatus.DRAFT),
                false,
                Instant.now().minusSeconds(60));
        ConversationTurn outdatedTurn3 = new ConversationTurn(
                "旧版 1.0 路径是什么？",
                "过时内容不应泄漏。\n```bash\necho outdated-only-cmd\n```",
                List.of("[REF-1] 历史文档 (已过时)"),
                Set.of(KnowledgeStatus.OUTDATED),
                false,
                Instant.now().minusSeconds(30));

        // With includeDrafts=false, includeOutdated=false -> draft & outdated turns MUST be filtered out!
        String strictBlock = RagService.buildMultiTurnContextBlock(
                List.of(verifiedTurn1, draftTurn2, outdatedTurn3), false, false, 1600);
        assertTrue(strictBlock.contains("如何安全升级订单服务 2.4.0？"), "Original question must be preserved");
        assertTrue(strictBlock.contains(cmdBlock), "Fenced command block must NEVER be truncated");
        assertFalse(strictBlock.contains("draft-only-cmd"), "DRAFT turn must not leak when includeDrafts=false");
        assertFalse(strictBlock.contains("outdated-only-cmd"), "OUTDATED turn must not leak when includeOutdated=false");

        // With includeDrafts=true -> draft turn is included and still marked non-verified
        String withDraftBlock = RagService.buildMultiTurnContextBlock(
                List.of(verifiedTurn1, draftTurn2), true, false, 2400);
        assertTrue(withDraftBlock.contains("draft-only-cmd"));
        assertTrue(withDraftBlock.contains("非已验证知识库依据"));

        // 2. End-to-end RagService multi-turn + missed queries + local feedback
        createManual("订单服务 2.4.0 升级手册", "order-service", "2.4.0", KnowledgeStatus.VERIFIED, SAMPLE_MANUAL_V1);

        AtomicReference<String> lastCapturedRequestBody = new AtomicReference<>("");
        HttpServer mockAi = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            mockAi.createContext("/v1/chat/completions", exchange -> {
                String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                lastCapturedRequestBody.set(reqBody);
                String reply = "## 1. 简短结论\\n请按手册 [REF-1] 执行。\\n"
                        + "## 2. 操作步骤\\n依据 [REF-1] 恢复备份并重启：\\n"
                        + "```bash\\ncp /opt/backup/app.jar.bak /opt/order-service/app.jar\\nsystemctl restart order-service\\n```\\n"
                        + "## 3. 引用来源\\n[REF-1]";
                byte[] resp = ("{\"choices\":[{\"message\":{\"content\":\"" + reply + "\"}}]}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(resp);
                }
            });
            mockAi.start();

            AiProviderProfile chat = ctx.getAiProviderService().createPreset(AiProviderType.CUSTOM_OPENAI);
            chat.setName("Mock-Chat");
            chat.setChatBaseUrl("http://127.0.0.1:" + mockAi.getAddress().getPort() + "/v1");
            chat.setChatModel("mock-model");
            ctx.getAiProviderService().saveProvider(chat, "mock-key");
            ctx.getAiProviderService().setActiveChatProvider(chat.getId());

            // Turn 1
            RagAnswer turn1 = ctx.getRagService().ask(new RagQueryRequest(
                    "如何把 order-service 升级到 2.4.0？", "", "", "", false));
            assertTrue(turn1.verifiedKnowledgeUsed());

            // Turn 2 follow-up carrying Turn 1 history
            RagAnswer turn2 = ctx.getRagService().ask(new RagQueryRequest(
                    "如果重启失败怎么回滚？", "", "", "", false, false, false,
                    List.of(ConversationTurn.fromAnswer(turn1))));
            assertTrue(turn2.verifiedKnowledgeUsed(), "Follow-up with valid [REF-1] citation must stay verified");
            assertTrue(lastCapturedRequestBody.get().contains("<conversation_context"),
                    "Follow-up request to LLM must include structured multi-turn context");
            assertTrue(lastCapturedRequestBody.get().contains("systemctl restart order-service"),
                    "Follow-up context must preserve full command block from prior turn");

            // Missed query recorded twice -> hitCount == 2
            RagAnswer miss1 = ctx.getRagService().ask(new RagQueryRequest(
                    "如何配置不存在的量子数据库集群？", "quantum-db", "", "", false));
            assertEquals(RagSearchMode.NO_KNOWLEDGE, miss1.searchMode());
            RagAnswer miss2 = ctx.getRagService().ask(new RagQueryRequest(
                    "如何配置不存在的量子数据库集群？", "quantum-db", "", "", false));
            assertEquals(RagSearchMode.NO_KNOWLEDGE, miss2.searchMode());

            List<RagMissedQueryRecord> missedList = ctx.getRagService().listMissedQueries(20);
            assertEquals(1, missedList.size());
            assertEquals(2, missedList.get(0).hitCount());
            assertEquals("quantum-db", missedList.get(0).appFilter());

            ctx.getRagService().markMissedQueryResolved(missedList.get(0).id(), "entry-123");
            assertTrue(ctx.getRagService().listMissedQueries(20).isEmpty());

            // Local feedback persistence & Markdown export
            RagFeedbackRecord fb1 = ctx.getRagService().submitFeedback(turn2, FeedbackType.ACCURATE, "");
            RagFeedbackRecord fb2 = ctx.getRagService().submitFeedback(turn2, FeedbackType.MISSING_PREREQUISITE, "漏了磁盘空间说明");
            assertNotNull(fb1.id());
            assertEquals(2, ctx.getRagService().listRecentFeedback(20).size());

            Path exportFile = tempDir.resolve("feedback-export.md");
            int exported = ctx.getRagService().exportLocalFeedback(exportFile);
            assertEquals(2, exported);
            String md = Files.readString(exportFile, StandardCharsets.UTF_8);
            assertTrue(md.contains("缺少前置条件"));
            assertTrue(md.contains("漏了磁盘空间说明"));
        } finally {
            mockAi.stop(0);
        }
    }

    // ===================== V3 -> V4 MIGRATION BACKUP TEST =====================

    @Test
    void v3ToV4MigrationCreatesVerifiedPreV4BackupAndPreservesData() throws Exception {
        Path migDir = tempDir.resolve("v3-to-v4");
        Files.createDirectories(migDir);
        Path dbPath = migDir.resolve("data.db");

        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
             Statement stmt = conn.createStatement()) {
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS schema_version (
                        version INTEGER PRIMARY KEY,
                        description TEXT NOT NULL,
                        applied_at TEXT NOT NULL
                    )
                    """);
            for (String res : List.of("/db/migration/V1__init.sql", "/db/migration/V2__upload_history.sql",
                    "/db/migration/V3__recoverable_publish_plan.sql")) {
                try (InputStream in = getClass().getResourceAsStream(res)) {
                    assertNotNull(in, "Missing migration resource: " + res);
                    String sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                    for (String s : sql.split(";")) {
                        String cleaned = s.replaceAll("(?m)^--.*$", "").trim();
                        if (!cleaned.isEmpty()) stmt.execute(cleaned);
                    }
                }
            }
            stmt.execute("INSERT INTO schema_version(version, description, applied_at) VALUES (1, 'v1', '2026-01-01T00:00:00Z')");
            stmt.execute("INSERT INTO schema_version(version, description, applied_at) VALUES (2, 'v2', '2026-02-01T00:00:00Z')");
            stmt.execute("INSERT INTO schema_version(version, description, applied_at) VALUES (3, 'v3', '2026-03-01T00:00:00Z')");
            stmt.execute("""
                    INSERT INTO knowledge_entry (id, title, app_name, server_tags, applicable_version, status, content_markdown, source, notes, created_at, updated_at)
                    VALUES ('legacy-e1', 'V3旧手册', 'legacy', '["srv1"]', '1.0', 'VERIFIED', 'V3正文', 'MANUAL', '', '2026-03-01T00:00:00Z', '2026-03-01T00:00:00Z')
                    """);
        }

        // Run migrator -> V3 -> V4
        new SchemaMigrator(new DatabaseManager(dbPath)).migrate();

        Path preV4Backup = migDir.resolve("data.db.pre-v4.bak");
        assertTrue(Files.isRegularFile(preV4Backup), "V3->V4 migration must create data.db.pre-v4.bak");

        SQLiteConfig ro = new SQLiteConfig();
        ro.setReadOnly(true);
        try (Connection bConn = DriverManager.getConnection("jdbc:sqlite:" + preV4Backup, ro.toProperties());
             Statement bStmt = bConn.createStatement()) {
            try (ResultSet rs = bStmt.executeQuery("PRAGMA integrity_check")) {
                assertTrue(rs.next());
                assertEquals("ok", rs.getString(1).toLowerCase());
            }
            try (ResultSet rs = bStmt.executeQuery("SELECT MAX(version) FROM schema_version")) {
                assertTrue(rs.next());
                assertEquals(3, rs.getInt(1));
            }
        }

        // Verify live DB reached V4 and preserved legacy entry with default current_version=1
        AppContext upgraded = new AppContext(migDir);
        try {
            KnowledgeEntry preserved = upgraded.getKnowledgeService().findById("legacy-e1").orElseThrow();
            assertEquals("V3旧手册", preserved.getTitle());
            assertEquals(1, preserved.getCurrentVersion());
        } finally {
            upgraded.shutdown();
        }
    }
}
