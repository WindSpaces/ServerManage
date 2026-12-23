package com.opsassistant;

import com.opsassistant.app.AppContext;
import com.opsassistant.domain.ai.AiProviderProfile;
import com.opsassistant.domain.ai.AiProviderType;
import com.opsassistant.domain.ai.CitationValidationResult;
import com.opsassistant.domain.ai.CitationValidationStatus;
import com.opsassistant.domain.ai.RagAnswer;
import com.opsassistant.domain.ai.RagQueryRequest;
import com.opsassistant.domain.knowledge.KnowledgeEntry;
import com.opsassistant.domain.knowledge.KnowledgeStatus;
import com.opsassistant.domain.server.AuthType;
import com.opsassistant.domain.server.HostKeyInfo;
import com.opsassistant.domain.server.ServerProfile;
import com.opsassistant.domain.transfer.ConflictDecision;
import com.opsassistant.domain.transfer.HistoryPurgeResult;
import com.opsassistant.domain.transfer.PublishPhase;
import com.opsassistant.domain.transfer.PublishRecoveryInspection;
import com.opsassistant.domain.transfer.ResumeMode;
import com.opsassistant.domain.transfer.SafeUploadResult;
import com.opsassistant.domain.transfer.UploadJobRecord;
import com.opsassistant.domain.transfer.UploadStatus;
import com.opsassistant.domain.transfer.UploadTask;
import com.opsassistant.domain.transfer.UploadVerificationMethod;
import com.opsassistant.domain.transfer.UploadVerificationStatus;
import com.opsassistant.infrastructure.persistence.DatabaseBackupStrategy;
import com.opsassistant.infrastructure.persistence.DatabaseManager;
import com.opsassistant.infrastructure.persistence.SchemaMigrator;
import com.opsassistant.infrastructure.rag.CitationValidator;
import com.opsassistant.infrastructure.sftp.HostKeyPromptCallback;
import com.opsassistant.infrastructure.sftp.LocalAtomicFileOps;
import com.opsassistant.infrastructure.sftp.MinaSftpGateway;
import com.opsassistant.infrastructure.sftp.RemoteTempBackupNaming;
import com.opsassistant.infrastructure.sftp.SftpException;
import com.opsassistant.support.EmbeddedSshdLifecycle;
import com.opsassistant.support.FaultInjectingSftpHarness;
import com.opsassistant.ui.view.KnowledgeBaseView;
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
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end verification suite for all v1.4.1 review hardening gates:
 * - R2-REQ-001: Recoverable overwrite publish state machine & crash recovery
 * - R2-REQ-002: Server-bound history re-upload & explicit cross-server upload
 * - R2-REQ-003: Strict SHA-256 resume mode vs explicit size-only degraded mode
 * - R2-REQ-004: INCOMPLETE_CITATIONS status, explicit general advice & anti-bypass re-validation
 * - R2-REQ-005: Protected pending recovery/temp records immune to history expiry & backup cleanup
 * - R2-REQ-006: Mandatory SQLite consistent migration backup & integrity verification
 * - R2-REQ-009: Zero uncaught exceptions during embedded SSHD shutdown
 */
class R2SecurityHardeningTest {

    @TempDir
    Path tempDir;

    private FaultInjectingSftpHarness harness;
    private AppContext ctx;
    private ServerProfile serverA;
    private ServerProfile serverB;

    @BeforeEach
    void setUp() throws Exception {
        harness = new FaultInjectingSftpHarness(tempDir);
        ctx = new AppContext(tempDir.resolve("app-data"));
        Files.createDirectories(harness.getSftpRoot().resolve("releases"));

        serverA = new ServerProfile();
        serverA.setName("prod-server-A");
        serverA.setHost("127.0.0.1");
        serverA.setPort(harness.getPort());
        serverA.setUsername("testuser");
        serverA.setAuthType(AuthType.PASSWORD);
        ctx.getServerConnectionService().saveProfile(serverA);

        serverB = new ServerProfile();
        serverB.setName("staging-server-B");
        serverB.setHost("127.0.0.1");
        serverB.setPort(harness.getPort());
        serverB.setUsername("testuser");
        serverB.setAuthType(AuthType.PASSWORD);
        ctx.getServerConnectionService().saveProfile(serverB);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (ctx != null) ctx.shutdown();
        if (harness != null) harness.close();
    }

    private void connectTo(ServerProfile profile, boolean allowServerExtensions) {
        ctx.getServerConnectionService().setGatewayFactory(
                () -> new MinaSftpGateway(LocalAtomicFileOps.defaultOps(), allowServerExtensions));
        ctx.getServerConnectionService().connect(profile, "testpass", null, new HostKeyPromptCallback() {
            @Override public boolean confirmUnknownHostKey(HostKeyInfo info) { return true; }
            @Override public void onHostKeyMismatch(HostKeyInfo info) {}
            @Override public void onHostKeyAccepted(HostKeyInfo info) {}
        });
    }

    private void waitTerminal(UploadTask task) throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        ctx.getFileUploadService().addTaskListener(t -> {
            if (t.getId().equals(task.getId()) && !t.getStatus().isActive()) {
                latch.countDown();
            }
        });
        if (!task.getStatus().isActive()) return;
        assertTrue(latch.await(15, TimeUnit.SECONDS), "Task did not finish in time: " + task.getStatus());
    }

    // ===================== R2-REQ-001: RECOVERABLE PUBLISH PLAN =====================

    @Test
    void r2Req001_nonBackupOverwriteRefusedWhenServerLacksAtomicOverwrite() throws Exception {
        connectTo(serverA, false); // No posix-rename / SFTP v5 atomic overwrite
        Path remoteTarget = harness.getSftpRoot().resolve("releases/strict.jar");
        byte[] oldBytes = "ORIGINAL_MUST_NOT_BE_TOUCHED".getBytes(StandardCharsets.UTF_8);
        Files.write(remoteTarget, oldBytes);

        Path localNew = tempDir.resolve("strict.jar");
        Files.writeString(localNew, "NEW_CONTENT_NO_BACKUP");
        ctx.getFileUploadService().setConflictResolver((t, s) -> ConflictDecision.overwrite(false));

        UploadTask task = ctx.getFileUploadService().enqueueFiles(List.of(localNew), "/releases").get(0);
        waitTerminal(task);

        assertEquals(UploadStatus.FAILED, task.getStatus());
        assertTrue(task.getErrorSummary().contains("不支持原子覆盖"));
        assertArrayEquals(oldBytes, Files.readAllBytes(remoteTarget),
                "Original file must stay untouched when non-backup overwrite is refused");
    }

    @Test
    void r2Req001_dbPersistFailureBeforeBackupAbortsAndNeverModifiesOriginal() throws Exception {
        connectTo(serverA, false);
        Path remoteTarget = harness.getSftpRoot().resolve("releases/db-fail.jar");
        byte[] oldBytes = "ORIGINAL_SAFE_CONTENT".getBytes(StandardCharsets.UTF_8);
        Files.write(remoteTarget, oldBytes);

        Path localNew = tempDir.resolve("db-fail.jar");
        Files.writeString(localNew, "NEW_UNPUBLISHED_CONTENT");
        ctx.getFileUploadService().setConflictResolver((t, s) -> ConflictDecision.overwrite(true));
        ctx.getFileUploadService().setPrePublishPersistHook(cp -> {
            if (cp.phase() == PublishPhase.BACKUP_CREATING) {
                throw new IllegalStateException("Simulated SQLite write failure");
            }
        });

        UploadTask task = ctx.getFileUploadService().enqueueFiles(List.of(localNew), "/releases").get(0);
        waitTerminal(task);

        assertEquals(UploadStatus.FAILED, task.getStatus());
        assertTrue(task.getErrorSummary().contains("无法记录可恢复发布状态，原文件未修改"));
        assertArrayEquals(oldBytes, Files.readAllBytes(remoteTarget),
                "Original file must NEVER be moved or modified when publish plan persistence fails");
        try (var list = Files.list(harness.getSftpRoot().resolve("releases"))) {
            assertTrue(list.noneMatch(p -> p.getFileName().toString().startsWith(".servermanage-backup-")),
                    "No backup should have been created after DB persistence failed");
        }
    }

    @Test
    void r2Req001_disconnectBetweenTwoRenamesPersistsNeedRecoveryProtectsBackupAndRecovers() throws Exception {
        connectTo(serverA, false); // Force universal two-phase rename path
        Path remoteTarget = harness.getSftpRoot().resolve("releases/prod-api.jar");
        byte[] oldBytes = "PROD_API_V1_ORIGINAL".getBytes(StandardCharsets.UTF_8);
        byte[] newBytes = "PROD_API_V2_NEW_RELEASE".getBytes(StandardCharsets.UTF_8);
        Files.write(remoteTarget, oldBytes);

        Path localNew = tempDir.resolve("prod-api.jar");
        Files.write(localNew, newBytes);

        ctx.getFileUploadService().setConflictResolver((t, s) -> ConflictDecision.overwrite(true));
        // Inject session disconnect right on the SECOND rename (temp -> prod-api.jar) so immediate rollback fails
        harness.injectDisconnectDuringPublishRenameTo("prod-api.jar");

        UploadTask task = ctx.getFileUploadService().enqueueFiles(List.of(localNew), "/releases").get(0);
        waitTerminal(task);

        assertEquals(UploadStatus.FAILED, task.getStatus());
        assertFalse(Files.exists(remoteTarget), "Target was moved to backup before disconnect");

        UploadJobRecord persisted = ctx.getUploadJobRepository().findById(task.getId()).orElseThrow();
        assertEquals(PublishPhase.NEED_RECOVERY, persisted.publishPhase());
        assertTrue(persisted.recoveryRequired());
        assertNotNull(persisted.backupRemotePath(), "Durable backup path must be persisted");
        assertNotNull(persisted.tempRemotePath(), "Temp path must remain recorded for recovery choice");
        assertEquals(1, ctx.getFileUploadService().listUnresolvedRecoveryJobs().size());

        // Reconnect and verify expired-backup cleanup PROTECTS this backup while recovery is pending!
        harness.resetFaults();
        connectTo(serverA, false);
        List<String> cleanedBeforeRecovery = ctx.getFileUploadService()
                .cleanupExpiredBackups("/releases", Instant.now().plus(30, ChronoUnit.DAYS));
        assertTrue(cleanedBeforeRecovery.isEmpty(),
                "Expired backup cleanup MUST NOT remove a backup belonging to an unresolved recovery plan");

        // Inspect live state -> TARGET_MISSING_AND_BACKUP_EXISTS
        PublishRecoveryInspection inspection = ctx.getFileUploadService().inspectPublishRecovery(persisted);
        assertEquals(PublishRecoveryInspection.Scenario.TARGET_MISSING_AND_BACKUP_EXISTS, inspection.scenario());
        assertFalse(inspection.targetExists());
        assertTrue(inspection.backupExists());
        assertTrue(inspection.tempExists());

        // Execute user-approved Restore Backup recovery
        ctx.getFileUploadService().recoverRestoreBackup(persisted, false);

        assertArrayEquals(oldBytes, Files.readAllBytes(remoteTarget),
                "Restoring from persisted backup must recover exact original file bytes");
        UploadJobRecord afterRecovery = ctx.getUploadJobRepository().findById(task.getId()).orElseThrow();
        assertFalse(afterRecovery.recoveryRequired());
        assertFalse(afterRecovery.needsPublishRecovery());
        assertTrue(ctx.getFileUploadService().listUnresolvedRecoveryJobs().isEmpty());
    }

    @Test
    void r2Req001_simulatedCrashAtBackupReadyEscalatesOnRestartAndSupportsContinuePublish() throws Exception {
        byte[] oldBytes = "OLD_BEFORE_CRASH".getBytes(StandardCharsets.UTF_8);
        byte[] newBytes = "NEW_VERIFIED_BEFORE_CRASH".getBytes(StandardCharsets.UTF_8);

        Path localNew = tempDir.resolve("crash-svc.jar");
        Files.write(localNew, newBytes);

        // Simulate state left on disk & DB after hard process crash at BACKUP_READY (target moved to backup, temp ready)
        String backupRemote = RemoteTempBackupNaming.newRemoteBackupPath("/releases/crash-svc.jar", Instant.now());
        String tempRemote = RemoteTempBackupNaming.newRemoteUploadTempPath("/releases/crash-svc.jar");
        Files.write(harness.getSftpRoot().resolve(backupRemote.substring(1)), oldBytes);
        Files.write(harness.getSftpRoot().resolve(tempRemote.substring(1)), newBytes);

        UploadJobRecord crashedAtBackupReady = new UploadJobRecord(
                "crash-publish-001", null, serverA.getId(), serverA.getName(),
                localNew.toAbsolutePath().toString(), Files.getLastModifiedTime(localNew).toMillis(),
                "/releases", "crash-svc.jar", newBytes.length, newBytes.length,
                tempRemote, backupRemote, "REPLACING",
                UploadVerificationStatus.SIZE_VERIFIED, null, null, UploadVerificationMethod.SIZE_ONLY,
                Instant.now().minus(5, ChronoUnit.MINUTES), Instant.now().minus(5, ChronoUnit.MINUTES), null, "",
                PublishPhase.BACKUP_READY, true, "/releases/crash-svc.jar", false, null, Instant.now()
        );
        ctx.getUploadJobRepository().save(crashedAtBackupReady);

        // Restart AppContext -> startup must escalate BACKUP_READY to NEED_RECOVERY + recovery_required=1
        ctx.shutdown();
        ctx = new AppContext(tempDir.resolve("app-data"));

        UploadJobRecord recovered = ctx.getUploadJobRepository().findById("crash-publish-001").orElseThrow();
        assertEquals("INTERRUPTED", recovered.status());
        assertEquals(PublishPhase.NEED_RECOVERY, recovered.publishPhase());
        assertTrue(recovered.recoveryRequired());

        connectTo(serverA, true);
        PublishRecoveryInspection inspection = ctx.getFileUploadService().inspectPublishRecovery(recovered);
        assertEquals(PublishRecoveryInspection.Scenario.TARGET_MISSING_AND_BACKUP_EXISTS, inspection.scenario());

        // User explicitly chooses Continue Publish
        SafeUploadResult publishRes = ctx.getFileUploadService().recoverContinuePublish(recovered);
        assertTrue(publishRes.published());
        assertArrayEquals(newBytes, Files.readAllBytes(harness.getSftpRoot().resolve("releases/crash-svc.jar")));
        assertTrue(Files.exists(harness.getSftpRoot().resolve(backupRemote.substring(1))),
                "Backup must still be retained after continue-publish");

        UploadJobRecord finalized = ctx.getUploadJobRepository().findById("crash-publish-001").orElseThrow();
        assertFalse(finalized.recoveryRequired());
        assertEquals(PublishPhase.COMPLETED, finalized.publishPhase());
    }

    // ===================== R2-REQ-002: SERVER-BOUND HISTORY REUPLOAD =====================

    @Test
    void r2Req002_reuploadRejectsDifferentServerAndCrossServerPreservesOriginalRecord() throws Exception {
        connectTo(serverA, true);
        Path local = tempDir.resolve("bound-file.yml");
        Files.writeString(local, "env: prod-A");

        UploadTask initial = ctx.getFileUploadService().enqueueFiles(List.of(local), "/releases").get(0);
        waitTerminal(initial);
        UploadJobRecord recordFromA = ctx.getUploadJobRepository().findById(initial.getId()).orElseThrow();

        // 1. Same server re-upload succeeds and triggers conflict check
        AtomicBoolean conflictTriggered = new AtomicBoolean(false);
        ctx.getFileUploadService().setConflictResolver((t, s) -> {
            conflictTriggered.set(true);
            return ConflictDecision.skip();
        });
        UploadTask sameSrv = ctx.getFileUploadService().reuploadFromHistory(recordFromA);
        waitTerminal(sameSrv);
        assertTrue(conflictTriggered.get(), "Same-server reupload must still run conflict check");

        // 2. Switch to Server B -> default reuploadFromHistory MUST be rejected!
        ctx.getServerConnectionService().disconnect();
        connectTo(serverB, true);
        SftpException mismatch = assertThrows(SftpException.class,
                () -> ctx.getFileUploadService().reuploadFromHistory(recordFromA));
        assertTrue(mismatch.getUserMessage().contains("prod-server-A"));
        assertTrue(mismatch.getUserMessage().contains("staging-server-B"));
        assertTrue(mismatch.getUserMessage().contains("上传到当前服务器"));

        // 3. Legacy record missing server_id MUST also be rejected
        UploadJobRecord legacyNoSrv = new UploadJobRecord(
                "legacy-no-srv", null, null, "旧记录",
                local.toAbsolutePath().toString(), 0L, "/releases", "bound-file.yml",
                11, 11, null, null, "COMPLETED",
                UploadVerificationStatus.SIZE_VERIFIED, null, null, UploadVerificationMethod.SIZE_ONLY,
                Instant.now(), Instant.now(), Instant.now(), "ok"
        );
        assertThrows(SftpException.class, () -> ctx.getFileUploadService().reuploadFromHistory(legacyNoSrv));

        // 4. Explicit cross-server upload to Server B creates new task for B without altering recordFromA!
        UploadTask crossTask = ctx.getFileUploadService().uploadHistoryFileToCurrentServer(
                recordFromA, "/releases", "cross-copied-on-B.yml");
        waitTerminal(crossTask);
        assertEquals(UploadStatus.COMPLETED, crossTask.getStatus());
        assertEquals(serverB.getId(), crossTask.getServerId());
        assertEquals("env: prod-A", Files.readString(harness.getSftpRoot().resolve("releases/cross-copied-on-B.yml")));

        // Verify original recordFromA still points to serverA unchanged
        UploadJobRecord originalReloaded = ctx.getUploadJobRepository().findById(recordFromA.id()).orElseThrow();
        assertEquals(serverA.getId(), originalReloaded.serverId());
        assertEquals("prod-server-A", originalReloaded.serverNameSnapshot());
    }

    // ===================== R2-REQ-003: STRICT RESUME CONTENT VERIFICATION =====================

    @Test
    void r2Req003_resumeBlocksCorruptedPrefixEnforcesSha256GateAndLabelsSizeOnlyExplicitly() throws Exception {
        connectTo(serverA, true);
        Path local = tempDir.resolve("resume-integrity.bin");
        byte[] fullPayload = new byte[96 * 1024];
        for (int i = 0; i < fullPayload.length; i++) {
            fullPayload[i] = (byte) ((i * 17 + 3) & 0xFF);
        }
        Files.write(local, fullPayload);
        long mtime = Files.getLastModifiedTime(local).toMillis();

        // Prepare existing remote target that must stay intact if corrupted resume fails
        Path remoteTarget = harness.getSftpRoot().resolve("releases/resume-integrity.bin");
        byte[] oldTargetBytes = "KEEP_ORIGINAL_SAFE".getBytes(StandardCharsets.UTF_8);
        Files.write(remoteTarget, oldTargetBytes);
        ctx.getFileUploadService().setConflictResolver((t, s) -> ConflictDecision.overwrite(true));

        // Build remote .part whose first 32 KB has a 1-byte corruption (final appended size will STILL match 96 KB!)
        byte[] corruptedPrefix = Arrays.copyOf(fullPayload, 32 * 1024);
        corruptedPrefix[100] ^= (byte) 0xFF;
        String partialPath = RemoteTempBackupNaming.newRemoteUploadTempPath("/releases/resume-integrity.bin");
        Path partialDisk = harness.getSftpRoot().resolve(partialPath.substring(1));
        Files.write(partialDisk, corruptedPrefix);

        UploadJobRecord interrupted = new UploadJobRecord(
                "resume-corrupt-001", null, serverA.getId(), serverA.getName(),
                local.toAbsolutePath().toString(), mtime,
                "/releases", "resume-integrity.bin", fullPayload.length, corruptedPrefix.length,
                partialPath, null, "INTERRUPTED",
                UploadVerificationStatus.NONE, null, null, UploadVerificationMethod.NONE,
                Instant.now(), Instant.now(), Instant.now(), "interrupted"
        );
        ctx.getUploadJobRepository().save(interrupted);

        // 1. Default SHA-256 OFF -> safe resume unavailable and rejected
        ctx.getFileUploadService().setVerifySha256Enabled(false);
        assertFalse(ctx.getFileUploadService().isSafeResumeAvailable());
        assertThrows(SftpException.class,
                () -> ctx.getFileUploadService().resumeFromHistory(interrupted, ResumeMode.SHA256_VERIFIED));

        // 2. Enable SHA-256 -> corrupted prefix detected after append; publish BLOCKED & original preserved!
        ctx.getFileUploadService().setVerifySha256Enabled(true);
        assertTrue(ctx.getFileUploadService().isSafeResumeAvailable());
        UploadTask corruptResume = ctx.getFileUploadService().resumeFromHistory(interrupted, ResumeMode.SHA256_VERIFIED);
        waitTerminal(corruptResume);
        assertEquals(UploadStatus.FAILED, corruptResume.getStatus());
        assertTrue(corruptResume.getErrorSummary().contains("SHA-256 完整性校验失败"));
        assertArrayEquals(oldTargetBytes, Files.readAllBytes(remoteTarget),
                "Corrupted resumed file MUST NOT be published over existing target");

        // 3. Server lacks SHA-256 support -> strict SHA256_VERIFIED resume MUST block publish (never silent degrade)
        ctx.getServerConnectionService().disconnect();
        connectTo(serverA, false); // Extensions off
        ctx.getFileUploadService().setAllowReadOnlyHashCommand(false);
        assertFalse(ctx.getFileUploadService().isSafeResumeAvailable());

        Files.write(partialDisk, Arrays.copyOf(fullPayload, 32 * 1024));
        UploadTask unsupportedShaResume = ctx.getFileUploadService().resumeFromHistory(interrupted, ResumeMode.SHA256_VERIFIED);
        waitTerminal(unsupportedShaResume);
        assertEquals(UploadStatus.FAILED, unsupportedShaResume.getStatus());
        assertTrue(unsupportedShaResume.getErrorSummary().contains("阻断发布"));
        assertArrayEquals(oldTargetBytes, Files.readAllBytes(remoteTarget));

        // 4. Explicit SIZE_ONLY degraded resume succeeds and NEVER claims "安全续传"
        Files.write(partialDisk, Arrays.copyOf(fullPayload, 32 * 1024));
        UploadTask sizeOnlyTask = ctx.getFileUploadService().resumeFromHistory(interrupted, ResumeMode.SIZE_ONLY);
        waitTerminal(sizeOnlyTask);
        assertEquals(UploadStatus.COMPLETED, sizeOnlyTask.getStatus());
        assertEquals(UploadVerificationStatus.SIZE_VERIFIED, sizeOnlyTask.getVerificationStatus());
        assertTrue(sizeOnlyTask.getResultSummary().contains("仅按大小续传"));
        assertTrue(sizeOnlyTask.getResultSummary().contains("不能证明内容一致"));
        assertFalse(sizeOnlyTask.getResultSummary().contains("安全续传"));
        assertArrayEquals(fullPayload, Files.readAllBytes(remoteTarget));
    }

    // ===================== R2-REQ-004: INCOMPLETE CITATIONS & ANTI-BYPASS =====================

    @Test
    void r2Req004_incompleteCitationsExplicitGeneralAdviceAndAntiBypass() throws Exception {
        // 1. Conclusion cites [REF-1], operational steps have NO citation -> INCOMPLETE_CITATIONS
        CitationValidationResult missingSteps = CitationValidator.validate("""
                ## 1. 简短结论
                升级流程见 [REF-1]。
                ## 2. 操作步骤
                直接删除旧目录并重启服务 systemctl restart payment。
                """, 1, true);
        assertEquals(CitationValidationStatus.INCOMPLETE_CITATIONS, missingSteps.status());
        assertFalse(missingSteps.isValid());
        assertTrue(missingSteps.missingReferenceSections().contains("2. 操作步骤"));

        // 2. Operational steps cited, Rollback explicitly declared as general advice -> VALID with warning
        CitationValidationResult explicitGeneral = CitationValidator.validate("""
                ## 1. 简短结论
                按手册升级 [REF-1]。
                ## 2. 操作步骤
                上传新包并重启 [REF-1]。
                ## 3. 回滚方案
                以下为通用建议，未经本机知识库验证：如启动失败可切回旧版 JAR 包并重启。
                """, 1, true);
        assertEquals(CitationValidationStatus.VALID, explicitGeneral.status());
        assertTrue(explicitGeneral.missingReferenceSections().isEmpty());
        assertTrue(explicitGeneral.explicitGeneralAdviceSections().contains("3. 回滚方案"));
        assertFalse(explicitGeneral.warnings().isEmpty());

        // 3. Empty operational heading -> NON_OPERATIONAL, NOT flagged as missing
        CitationValidationResult emptyOpHeading = CitationValidator.validate("""
                ## 1. 简短结论
                按手册操作 [REF-1]。
                ## 2. 操作步骤
                ## 3. 验证方式
                检查端口监听与健康检查接口 [REF-1]。
                """, 1, true);
        assertEquals(CitationValidationStatus.VALID, emptyOpHeading.status());

        // 4. [REF-1] inside code block inside operational section -> still INCOMPLETE_CITATIONS!
        CitationValidationResult refInCodeOnly = CitationValidator.validate("""
                ## 1. 简短结论
                按手册操作 [REF-1]。
                ## 2. 操作步骤
                ```bash
                # [REF-1]
                systemctl restart app
                ```
                """, 1, true);
        assertEquals(CitationValidationStatus.INCOMPLETE_CITATIONS, refInCodeOnly.status());
        assertTrue(refInCodeOnly.missingReferenceSections().contains("2. 操作步骤"));

        // 5. End-to-end RagService check: incomplete citations MUST NOT set verifiedKnowledgeUsed or canSaveAsVerified
        HttpServer mockAi = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            AtomicReference<String> replyRef = new AtomicReference<>(
                    "## 1. 简短结论\\n依据 [REF-1] 可升级。\\n## 2. 操作步骤\\n执行 rm -rf /opt/app/old && systemctl restart app。");
            mockAi.createContext("/v1/chat/completions", ex -> {
                ex.getRequestBody().readAllBytes();
                byte[] b = ("{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"" + replyRef.get() + "\"}}]}")
                        .getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
                ex.sendResponseHeaders(200, b.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(b); }
            });
            mockAi.start();

            AiProviderProfile ai = ctx.getAiProviderService().createPreset(AiProviderType.DEEPSEEK);
            ai.setChatBaseUrl("http://127.0.0.1:" + mockAi.getAddress().getPort() + "/v1");
            ai.setChatModel("deepseek-chat");
            ai.setEmbeddingEnabled(false);
            ctx.getAiProviderService().saveProvider(ai, "key");
            ctx.getAiProviderService().setActiveChatProvider(ai.getId());
            ctx.getAiProviderService().setActiveEmbeddingProvider(null);

            KnowledgeEntry manual = new KnowledgeEntry();
            manual.setTitle("订单服务升级手册");
            manual.setAppName("order-svc");
            manual.setStatus(KnowledgeStatus.VERIFIED);
            manual.setContentMarkdown("## 操作步骤\n备份并上传 order-svc.jar 后重启。");
            ctx.getKnowledgeService().saveEntry(manual);

            RagAnswer ans = ctx.getRagService().ask(new RagQueryRequest(
                    "如何升级 order-svc？", "order-svc", null, null, false));
            assertEquals(CitationValidationStatus.INCOMPLETE_CITATIONS, ans.citationValidation().status());
            assertFalse(ans.verifiedKnowledgeUsed(), "INCOMPLETE_CITATIONS must NEVER set verifiedKnowledgeUsed=true");
            assertFalse(ans.canSaveAsVerified(), "INCOMPLETE_CITATIONS must forbid saving as verified");
            assertTrue(ans.hasCitationFailure());
        } finally {
            mockAi.stop(0);
        }

        // 6. Anti-bypass re-validation check: flipping dropdown to VERIFIED without fixing citations is blocked!
        String unfixedDraft = "## 1. 简短结论\n按 [REF-1] 执行。\n## 2. 操作步骤\n直接重启服务，无引用。";
        Optional<String> blocked = KnowledgeBaseView.validateVerifiedPromotionForAiDraft(true, 1, unfixedDraft);
        assertTrue(blocked.isPresent(), "Must block saving as VERIFIED while citations remain incomplete");

        String fixedDraft = "## 1. 简短结论\n按 [REF-1] 执行。\n## 2. 操作步骤\n按手册 [REF-1] 上传并重启服务。";
        Optional<String> allowed = KnowledgeBaseView.validateVerifiedPromotionForAiDraft(true, 1, fixedDraft);
        assertTrue(allowed.isEmpty(), "Once user adds valid citations to all operational sections, re-validation passes");

        Optional<String> zeroCitationBlocked = KnowledgeBaseView.validateVerifiedPromotionForAiDraft(true, 0, fixedDraft);
        assertTrue(zeroCitationBlocked.isPresent(), "Ungrounded AI drafts (0 citations) cannot bypass draft-only lock");
    }

    // ===================== R2-REQ-005: PROTECT PENDING RECOVERY FROM EXPIRY =====================

    @Test
    void r2Req005_expiredHistoryPurgeProtectsPendingTempAndRecoveryUntilResolved() {
        Instant sixtyDaysAgo = Instant.now().minus(60, ChronoUnit.DAYS);

        UploadJobRecord oldNormal = new UploadJobRecord(
                "old-normal-01", null, serverA.getId(), serverA.getName(),
                "/local/ok.jar", 0L, "/releases", "ok.jar", 100, 100,
                null, null, "COMPLETED",
                UploadVerificationStatus.SIZE_VERIFIED, null, null, UploadVerificationMethod.SIZE_ONLY,
                sixtyDaysAgo, sixtyDaysAgo, sixtyDaysAgo, "done",
                PublishPhase.COMPLETED, false, "/releases/ok.jar", false, null, null);

        UploadJobRecord oldWithTemp = new UploadJobRecord(
                "old-temp-02", null, serverA.getId(), serverA.getName(),
                "/local/part.jar", 0L, "/releases", "part.jar", 1000, 300,
                "/releases/.servermanage-upload-old.part", null, "INTERRUPTED",
                UploadVerificationStatus.NONE, null, null, UploadVerificationMethod.NONE,
                sixtyDaysAgo, sixtyDaysAgo, sixtyDaysAgo, "interrupted",
                PublishPhase.NONE, false, "/releases/part.jar", false, null, null);

        UploadJobRecord oldNeedRecovery = new UploadJobRecord(
                "old-recovery-03", null, serverA.getId(), serverA.getName(),
                "/local/rec.jar", 0L, "/releases", "rec.jar", 2000, 2000,
                "/releases/.servermanage-upload-rec.part", "/releases/.servermanage-backup-rec-20260101000000-12345678.bak",
                "INTERRUPTED",
                UploadVerificationStatus.SIZE_VERIFIED, null, null, UploadVerificationMethod.SIZE_ONLY,
                sixtyDaysAgo, sixtyDaysAgo, sixtyDaysAgo, "need recovery",
                PublishPhase.NEED_RECOVERY, true, "/releases/rec.jar", true, "备份待恢复", sixtyDaysAgo);

        ctx.getUploadJobRepository().save(oldNormal);
        ctx.getUploadJobRepository().save(oldWithTemp);
        ctx.getUploadJobRepository().save(oldNeedRecovery);

        HistoryPurgeResult firstPurge = ctx.getFileUploadService().purgeExpiredHistoryWithReport();
        assertEquals(1, firstPurge.deletedCount(), "Only the normal 60d completed record should be purged");
        assertEquals(2, firstPurge.protectedPendingCount(), "Both pending temp & recovery records must be protected");
        assertTrue(ctx.getUploadJobRepository().findById("old-normal-01").isEmpty());
        assertTrue(ctx.getUploadJobRepository().findById("old-temp-02").isPresent());
        assertTrue(ctx.getUploadJobRepository().findById("old-recovery-03").isPresent());

        // Once temp is cleared and recovery is marked resolved, they re-enter normal expiry eligibility
        ctx.getUploadJobRepository().clearTempRemotePath("old-temp-02", "cleaned");
        ctx.getUploadJobRepository().markRecoveryResolved(
                "old-recovery-03", "COMPLETED", PublishPhase.COMPLETED, "resolved", true, true);

        HistoryPurgeResult secondPurge = ctx.getFileUploadService().purgeExpiredHistoryWithReport();
        assertEquals(2, secondPurge.deletedCount());
        assertEquals(0, secondPurge.protectedPendingCount());
    }

    // ===================== R2-REQ-006: STRICT CONSISTENT MIGRATION BACKUP =====================

    @Test
    void r2Req006_migrationBackupCapturesWalDataAndAbortsCleanlyOnAllFailures() throws Exception {
        // --- A. WAL active data captured in consistent verified pre-v2 backup ---
        Path walDir = tempDir.resolve("wal-mig-test");
        Path walDb = createV1Database(walDir, true);
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + walDb);
             Statement s = c.createStatement()) {
            // Write row in WAL mode right before migrating
            s.execute("INSERT INTO app_setting(key, value) VALUES ('wal_active_key', 'wal_value_123')");
        }

        DatabaseManager walMgr = new DatabaseManager(walDb);
        new SchemaMigrator(walMgr).migrate();

        Path backupFile = walDir.resolve("data.db.pre-v2.bak");
        assertTrue(Files.isRegularFile(backupFile), "Verified backup data.db.pre-v2.bak must exist");
        // Open backup independently and verify PRAGMA integrity_check, V1 schema, and WAL data!
        SQLiteConfig ro = new SQLiteConfig();
        ro.setReadOnly(true);
        try (Connection bConn = DriverManager.getConnection("jdbc:sqlite:" + backupFile, ro.toProperties());
             Statement bStmt = bConn.createStatement()) {
            try (ResultSet rs = bStmt.executeQuery("PRAGMA integrity_check")) {
                assertTrue(rs.next());
                assertEquals("ok", rs.getString(1).toLowerCase());
            }
            try (ResultSet rs = bStmt.executeQuery("SELECT MAX(version) FROM schema_version")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "Backup must reflect exact pre-migration V1 schema");
            }
            try (ResultSet rs = bStmt.executeQuery("SELECT value FROM app_setting WHERE key = 'wal_active_key'")) {
                assertTrue(rs.next());
                assertEquals("wal_value_123", rs.getString(1), "Backup must contain WAL data");
            }
        }
        assertEquals(3, readSchemaVersion(walDb), "Upgraded live DB should reach V3");

        // --- B. Backup target path collision with an existing directory -> MUST abort without changing schema ---
        Path collisionDir = tempDir.resolve("collision-mig-test");
        Path collisionDb = createV1Database(collisionDir, false);
        Files.createDirectories(collisionDir.resolve("data.db.pre-v2.bak")); // Directory blocking backup file!
        assertThrows(IllegalStateException.class, () -> new SchemaMigrator(new DatabaseManager(collisionDb)).migrate());
        assertEquals(1, readSchemaVersion(collisionDb), "Original DB schema must stay at V1 when backup path collides");

        // --- C. Injected disk-full IOException -> MUST abort without changing schema ---
        Path diskFullDir = tempDir.resolve("diskfull-mig-test");
        Path diskFullDb = createV1Database(diskFullDir, false);
        DatabaseBackupStrategy failingDiskFull = (conn, src, dst, ver) -> {
            throw new IOException("No space left on device");
        };
        assertThrows(IllegalStateException.class,
                () -> new SchemaMigrator(new DatabaseManager(diskFullDb), failingDiskFull).migrate());
        assertEquals(1, readSchemaVersion(diskFullDb), "Original DB schema must stay at V1 on disk-full backup failure");

        // --- D. Injected backup integrity failure -> MUST abort without changing schema ---
        Path corruptBakDir = tempDir.resolve("corrupt-bak-test");
        Path corruptBakDb = createV1Database(corruptBakDir, false);
        DatabaseBackupStrategy failingIntegrity = (conn, src, dst, ver) -> {
            throw new SQLException("PRAGMA integrity_check failed: database disk image is malformed");
        };
        assertThrows(IllegalStateException.class,
                () -> new SchemaMigrator(new DatabaseManager(corruptBakDb), failingIntegrity).migrate());
        assertEquals(1, readSchemaVersion(corruptBakDb), "Original DB schema must stay at V1 on integrity check failure");
    }

    // ===================== R2-REQ-009: ZERO UNCAUGHT EXCEPTIONS ON SHUTDOWN =====================

    @Test
    void r2Req009_embeddedSshdGracefulShutdownEmitsZeroUncaughtExceptions() throws Exception {
        try (EmbeddedSshdLifecycle.UncaughtExceptionCapture capture = new EmbeddedSshdLifecycle.UncaughtExceptionCapture()) {
            try (FaultInjectingSftpHarness localHarness = new FaultInjectingSftpHarness(tempDir.resolve("clean-shutdown"))) {
                ServerProfile p = new ServerProfile();
                p.setName("clean-srv");
                p.setHost("127.0.0.1");
                p.setPort(localHarness.getPort());
                p.setUsername("testuser");
                p.setAuthType(AuthType.PASSWORD);
                ctx.getServerConnectionService().saveProfile(p);
                connectTo(p, true);
                ctx.getServerConnectionService().listDirectory("/");
                ctx.getServerConnectionService().disconnect();
            }
            Thread.sleep(120L);
            assertTrue(capture.getUncaughtExceptions().isEmpty(),
                    "Embedded SSHD shutdown must produce zero uncaught exceptions, found: " + capture.getUncaughtExceptions());
        }
    }

    private Path createV1Database(Path dir, boolean enableWal) throws Exception {
        Files.createDirectories(dir);
        Path dbFile = dir.resolve("data.db");
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile);
             Statement stmt = conn.createStatement()) {
            if (enableWal) {
                stmt.execute("PRAGMA journal_mode = WAL;");
            }
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS schema_version (
                        version INTEGER PRIMARY KEY,
                        description TEXT NOT NULL,
                        applied_at TEXT NOT NULL
                    )
                    """);
            String v1Sql;
            try (InputStream in = getClass().getResourceAsStream("/db/migration/V1__init.sql")) {
                assertNotNull(in);
                v1Sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            for (String s : v1Sql.split(";")) {
                String cleaned = s.replaceAll("(?m)^--.*$", "").trim();
                if (!cleaned.isEmpty()) stmt.execute(cleaned);
            }
            stmt.execute("INSERT INTO schema_version(version, description, applied_at) VALUES (1, 'V1 init', '2026-01-01T00:00:00Z')");
        }
        return dbFile;
    }

    private int readSchemaVersion(Path dbFile) throws Exception {
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile);
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT MAX(version) FROM schema_version")) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }
}
