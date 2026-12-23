package com.opsassistant;

import com.opsassistant.app.AppContext;
import com.opsassistant.application.FileUploadService;
import com.opsassistant.domain.server.AuthType;
import com.opsassistant.domain.server.HostKeyInfo;
import com.opsassistant.domain.server.ServerProfile;
import com.opsassistant.domain.transfer.ConflictDecision;
import com.opsassistant.domain.transfer.DirectoryUploadPlan;
import com.opsassistant.domain.transfer.UploadJobRecord;
import com.opsassistant.domain.transfer.UploadStatus;
import com.opsassistant.domain.transfer.UploadTask;
import com.opsassistant.domain.transfer.UploadVerificationMethod;
import com.opsassistant.domain.transfer.UploadVerificationStatus;
import com.opsassistant.infrastructure.persistence.DatabaseManager;
import com.opsassistant.infrastructure.sftp.DirectoryExclusionMatcher;
import com.opsassistant.infrastructure.sftp.DirectoryUploadPlanner;
import com.opsassistant.infrastructure.sftp.HostKeyPromptCallback;
import com.opsassistant.infrastructure.sftp.LocalAtomicFileOps;
import com.opsassistant.infrastructure.sftp.LocalDigestUtil;
import com.opsassistant.infrastructure.sftp.MinaSftpGateway;
import com.opsassistant.infrastructure.sftp.RemoteTempBackupNaming;
import com.opsassistant.infrastructure.sftp.SftpException;
import com.opsassistant.support.FaultInjectingSftpHarness;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive P2 test suite covering:
 * - P2-1: Safe recursive directory upload (3-level tree, exclusions, symlinks, anti-escape, branch failure, cancel)
 * - P2-2: Upload integrity verification (size-only default, SFTP check-file extension, fixed read-only exec, mismatch block, fallback)
 * - P2-3: SQLite V2 upload history, V1->V2 migration backup, restart orphan recovery, re-upload, and controlled .part resume
 */
class P2UploadCapabilitiesTest {

    @TempDir
    Path tempDir;

    private FaultInjectingSftpHarness harness;
    private AppContext ctx;
    private ServerProfile server;

    @BeforeEach
    void setUp() throws Exception {
        harness = new FaultInjectingSftpHarness(tempDir);
        ctx = new AppContext(tempDir.resolve("app-data"));
        Files.createDirectories(harness.getSftpRoot().resolve("releases"));

        server = new ServerProfile();
        server.setName("p2-test-srv");
        server.setHost("127.0.0.1");
        server.setPort(harness.getPort());
        server.setUsername("testuser");
        server.setAuthType(AuthType.PASSWORD);
        ctx.getServerConnectionService().saveProfile(server);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (ctx != null) ctx.shutdown();
        if (harness != null) harness.close();
    }

    private void connect(boolean allowServerExtensions) {
        ctx.getServerConnectionService().setGatewayFactory(
                () -> new MinaSftpGateway(LocalAtomicFileOps.defaultOps(), allowServerExtensions));
        ctx.getServerConnectionService().connect(server, "testpass", null, new HostKeyPromptCallback() {
            @Override public boolean confirmUnknownHostKey(HostKeyInfo info) { return true; }
            @Override public void onHostKeyMismatch(HostKeyInfo info) {}
            @Override public void onHostKeyAccepted(HostKeyInfo info) {}
        });
    }

    private void waitForAllTerminal(List<UploadTask> tasks) throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        Runnable check = () -> {
            boolean allDone = tasks.stream().noneMatch(t -> t.getStatus().isActive());
            if (allDone) latch.countDown();
        };
        ctx.getFileUploadService().addTaskListener(t -> check.run());
        check.run();
        assertTrue(latch.await(20, TimeUnit.SECONDS),
                "Tasks did not reach terminal state: " + tasks.stream().map(t -> t.getTargetFileName() + "=" + t.getStatus()).toList());
    }

    // ===================== P2-1: SAFE RECURSIVE DIRECTORY UPLOAD =====================

    @Test
    void p21_plannerAppliesExclusionsSkipsSymlinksAndBlocksPathEscape() throws Exception {
        Path bundle = tempDir.resolve("release-bundle");
        Files.createDirectories(bundle.resolve("config/sub"));
        Files.createDirectories(bundle.resolve(".git/objects"));
        Files.createDirectories(bundle.resolve("node_modules/pkg"));
        Files.createDirectories(bundle.resolve("__pycache__"));

        Files.writeString(bundle.resolve("app.jar"), "JAR-DATA");
        Files.writeString(bundle.resolve("config/prod.yml"), "env: prod");
        Files.writeString(bundle.resolve("config/sub/deep.txt"), "deep-content");
        Files.writeString(bundle.resolve(".git/HEAD"), "ref: refs/heads/main");
        Files.writeString(bundle.resolve("node_modules/pkg/index.js"), "console.log(1);");
        Files.writeString(bundle.resolve("__pycache__/mod.pyc"), "bytecode");
        Files.writeString(bundle.resolve("debug.log"), "noisy log");

        // Create an outside file and attempt to symlink it inside bundle (OS may restrict symlink on non-admin Windows)
        Path outsideSecret = tempDir.resolve("outside-secret.txt");
        Files.writeString(outsideSecret, "DO-NOT-UPLOAD-SECRET");
        boolean symlinkCreated = false;
        try {
            Files.createSymbolicLink(bundle.resolve("secret-link.txt"), outsideSecret);
            symlinkCreated = true;
        } catch (FileSystemException | UnsupportedOperationException | SecurityException ignored) {
            // Standard non-elevated Windows without Developer Mode; symlink guard still verified when supported
        }

        DirectoryUploadPlan plan = DirectoryUploadPlanner.plan(
                bundle, "/releases", DirectoryExclusionMatcher.DEFAULT_RULES);

        assertEquals("/releases/release-bundle", plan.remoteTargetRootDir());
        assertEquals(3, plan.fileCount(), "Only app.jar, config/prod.yml, config/sub/deep.txt should be planned");
        assertEquals(3, plan.directoryCount(), "Root + config + config/sub");
        assertTrue(plan.excludedItemsCount() >= 4, "Excluded .git, node_modules, __pycache__, debug.log");
        if (symlinkCreated) {
            assertEquals(1, plan.skippedSymlinksCount(), "Symlink must be strictly skipped and counted");
            assertTrue(plan.files().stream().noneMatch(f -> f.fileName().equals("secret-link.txt")));
        }

        // Anti path-escape checks
        assertThrows(SecurityException.class, () ->
                DirectoryUploadPlanner.resolveSafeRemoteSubPath("/releases/app", "../etc/passwd"));
        assertThrows(SecurityException.class, () ->
                DirectoryUploadPlanner.resolveSafeRemoteSubPath("/releases/app", "/etc/passwd"));
        assertThrows(SecurityException.class, () ->
                DirectoryUploadPlanner.resolveSafeRemoteSubPath("/releases/app", "C:\\Windows\\win.ini"));
        assertThrows(SecurityException.class, () ->
                DirectoryUploadPlanner.resolveSafeRemoteSubPath("/releases/app", "bad\0name.txt"));
        assertEquals("/releases/app/a/b/c.txt",
                DirectoryUploadPlanner.resolveSafeRemoteSubPath("/releases/app", "a/b/c.txt"));
    }

    @Test
    void p21_recursiveDirectoryUploadBuildsThreeLevelsAndPreservesConflictBackup() throws Exception {
        connect(false);
        Path bundle = tempDir.resolve("svc-v2");
        Files.createDirectories(bundle.resolve("bin"));
        Files.createDirectories(bundle.resolve("conf/nested"));
        Files.createDirectories(bundle.resolve(".git"));

        Files.writeString(bundle.resolve("README.md"), "Release V2");
        Files.writeString(bundle.resolve("bin/run.sh"), "#!/bin/sh\necho hi");
        Files.writeString(bundle.resolve("conf/nested/app.yml"), "port: 9090");
        Files.writeString(bundle.resolve(".git/config"), "ignored");
        Files.writeString(bundle.resolve("trace.log"), "ignored-log");

        // Pre-populate an existing file at target to exercise P0 conflict protection inside directory batch
        Path existingTarget = harness.getSftpRoot().resolve("releases/svc-v2/conf/nested/app.yml");
        Files.createDirectories(existingTarget.getParent());
        Files.writeString(existingTarget, "port: 8080");

        AtomicInteger conflictPrompts = new AtomicInteger(0);
        ctx.getFileUploadService().setConflictResolver((task, suggested) -> {
            conflictPrompts.incrementAndGet();
            return ConflictDecision.overwrite(true);
        });

        DirectoryUploadPlan plan = ctx.getFileUploadService().planDirectoryUpload(bundle, "/releases", null);
        FileUploadService.DirectoryBatchHandle handle = ctx.getFileUploadService().enqueueDirectoryUpload(plan);
        waitForAllTerminal(handle.tasks());

        assertEquals(3, handle.tasks().size());
        assertTrue(handle.tasks().stream().allMatch(t -> t.getStatus() == UploadStatus.COMPLETED));
        assertEquals(1, conflictPrompts.get(), "Duplicate nested file must invoke conflict resolver");

        assertEquals("Release V2", Files.readString(harness.getSftpRoot().resolve("releases/svc-v2/README.md")));
        assertEquals("#!/bin/sh\necho hi", Files.readString(harness.getSftpRoot().resolve("releases/svc-v2/bin/run.sh")));
        assertEquals("port: 9090", Files.readString(existingTarget));
        assertFalse(Files.exists(harness.getSftpRoot().resolve("releases/svc-v2/.git")));
        assertFalse(Files.exists(harness.getSftpRoot().resolve("releases/svc-v2/trace.log")));

        // Verify backup preserved original port: 8080
        List<Path> backups;
        try (var s = Files.list(existingTarget.getParent())) {
            backups = s.filter(p -> p.getFileName().toString().startsWith(".servermanage-backup-")).toList();
        }
        assertEquals(1, backups.size());
        assertEquals("port: 8080", Files.readString(backups.get(0)));
    }

    @Test
    void p21_mkdirFailureHaltsAffectedBranchAndMarksImpactedFilesFailed() throws Exception {
        connect(true);
        Path root = tempDir.resolve("branch-test");
        Files.createDirectories(root.resolve("healthy"));
        Files.createDirectories(root.resolve("blocked/deep"));
        Files.writeString(root.resolve("healthy/ok.txt"), "GOOD");
        Files.writeString(root.resolve("blocked/a.txt"), "SHOULD-FAIL-1");
        Files.writeString(root.resolve("blocked/deep/b.txt"), "SHOULD-FAIL-2");

        harness.injectFailMkdirForName("blocked");

        DirectoryUploadPlan plan = ctx.getFileUploadService().planDirectoryUpload(root, "/releases", List.of());
        FileUploadService.DirectoryBatchHandle handle = ctx.getFileUploadService().enqueueDirectoryUpload(plan);
        waitForAllTerminal(handle.tasks());

        UploadTask okTask = handle.tasks().stream().filter(t -> t.getTargetFileName().equals("ok.txt")).findFirst().orElseThrow();
        UploadTask failA = handle.tasks().stream().filter(t -> t.getTargetFileName().equals("a.txt")).findFirst().orElseThrow();
        UploadTask failB = handle.tasks().stream().filter(t -> t.getTargetFileName().equals("b.txt")).findFirst().orElseThrow();

        assertEquals(UploadStatus.COMPLETED, okTask.getStatus());
        assertEquals(UploadStatus.FAILED, failA.getStatus());
        assertEquals(UploadStatus.FAILED, failB.getStatus());
        assertTrue(failA.getErrorSummary().contains("目录创建失败"));
        assertTrue(failB.getErrorSummary().contains("目录创建失败"));
        assertEquals("GOOD", Files.readString(harness.getSftpRoot().resolve("releases/branch-test/healthy/ok.txt")));
        assertFalse(Files.exists(harness.getSftpRoot().resolve("releases/branch-test/blocked")));
    }

    @Test
    void p21_cancelBatchRemovesOnlyNewlyCreatedEmptyDirsAndKeepsPreExisting() throws Exception {
        connect(true);
        // Pre-existing remote folder & file that must never be touched
        Path preExistingDir = harness.getSftpRoot().resolve("releases/cancel-pkg/existing");
        Files.createDirectories(preExistingDir);
        Files.writeString(preExistingDir.resolve("keep.txt"), "KEEP-ME");

        Path localPkg = tempDir.resolve("cancel-pkg");
        Files.createDirectories(localPkg.resolve("existing"));
        Files.createDirectories(localPkg.resolve("brand-new-empty/child"));
        Files.write(localPkg.resolve("first-big.bin"), makePayload(512 * 1024, (byte) 'B'));
        Files.write(localPkg.resolve("brand-new-empty/child/second.bin"), makePayload(256 * 1024, (byte) 'C'));

        DirectoryUploadPlan plan = ctx.getFileUploadService().planDirectoryUpload(localPkg, "/releases", List.of());
        AtomicBoolean cancelTriggered = new AtomicBoolean(false);
        AtomicReference<String> batchIdRef = new AtomicReference<>();

        ctx.getFileUploadService().addTaskListener(t -> {
            if (batchIdRef.get() != null && batchIdRef.get().equals(t.getBatchId())
                    && t.getStatus() == UploadStatus.UPLOADING
                    && t.getTransferredBytes() > 0
                    && cancelTriggered.compareAndSet(false, true)) {
                ctx.getFileUploadService().cancelBatch(batchIdRef.get());
            }
        });

        FileUploadService.DirectoryBatchHandle handle = ctx.getFileUploadService().enqueueDirectoryUpload(plan);
        batchIdRef.set(handle.batchId());
        waitForAllTerminal(handle.tasks());

        assertTrue(cancelTriggered.get(), "Cancel should have triggered mid-batch");
        assertTrue(handle.tasks().stream().anyMatch(t -> t.getStatus() == UploadStatus.CANCELLED));
        assertEquals("KEEP-ME", Files.readString(preExistingDir.resolve("keep.txt")),
                "Pre-existing directory and file must never be removed");
        assertFalse(Files.exists(harness.getSftpRoot().resolve("releases/cancel-pkg/brand-new-empty/child")),
                "Newly created empty subdirectory should be cleaned up on batch cancel");
        assertFalse(Files.exists(harness.getSftpRoot().resolve("releases/cancel-pkg/brand-new-empty")),
                "Newly created empty parent dir should be cleaned up on batch cancel");
    }

    // ===================== P2-2: SHA-256 INTEGRITY VERIFICATION =====================

    @Test
    void p22_defaultModeReportsSizeOnlyAndNeverClaimsSha256() throws Exception {
        connect(true);
        assertFalse(ctx.getFileUploadService().isVerifySha256Enabled(), "SHA-256 should be opt-in by default");

        Path local = tempDir.resolve("size-only.bin");
        Files.write(local, makePayload(32 * 1024, (byte) 'S'));
        UploadTask task = ctx.getFileUploadService().enqueueFiles(List.of(local), "/releases").get(0);
        waitForAllTerminal(List.of(task));

        assertEquals(UploadStatus.COMPLETED, task.getStatus());
        assertEquals(UploadVerificationStatus.SIZE_VERIFIED, task.getVerificationStatus());
        assertEquals(UploadVerificationMethod.SIZE_ONLY, task.getVerificationMethod());
        assertNull(task.getLocalSha256());
        assertNull(task.getRemoteSha256());
        assertFalse(task.getResultSummary().contains("SHA-256 校验通过"));
    }

    @Test
    void p22_sha256ViaSftpExtensionSucceedsAndPersistsHashes() throws Exception {
        connect(true); // MINA SSHD natively serves check-file-name extension!
        ctx.getFileUploadService().setVerifySha256Enabled(true);
        ctx.getFileUploadService().setAllowReadOnlyHashCommand(false);

        Path local = tempDir.resolve("ext-verified.jar");
        Files.write(local, makePayload(64 * 1024, (byte) 'E'));
        String expectedSha = LocalDigestUtil.sha256Hex(local, null);

        UploadTask task = ctx.getFileUploadService().enqueueFiles(List.of(local), "/releases").get(0);
        waitForAllTerminal(List.of(task));

        assertEquals(UploadStatus.COMPLETED, task.getStatus());
        assertEquals(UploadVerificationStatus.SHA256_VERIFIED, task.getVerificationStatus());
        assertEquals(UploadVerificationMethod.SFTP_CHECK_FILE_EXTENSION, task.getVerificationMethod());
        assertEquals(expectedSha, task.getLocalSha256());
        assertEquals(expectedSha, task.getRemoteSha256());

        UploadJobRecord saved = ctx.getUploadJobRepository().findById(task.getId()).orElseThrow();
        assertEquals(UploadVerificationStatus.SHA256_VERIFIED, saved.verificationStatus());
        assertEquals(UploadVerificationMethod.SFTP_CHECK_FILE_EXTENSION, saved.verificationMethod());
        assertEquals(expectedSha, saved.localSha256());
        assertEquals(expectedSha, saved.remoteSha256());
    }

    @Test
    void p22_sha256ViaReadOnlyExecCommandSucceedsAndRejectsMismatchKeepingOriginalIntact() throws Exception {
        connect(false); // Disable SFTP extensions to force Priority 2 read-only command path
        ctx.getFileUploadService().setVerifySha256Enabled(true);
        ctx.getFileUploadService().setAllowReadOnlyHashCommand(true);

        // Verify POSIX quoting & injection resistance
        String trickyPath = "/releases/a'b;rm -rf /;$(id)`uname`.part";
        String quoted = LocalDigestUtil.posixSingleQuote(trickyPath);
        assertEquals("'/releases/a'\\''b;rm -rf /;$(id)`uname`.part'", quoted);
        assertThrows(IllegalArgumentException.class, () -> LocalDigestUtil.posixSingleQuote("/a\0b"));

        // Case 1: Exec handler computes real SHA-256 of the temp file on disk
        AtomicReference<String> capturedCmd = new AtomicReference<>();
        Pattern quotedPathPattern = Pattern.compile("sha256sum -- '([^']+)'");
        harness.setExecCommandHandler(cmd -> {
            capturedCmd.set(cmd);
            Matcher m = quotedPathPattern.matcher(cmd);
            if (!m.find()) return "";
            String remotePath = m.group(1);
            Path diskFile = harness.getSftpRoot().resolve(remotePath.substring(1));
            try {
                return LocalDigestUtil.sha256Hex(diskFile, null) + "  " + remotePath + "\n";
            } catch (Exception e) {
                return "";
            }
        });

        Path local1 = tempDir.resolve("exec-ok.bin");
        Files.write(local1, makePayload(48 * 1024, (byte) 'R'));
        String expectedSha = LocalDigestUtil.sha256Hex(local1, null);

        UploadTask okTask = ctx.getFileUploadService().enqueueFiles(List.of(local1), "/releases").get(0);
        waitForAllTerminal(List.of(okTask));

        assertEquals(UploadStatus.COMPLETED, okTask.getStatus());
        assertEquals(UploadVerificationStatus.SHA256_VERIFIED, okTask.getVerificationStatus());
        assertEquals(UploadVerificationMethod.READONLY_EXEC_SHA256, okTask.getVerificationMethod());
        assertEquals(expectedSha, okTask.getRemoteSha256());
        assertNotNull(capturedCmd.get());
        assertTrue(capturedCmd.get().contains("sha256sum -- '"));

        // Case 2: SHA-256 mismatch on overwrite must refuse publish, clean temp, and preserve original target
        Path targetOnServer = harness.getSftpRoot().resolve("releases/prod.jar");
        byte[] originalProd = "ORIGINAL_UNCORRUPTED_PROD_V1".getBytes(StandardCharsets.UTF_8);
        Files.write(targetOnServer, originalProd);

        Path localNew = tempDir.resolve("prod.jar");
        Files.write(localNew, "NEW_CORRUPTED_IN_TRANSIT_V2".getBytes(StandardCharsets.UTF_8));
        ctx.getFileUploadService().setConflictResolver((t, s) -> ConflictDecision.overwrite(true));
        harness.setExecCommandHandler(cmd ->
                "000000000000000000000000000000000000000000000000000000000000dead  /releases/temp\n");

        UploadTask badTask = ctx.getFileUploadService().enqueueFiles(List.of(localNew), "/releases").get(0);
        waitForAllTerminal(List.of(badTask));

        assertEquals(UploadStatus.FAILED, badTask.getStatus());
        assertTrue(badTask.getErrorSummary().contains("SHA-256 完整性校验失败"));
        assertArrayEquals(originalProd, Files.readAllBytes(targetOnServer),
                "Existing remote file must stay 100% untouched on SHA-256 mismatch");
        assertNull(ctx.getUploadJobRepository().findById(badTask.getId()).orElseThrow().tempRemotePath(),
                "Deleted temp file must not be reported as leftover");
    }

    @Test
    void p22_sha256UnsupportedFallsBackExplicitlyToSizeOnly() throws Exception {
        connect(false); // No SFTP extensions
        ctx.getFileUploadService().setVerifySha256Enabled(true);
        ctx.getFileUploadService().setAllowReadOnlyHashCommand(false); // Exec disabled

        Path local = tempDir.resolve("fallback-size.bin");
        Files.write(local, makePayload(16 * 1024, (byte) 'F'));

        UploadTask task = ctx.getFileUploadService().enqueueFiles(List.of(local), "/releases").get(0);
        waitForAllTerminal(List.of(task));

        assertEquals(UploadStatus.COMPLETED, task.getStatus());
        assertEquals(UploadVerificationStatus.SIZE_VERIFIED, task.getVerificationStatus(),
                "Must NOT claim SHA-256 verified when server lacks support");
        assertEquals(UploadVerificationMethod.SIZE_ONLY, task.getVerificationMethod());
        assertNotNull(task.getLocalSha256());
        assertNull(task.getRemoteSha256());
        assertTrue(task.getResultSummary().contains("仅完成大小校验"));
    }

    // ===================== P2-3: HISTORY, MIGRATION, RECOVERY & RESUME =====================

    @Test
    void p23_v1ToV2MigrationCreatesPreUpgradeBackupAndPreservesExistingData() throws Exception {
        Path v1DataDir = tempDir.resolve("v1-upgrade-data");
        Files.createDirectories(v1DataDir);
        DatabaseManager v1Db = new DatabaseManager(v1DataDir.resolve("data.db"));
        try (Connection conn = v1Db.openConnection(); Statement stmt = conn.createStatement()) {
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
            stmt.execute("INSERT INTO app_setting(key, value) VALUES ('legacy_key', 'legacy_val')");
        }

        // Now initialize full AppContext -> triggers SchemaMigrator V1 -> V2 with automatic backup
        AppContext upgraded = new AppContext(v1DataDir);
        try {
            assertTrue(Files.exists(v1DataDir.resolve("data.db.pre-v2.bak")),
                    "V1->V2 migration must create automatic pre-v2 database backup");
            assertEquals("legacy_val", upgraded.getAppSettingRepository().get("legacy_key").orElse(null));

            try (Connection conn = upgraded.getDatabaseManager().openConnection();
                 Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery("SELECT MAX(version) FROM schema_version")) {
                assertTrue(rs.next());
                assertEquals(3, rs.getInt(1));
            }
        } finally {
            upgraded.shutdown();
        }
    }

    @Test
    void p23_historyPersistsAcrossRestartMarksInterruptedAndSupportsManualCleanupAndExpiry() throws Exception {
        connect(true);
        Path local = tempDir.resolve("history-file.txt");
        Files.writeString(local, "PERSISTENT-HISTORY-CONTENT");

        UploadTask task = ctx.getFileUploadService().enqueueFiles(List.of(local), "/releases").get(0);
        waitForAllTerminal(List.of(task));
        assertEquals(UploadStatus.COMPLETED, task.getStatus());

        // Simulate an interrupted upload from an abrupt process crash: active DB row + leftover .part on SFTP
        String orphanTemp = RemoteTempBackupNaming.newRemoteUploadTempPath("/releases/crashed.bin");
        Path orphanDisk = harness.getSftpRoot().resolve(orphanTemp.substring(1));
        Files.write(orphanDisk, makePayload(1024, (byte) 'Z'));

        UploadJobRecord crashedRow = new UploadJobRecord(
                "crashed-job-001", null, server.getId(), server.getName(),
                local.toAbsolutePath().toString(), Files.getLastModifiedTime(local).toMillis(),
                "/releases", "crashed.bin", 4096, 1024,
                orphanTemp, null, "UPLOADING",
                UploadVerificationStatus.NONE, null, null, UploadVerificationMethod.NONE,
                Instant.now().minus(1, ChronoUnit.HOURS), Instant.now().minus(1, ChronoUnit.HOURS), null, ""
        );
        ctx.getUploadJobRepository().save(crashedRow);

        // Also insert an old record (60 days ago) to verify retention cleanup
        UploadJobRecord oldRow = new UploadJobRecord(
                "expired-job-001", null, server.getId(), server.getName(),
                local.toAbsolutePath().toString(), 0L,
                "/releases", "ancient.bin", 100, 100,
                null, null, "COMPLETED",
                UploadVerificationStatus.SIZE_VERIFIED, null, null, UploadVerificationMethod.SIZE_ONLY,
                Instant.now().minus(60, ChronoUnit.DAYS), Instant.now().minus(60, ChronoUnit.DAYS),
                Instant.now().minus(60, ChronoUnit.DAYS), "done"
        );
        ctx.getUploadJobRepository().save(oldRow);

        // Restart AppContext (simulating full app restart)
        ctx.shutdown();
        ctx = new AppContext(tempDir.resolve("app-data"));

        // Verify expired 60-day record was auto-purged (default 30d), completed record survived,
        // and crashed UPLOADING record was marked INTERRUPTED (NEVER auto-resumed!)
        assertTrue(ctx.getUploadJobRepository().findById("expired-job-001").isEmpty(), "60d old record should be purged");
        assertTrue(ctx.getUploadJobRepository().findById(task.getId()).isPresent(), "Recent record must persist across restart");

        UploadJobRecord recovered = ctx.getUploadJobRepository().findById("crashed-job-001").orElseThrow();
        assertEquals("INTERRUPTED", recovered.status());
        assertTrue(recovered.hasLeftoverTempFile());
        assertTrue(Files.exists(orphanDisk), "Restart must never silently auto-resume or auto-delete before user action");
        assertEquals(1, ctx.getFileUploadService().listUnresolvedInterruptedTempJobs().size());

        // Reconnect and manually clean up the orphan temp file
        connect(true);
        ctx.getFileUploadService().cleanupInterruptedTempJob(recovered);

        assertFalse(Files.exists(orphanDisk), "Manual cleanup must delete remote .part file");
        assertTrue(ctx.getFileUploadService().listUnresolvedInterruptedTempJobs().isEmpty());
        UploadJobRecord afterClean = ctx.getUploadJobRepository().findById("crashed-job-001").orElseThrow();
        assertNull(afterClean.tempRemotePath());

        // Verify zero credentials ever stored in upload_job table
        try (Connection conn = ctx.getDatabaseManager().openConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT * FROM upload_job")) {
            int cols = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                for (int i = 1; i <= cols; i++) {
                    String val = rs.getString(i);
                    if (val != null) {
                        assertFalse(val.contains("testpass"), "Password must NEVER appear in upload_job");
                    }
                }
            }
        }
    }

    @Test
    void p23_reuploadFromHistoryRequiresConnectionAndRechecksConflict() throws Exception {
        connect(true);
        Path local = tempDir.resolve("reupload-me.txt");
        Files.writeString(local, "V1-CONTENT");
        UploadTask first = ctx.getFileUploadService().enqueueFiles(List.of(local), "/releases").get(0);
        waitForAllTerminal(List.of(first));

        UploadJobRecord rec = ctx.getUploadJobRepository().findById(first.getId()).orElseThrow();

        // Disconnected -> must refuse
        ctx.getServerConnectionService().disconnect();
        SftpException notConn = assertThrows(SftpException.class, () -> ctx.getFileUploadService().reuploadFromHistory(rec));
        assertEquals(SftpException.ErrorKind.NOT_CONNECTED, notConn.getKind());

        // Reconnected -> must trigger conflict check (test SKIP preserves existing)
        connect(true);
        Files.writeString(local, "V2-NEW-CONTENT");
        AtomicBoolean conflictChecked = new AtomicBoolean(false);
        ctx.getFileUploadService().setConflictResolver((t, s) -> {
            conflictChecked.set(true);
            return ConflictDecision.skip();
        });

        UploadTask second = ctx.getFileUploadService().reuploadFromHistory(rec);
        waitForAllTerminal(List.of(second));
        assertTrue(conflictChecked.get(), "Re-upload from history must always re-run conflict check");
        assertEquals(UploadStatus.SKIPPED, second.getStatus());
        assertEquals("V1-CONTENT", Files.readString(harness.getSftpRoot().resolve("releases/reupload-me.txt")));
    }

    @Test
    void p23_controlledResumeAppendsUnchangedSourceAndRestartsWhenSourceChanged() throws Exception {
        connect(true);
        ctx.getFileUploadService().setVerifySha256Enabled(true);

        // --- Case A: Unchanged source file -> resumes by appending to existing .part ---
        Path localA = tempDir.resolve("resume-unchanged.bin");
        byte[] fullBytesA = makePayload(128 * 1024, (byte) 'A');
        // Fill varied pattern so any offset bug would immediately break SHA-256 & byte comparison
        for (int i = 0; i < fullBytesA.length; i++) {
            fullBytesA[i] = (byte) ((i * 31 + 7) & 0xFF);
        }
        Files.write(localA, fullBytesA);
        long mtimeA = Files.getLastModifiedTime(localA).toMillis();

        String partialTempA = RemoteTempBackupNaming.newRemoteUploadTempPath("/releases/resume-unchanged.bin");
        Path partialDiskA = harness.getSftpRoot().resolve(partialTempA.substring(1));
        Files.write(partialDiskA, Arrays.copyOf(fullBytesA, 48 * 1024)); // First 48 KB already on server

        UploadJobRecord interruptedA = new UploadJobRecord(
                "resume-src-A", null, server.getId(), server.getName(),
                localA.toAbsolutePath().toString(), mtimeA,
                "/releases", "resume-unchanged.bin", fullBytesA.length, 48 * 1024,
                partialTempA, null, "INTERRUPTED",
                UploadVerificationStatus.NONE, null, null, UploadVerificationMethod.NONE,
                Instant.now(), Instant.now(), Instant.now(), "interrupted"
        );
        ctx.getUploadJobRepository().save(interruptedA);

        UploadTask resumedA = ctx.getFileUploadService().resumeFromHistory(interruptedA);
        waitForAllTerminal(List.of(resumedA));

        assertEquals(UploadStatus.COMPLETED, resumedA.getStatus());
        assertTrue(resumedA.isResumedFromTemp(), "Unchanged source should resume from existing .part");
        assertEquals(UploadVerificationStatus.SHA256_VERIFIED, resumedA.getVerificationStatus());
        assertArrayEquals(fullBytesA, Files.readAllBytes(harness.getSftpRoot().resolve("releases/resume-unchanged.bin")));
        assertFalse(Files.exists(partialDiskA));
        assertNull(ctx.getUploadJobRepository().findById("resume-src-A").orElseThrow().tempRemotePath(),
                "Original interrupted job's tempRemotePath should be cleared once resumed & published");

        // --- Case B: Source file changed -> must discard old .part and upload fresh from scratch ---
        Path localB = tempDir.resolve("resume-changed.bin");
        byte[] oldBytesB = makePayload(64 * 1024, (byte) 'O');
        Files.write(localB, oldBytesB);
        long oldMtimeB = Files.getLastModifiedTime(localB).toMillis();

        String staleTempB = RemoteTempBackupNaming.newRemoteUploadTempPath("/releases/resume-changed.bin");
        Path staleDiskB = harness.getSftpRoot().resolve(staleTempB.substring(1));
        Files.write(staleDiskB, Arrays.copyOf(oldBytesB, 20 * 1024));

        UploadJobRecord interruptedB = new UploadJobRecord(
                "resume-src-B", null, server.getId(), server.getName(),
                localB.toAbsolutePath().toString(), oldMtimeB,
                "/releases", "resume-changed.bin", oldBytesB.length, 20 * 1024,
                staleTempB, null, "INTERRUPTED",
                UploadVerificationStatus.NONE, null, null, UploadVerificationMethod.NONE,
                Instant.now(), Instant.now(), Instant.now(), "interrupted"
        );
        ctx.getUploadJobRepository().save(interruptedB);

        // Now modify localB (different content, size & mtime)
        byte[] newBytesB = makePayload(72 * 1024, (byte) 'N');
        Files.write(localB, newBytesB);
        Files.setLastModifiedTime(localB, FileTime.fromMillis(oldMtimeB + 5000));

        UploadTask freshB = ctx.getFileUploadService().resumeFromHistory(interruptedB);
        waitForAllTerminal(List.of(freshB));

        assertEquals(UploadStatus.COMPLETED, freshB.getStatus());
        assertFalse(freshB.isResumedFromTemp(), "Modified source file MUST restart upload from scratch");
        assertArrayEquals(newBytesB, Files.readAllBytes(harness.getSftpRoot().resolve("releases/resume-changed.bin")));
        assertFalse(Files.exists(staleDiskB), "Stale .part from old source must be deleted");
    }

    private byte[] makePayload(int len, byte fill) {
        byte[] data = new byte[len];
        Arrays.fill(data, fill);
        return data;
    }
}
