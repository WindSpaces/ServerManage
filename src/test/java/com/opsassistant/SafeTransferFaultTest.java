package com.opsassistant;

import com.opsassistant.app.AppContext;
import com.opsassistant.domain.server.AuthType;
import com.opsassistant.domain.server.HostKeyInfo;
import com.opsassistant.domain.server.ServerProfile;
import com.opsassistant.domain.transfer.ConflictDecision;
import com.opsassistant.domain.transfer.OriginalFileSafety;
import com.opsassistant.domain.transfer.SafeDownloadOptions;
import com.opsassistant.domain.transfer.SafeDownloadResult;
import com.opsassistant.domain.transfer.UploadStatus;
import com.opsassistant.domain.transfer.UploadTask;
import com.opsassistant.domain.transfer.UploadVerificationStatus;
import com.opsassistant.infrastructure.sftp.HostKeyPromptCallback;
import com.opsassistant.infrastructure.sftp.LocalAtomicFileOps;
import com.opsassistant.infrastructure.sftp.MinaSftpGateway;
import com.opsassistant.infrastructure.sftp.RemoteTempBackupNaming;
import com.opsassistant.infrastructure.sftp.SftpException;
import com.opsassistant.support.FaultInjectingSftpHarness;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exhaustive P0-1 (safe remote upload) and P0-2 (safe local download) fault-injection test suite.
 */
class SafeTransferFaultTest {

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
        server.setName("fault-test-srv");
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

    private void connect(LocalAtomicFileOps customLocalOps, boolean allowServerExtensions) {
        ctx.getServerConnectionService().setGatewayFactory(() -> new MinaSftpGateway(customLocalOps, allowServerExtensions));
        ctx.getServerConnectionService().connect(server, "testpass", null, new HostKeyPromptCallback() {
            @Override public boolean confirmUnknownHostKey(HostKeyInfo info) { return true; }
            @Override public void onHostKeyMismatch(HostKeyInfo info) {}
            @Override public void onHostKeyAccepted(HostKeyInfo info) {}
        });
    }

    private UploadTask waitForTerminalStatus(UploadTask task) throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        ctx.getFileUploadService().addTaskListener(t -> {
            if (t.getId().equals(task.getId()) && !t.getStatus().isActive()) {
                latch.countDown();
            }
        });
        if (!task.getStatus().isActive()) {
            return task;
        }
        assertTrue(latch.await(15, TimeUnit.SECONDS), "Upload task did not reach terminal status in time: " + task.getStatus());
        return task;
    }

    // ===================== P0-1: SAFE REMOTE UPLOAD TESTS =====================

    @Test
    void p01_newTargetUploadSucceedsWithSizeVerificationAndNoLeftoverTemp() throws Exception {
        connect(LocalAtomicFileOps.defaultOps(), true);
        Path local = tempDir.resolve("fresh-app.jar");
        byte[] payload = makePayload(128 * 1024, (byte) 'N');
        Files.write(local, payload);

        UploadTask task = ctx.getFileUploadService().enqueueFiles(List.of(local), "/releases").get(0);
        waitForTerminalStatus(task);

        assertEquals(UploadStatus.COMPLETED, task.getStatus());
        assertEquals(UploadVerificationStatus.SIZE_VERIFIED, task.getVerificationStatus());
        assertTrue(task.isPublished());
        assertNull(task.getBackupRemotePath());
        assertArrayEquals(payload, Files.readAllBytes(harness.getSftpRoot().resolve("releases/fresh-app.jar")));
        assertTrue(findFilesMatching(harness.getSftpRoot().resolve("releases"), ".servermanage-upload-").isEmpty());
    }

    @Test
    void p01_overwriteRetainsBackupAndPublishesNewContent() throws Exception {
        connect(LocalAtomicFileOps.defaultOps(), false); // Also exercises universal two-phase switch
        Path remoteTarget = harness.getSftpRoot().resolve("releases/app.jar");
        byte[] oldBytes = "OLD_PRODUCTION_BINARY_V1".getBytes(StandardCharsets.UTF_8);
        byte[] newBytes = "NEW_PRODUCTION_BINARY_V2_VERIFIED".getBytes(StandardCharsets.UTF_8);
        Files.write(remoteTarget, oldBytes);

        Path localNew = tempDir.resolve("app.jar");
        Files.write(localNew, newBytes);

        ctx.getFileUploadService().setConflictResolver((t, s) -> ConflictDecision.overwrite(true));
        UploadTask task = ctx.getFileUploadService().enqueueFiles(List.of(localNew), "/releases").get(0);
        waitForTerminalStatus(task);

        assertEquals(UploadStatus.COMPLETED, task.getStatus());
        assertEquals(UploadVerificationStatus.SIZE_VERIFIED, task.getVerificationStatus());
        assertEquals(OriginalFileSafety.BACKUP_RETAINED, task.getOriginalFileSafety());
        assertNotNull(task.getBackupRemotePath());
        assertArrayEquals(newBytes, Files.readAllBytes(remoteTarget));

        List<Path> backups = findFilesMatching(harness.getSftpRoot().resolve("releases"), ".servermanage-backup-");
        assertEquals(1, backups.size(), "Old file backup must exist");
        assertArrayEquals(oldBytes, Files.readAllBytes(backups.get(0)), "Backup must preserve exact original bytes");
        assertTrue(findFilesMatching(harness.getSftpRoot().resolve("releases"), ".servermanage-upload-").isEmpty());
    }

    @Test
    void p01_cancelMidOverwriteKeepsOriginalIntactAndCleansTemp() throws Exception {
        connect(LocalAtomicFileOps.defaultOps(), true);
        Path remoteTarget = harness.getSftpRoot().resolve("releases/service.bin");
        byte[] oldBytes = makePayload(64 * 1024, (byte) 'O');
        Files.write(remoteTarget, oldBytes);

        Path localNew = tempDir.resolve("service.bin");
        Files.write(localNew, makePayload(512 * 1024, (byte) 'X'));

        ctx.getFileUploadService().setConflictResolver((t, s) -> ConflictDecision.overwrite(true));
        AtomicBoolean triggeredCancel = new AtomicBoolean(false);
        ctx.getFileUploadService().addTaskListener(t -> {
            if (t.getStatus() == UploadStatus.UPLOADING && t.getTransferredBytes() >= 64 * 1024
                    && triggeredCancel.compareAndSet(false, true)) {
                ctx.getFileUploadService().cancelCurrent();
            }
        });

        UploadTask task = ctx.getFileUploadService().enqueueFiles(List.of(localNew), "/releases").get(0);
        waitForTerminalStatus(task);

        assertEquals(UploadStatus.CANCELLED, task.getStatus());
        assertEquals(OriginalFileSafety.UNTOUCHED, task.getOriginalFileSafety());
        assertTrue(task.getErrorSummary().contains("原文件保持完整"));
        assertArrayEquals(oldBytes, Files.readAllBytes(remoteTarget), "Original remote file must be untouched on cancel");
        assertTrue(findFilesMatching(harness.getSftpRoot().resolve("releases"), ".servermanage-upload-").isEmpty(),
                "Cancelled temp file must be cleaned up");
    }

    @Test
    void p01_disconnectMidOverwriteKeepsOriginalIntact() throws Exception {
        connect(LocalAtomicFileOps.defaultOps(), true);
        Path remoteTarget = harness.getSftpRoot().resolve("releases/disconnect.bin");
        byte[] oldBytes = "CRITICAL_RUNNING_CONFIG_DO_NOT_CORRUPT".getBytes(StandardCharsets.UTF_8);
        Files.write(remoteTarget, oldBytes);

        Path localNew = tempDir.resolve("disconnect.bin");
        Files.write(localNew, makePayload(300 * 1024, (byte) 'D'));

        harness.injectDisconnectDuringWriteAfter(100 * 1024);
        ctx.getFileUploadService().setConflictResolver((t, s) -> ConflictDecision.overwrite(true));

        UploadTask task = ctx.getFileUploadService().enqueueFiles(List.of(localNew), "/releases").get(0);
        waitForTerminalStatus(task);

        assertEquals(UploadStatus.FAILED, task.getStatus());
        assertEquals(OriginalFileSafety.UNTOUCHED, task.getOriginalFileSafety());
        assertTrue(task.getErrorSummary().contains("原文件保持完整"));
        assertArrayEquals(oldBytes, Files.readAllBytes(remoteTarget), "Original file must survive mid-transfer disconnect");
    }

    @Test
    void p01_tempSizeMismatchRefusesPublishAndPreservesOriginal() throws Exception {
        connect(LocalAtomicFileOps.defaultOps(), true);
        Path remoteTarget = harness.getSftpRoot().resolve("releases/verify-fail.jar");
        byte[] oldBytes = "STABLE_V1_CONTENT".getBytes(StandardCharsets.UTF_8);
        Files.write(remoteTarget, oldBytes);

        Path localNew = tempDir.resolve("verify-fail.jar");
        Files.write(localNew, makePayload(96 * 1024, (byte) 'V'));

        harness.injectTruncateTempFileOnClose(1024); // Corrupt temp size right when stream closes
        ctx.getFileUploadService().setConflictResolver((t, s) -> ConflictDecision.overwrite(true));

        UploadTask task = ctx.getFileUploadService().enqueueFiles(List.of(localNew), "/releases").get(0);
        waitForTerminalStatus(task);

        assertEquals(UploadStatus.FAILED, task.getStatus());
        assertEquals(OriginalFileSafety.UNTOUCHED, task.getOriginalFileSafety());
        assertTrue(task.getErrorSummary().contains("大小校验失败"));
        assertTrue(task.getErrorSummary().contains("原文件保持完整"));
        assertArrayEquals(oldBytes, Files.readAllBytes(remoteTarget));
        assertTrue(findFilesMatching(harness.getSftpRoot().resolve("releases"), ".servermanage-upload-").isEmpty());
    }

    @Test
    void p01_publishRenameFailureRollsBackOriginalFromBackup() throws Exception {
        // Force two-phase switch so rename(target -> backup) runs before injected failure on rename(temp -> target)
        connect(LocalAtomicFileOps.defaultOps(), false);
        Path remoteTarget = harness.getSftpRoot().resolve("releases/rollback.jar");
        byte[] oldBytes = "STABLE_BEFORE_FAILED_PUBLISH".getBytes(StandardCharsets.UTF_8);
        Files.write(remoteTarget, oldBytes);

        Path localNew = tempDir.resolve("rollback.jar");
        Files.write(localNew, "NEW_VERSION_THAT_FAILS_TO_PUBLISH".getBytes(StandardCharsets.UTF_8));

        harness.injectFailPublishRenameTo("rollback.jar");
        ctx.getFileUploadService().setConflictResolver((t, s) -> ConflictDecision.overwrite(true));

        UploadTask task = ctx.getFileUploadService().enqueueFiles(List.of(localNew), "/releases").get(0);
        waitForTerminalStatus(task);

        assertEquals(UploadStatus.FAILED, task.getStatus());
        assertEquals(OriginalFileSafety.RESTORED_FROM_BACKUP, task.getOriginalFileSafety());
        assertTrue(task.getErrorSummary().contains("已自动从备份恢复原文件"));
        assertTrue(Files.exists(remoteTarget), "Original target must be restored");
        assertArrayEquals(oldBytes, Files.readAllBytes(remoteTarget), "Restored bytes must match original exactly");
        assertTrue(findFilesMatching(harness.getSftpRoot().resolve("releases"), ".servermanage-upload-").isEmpty());
    }

    @Test
    void p01_renameCollisionAndSkipDoNotCorruptOrCreateTemp() throws Exception {
        connect(LocalAtomicFileOps.defaultOps(), true);
        Path fileA = harness.getSftpRoot().resolve("releases/app.yml");
        Path fileB = harness.getSftpRoot().resolve("releases/app-alt.yml");
        Files.writeString(fileA, "ORIGINAL_A", StandardCharsets.UTF_8);
        Files.writeString(fileB, "ORIGINAL_B", StandardCharsets.UTF_8);

        Path local = tempDir.resolve("app.yml");
        Files.writeString(local, "NEW_CONTENT_C", StandardCharsets.UTF_8);

        // 1. Rename once into another colliding name (app-alt.yml), then rename to clean app-v3.yml
        AtomicInteger conflictCalls = new AtomicInteger(0);
        ctx.getFileUploadService().setConflictResolver((t, s) -> {
            int n = conflictCalls.incrementAndGet();
            if (n == 1) return ConflictDecision.rename("app-alt.yml");
            return ConflictDecision.rename("app-v3.yml");
        });
        UploadTask renameTask = ctx.getFileUploadService().enqueueFiles(List.of(local), "/releases").get(0);
        waitForTerminalStatus(renameTask);
        assertEquals(UploadStatus.COMPLETED, renameTask.getStatus());
        assertEquals(2, conflictCalls.get(), "Must re-check conflict after rename");
        assertEquals("ORIGINAL_A", Files.readString(fileA, StandardCharsets.UTF_8));
        assertEquals("ORIGINAL_B", Files.readString(fileB, StandardCharsets.UTF_8));
        assertEquals("NEW_CONTENT_C", Files.readString(harness.getSftpRoot().resolve("releases/app-v3.yml"), StandardCharsets.UTF_8));

        // 2. Skip conflict must NEVER create a temporary file
        harness.resetFaults();
        ctx.getFileUploadService().setConflictResolver((t, s) -> ConflictDecision.skip());
        UploadTask skipTask = ctx.getFileUploadService().enqueueFiles(List.of(local), "/releases").get(0);
        waitForTerminalStatus(skipTask);
        assertEquals(UploadStatus.SKIPPED, skipTask.getStatus());
        assertEquals(0, harness.getTempFilesOpenedCount(), "SKIP must never create a remote temp file");
        assertEquals("ORIGINAL_A", Files.readString(fileA, StandardCharsets.UTF_8));
    }

    @Test
    void p01_backupRetentionAndManagedTempCleanupOnlyTouchAppFiles() throws Exception {
        connect(LocalAtomicFileOps.defaultOps(), true);
        Instant now = Instant.parse("2026-12-22T12:00:00Z");

        String oldBackupName = RemoteTempBackupNaming.remoteFileName(
                RemoteTempBackupNaming.newRemoteBackupPath("/releases", "app.jar", now.minus(10, ChronoUnit.DAYS), "abcdef12"));
        String recentBackupName = RemoteTempBackupNaming.remoteFileName(
                RemoteTempBackupNaming.newRemoteBackupPath("/releases", "app.jar", now.minus(2, ChronoUnit.DAYS), "12345678"));
        String userBakName = "manual-user-backup.bak";
        String leftoverPartName = ".servermanage-upload-deadbeef.part";

        Files.writeString(harness.getSftpRoot().resolve("releases").resolve(oldBackupName), "old-bak");
        Files.writeString(harness.getSftpRoot().resolve("releases").resolve(recentBackupName), "recent-bak");
        Files.writeString(harness.getSftpRoot().resolve("releases").resolve(userBakName), "user-bak");
        Files.writeString(harness.getSftpRoot().resolve("releases").resolve(leftoverPartName), "orphan-part");

        // Retention = 7 days: ONLY oldBackupName should be cleaned
        ctx.getFileUploadService().setBackupRetentionDays(7);
        List<String> cleaned = ctx.getFileUploadService().cleanupExpiredBackups("/releases", now);
        assertEquals(1, cleaned.size());
        assertTrue(cleaned.get(0).endsWith(oldBackupName));
        assertFalse(Files.exists(harness.getSftpRoot().resolve("releases").resolve(oldBackupName)));
        assertTrue(Files.exists(harness.getSftpRoot().resolve("releases").resolve(recentBackupName)), "Recent backup must stay");
        assertTrue(Files.exists(harness.getSftpRoot().resolve("releases").resolve(userBakName)), "User .bak file must stay");

        // Managed temp cleanup deletes .servermanage-upload-*.part and refuses normal user files
        ctx.getServerConnectionService().deleteManagedTempFile("/releases/" + leftoverPartName);
        assertFalse(Files.exists(harness.getSftpRoot().resolve("releases").resolve(leftoverPartName)));
        assertThrows(IllegalArgumentException.class,
                () -> ctx.getServerConnectionService().deleteManagedTempFile("/releases/" + userBakName));
        assertTrue(Files.exists(harness.getSftpRoot().resolve("releases").resolve(userBakName)));
    }

    // ===================== P0-2: SAFE LOCAL DOWNLOAD TESTS =====================

    @Test
    void p02_newAndOverwriteDownloadSucceedIncludingAtomicAndFallbackModes() throws Exception {
        // 1. Default Windows NTFS atomic replace
        connect(LocalAtomicFileOps.defaultOps(), true);
        byte[] remoteBytes = makePayload(96 * 1024, (byte) 'R');
        Files.write(harness.getSftpRoot().resolve("releases/dl.bin"), remoteBytes);

        Path newLocal = tempDir.resolve("dl-new.bin");
        SafeDownloadResult resNew = ctx.getFileDownloadService().downloadSynchronously(
                "/releases/dl.bin", remoteBytes.length, newLocal, true, false, null);
        assertTrue(resNew.atomicReplaceUsed());
        assertArrayEquals(remoteBytes, Files.readAllBytes(newLocal));

        // 2. Overwrite existing local file atomically
        Path existingLocal = tempDir.resolve("dl-existing.bin");
        Files.writeString(existingLocal, "OLD_LOCAL_BACKUP", StandardCharsets.UTF_8);
        SafeDownloadResult resOverwrite = ctx.getFileDownloadService().downloadSynchronously(
                "/releases/dl.bin", remoteBytes.length, existingLocal, true, false, null);
        assertTrue(resOverwrite.atomicReplaceUsed());
        assertArrayEquals(remoteBytes, Files.readAllBytes(existingLocal));

        // 3. Fallback when OS does not support atomic move: backup -> move -> succeed
        LocalAtomicFileOps noAtomicOps = new DelegatingLocalFileOps(LocalAtomicFileOps.defaultOps()) {
            @Override
            public void atomicReplace(Path source, Path target) throws IOException {
                throw new AtomicMoveNotSupportedException(source.toString(), target.toString(), "Simulated FS without atomic move");
            }
        };
        connect(noAtomicOps, true);
        Path fallbackLocal = tempDir.resolve("dl-fallback.bin");
        Files.writeString(fallbackLocal, "OLD_LOCAL_FALLBACK", StandardCharsets.UTF_8);
        SafeDownloadResult resFallback = ctx.getFileDownloadService().downloadSynchronously(
                "/releases/dl.bin", remoteBytes.length, fallbackLocal, true, true, null);
        assertFalse(resFallback.atomicReplaceUsed());
        assertEquals(OriginalFileSafety.BACKUP_RETAINED, resFallback.originalFileSafety());
        assertNotNull(resFallback.backupLocalPath());
        assertEquals("OLD_LOCAL_FALLBACK", Files.readString(resFallback.backupLocalPath(), StandardCharsets.UTF_8));
        assertArrayEquals(remoteBytes, Files.readAllBytes(fallbackLocal));
    }

    @Test
    void p02_cancelMidDownloadPreservesExistingLocalFileAndCleansTemp() throws Exception {
        connect(LocalAtomicFileOps.defaultOps(), true);
        byte[] remoteBytes = makePayload(512 * 1024, (byte) 'M');
        Files.write(harness.getSftpRoot().resolve("releases/big.bin"), remoteBytes);

        Path existingLocal = tempDir.resolve("keep-me.bin");
        byte[] oldLocalBytes = "VALUABLE_LOCAL_BACKUP_DO_NOT_DELETE".getBytes(StandardCharsets.UTF_8);
        Files.write(existingLocal, oldLocalBytes);

        AtomicBoolean cancelFlag = new AtomicBoolean(false);
        assertThrows(CancellationException.class, () ->
                ctx.getServerConnectionService().downloadFileSafely(
                        "/releases/big.bin",
                        existingLocal,
                        SafeDownloadOptions.defaults(true, false),
                        cancelFlag,
                        bytes -> {
                            if (bytes >= 64 * 1024) {
                                cancelFlag.set(true);
                            }
                        }));

        assertArrayEquals(oldLocalBytes, Files.readAllBytes(existingLocal), "Original local file must stay intact after cancel");
        assertTrue(findFilesMatching(tempDir, ".servermanage-download-").isEmpty(), "Local download temp must be removed");
    }

    @Test
    void p02_diskFullMidDownloadPreservesExistingLocalFile() throws Exception {
        LocalAtomicFileOps diskFullOps = new DelegatingLocalFileOps(LocalAtomicFileOps.defaultOps()) {
            @Override
            public OutputStream openNewTempFile(Path tempFile) throws IOException {
                OutputStream real = super.openNewTempFile(tempFile);
                return new FilterOutputStream(real) {
                    long written = 0;
                    @Override
                    public void write(byte[] b, int off, int len) throws IOException {
                        written += len;
                        if (written > 64 * 1024) {
                            throw new IOException("There is not enough space on the disk");
                        }
                        out.write(b, off, len);
                    }
                };
            }
        };
        connect(diskFullOps, true);
        Files.write(harness.getSftpRoot().resolve("releases/diskfull.bin"), makePayload(256 * 1024, (byte) 'F'));

        Path existingLocal = tempDir.resolve("diskfull-target.bin");
        byte[] oldLocalBytes = "SAFE_LOCAL_BEFORE_DISK_FULL".getBytes(StandardCharsets.UTF_8);
        Files.write(existingLocal, oldLocalBytes);

        SftpException err = assertThrows(SftpException.class, () ->
                ctx.getFileDownloadService().downloadSynchronously(
                        "/releases/diskfull.bin", 256 * 1024, existingLocal, true, false, null));
        assertTrue(err.getUserMessage().contains("磁盘空间不足"));
        assertTrue(err.getUserMessage().contains("原本地文件保持完整"));
        assertArrayEquals(oldLocalBytes, Files.readAllBytes(existingLocal));
        assertTrue(findFilesMatching(tempDir, ".servermanage-download-").isEmpty());
    }

    @Test
    void p02_localTempSizeMismatchRefusesReplaceAndPreservesOriginal() throws Exception {
        LocalAtomicFileOps mismatchSizeOps = new DelegatingLocalFileOps(LocalAtomicFileOps.defaultOps()) {
            @Override
            public long size(Path path) throws IOException {
                if (path.getFileName().toString().startsWith(".servermanage-download-")) {
                    return 42L; // Simulated truncated local temp file
                }
                return super.size(path);
            }
        };
        connect(mismatchSizeOps, true);
        byte[] remoteBytes = makePayload(32 * 1024, (byte) 'S');
        Files.write(harness.getSftpRoot().resolve("releases/mismatch.bin"), remoteBytes);

        Path existingLocal = tempDir.resolve("mismatch-target.bin");
        byte[] oldLocalBytes = "ORIGINAL_LOCAL_BEFORE_MISMATCH".getBytes(StandardCharsets.UTF_8);
        Files.write(existingLocal, oldLocalBytes);

        SftpException err = assertThrows(SftpException.class, () ->
                ctx.getFileDownloadService().downloadSynchronously(
                        "/releases/mismatch.bin", remoteBytes.length, existingLocal, true, false, null));
        assertEquals(SftpException.ErrorKind.VERIFICATION_FAILED, err.getKind());
        assertTrue(err.getUserMessage().contains("原本地文件保持完整"));
        assertArrayEquals(oldLocalBytes, Files.readAllBytes(existingLocal));
        assertTrue(findFilesMatching(tempDir, ".servermanage-download-").isEmpty());
    }

    @Test
    void p02_streamErrorMidDownloadPreservesOriginalLocalFile() throws Exception {
        connect(LocalAtomicFileOps.defaultOps(), true);
        byte[] remoteBytes = makePayload(300 * 1024, (byte) 'E');
        Files.write(harness.getSftpRoot().resolve("releases/stream-err.bin"), remoteBytes);

        Path existingLocal = tempDir.resolve("stream-err-target.bin");
        byte[] oldLocalBytes = "ORIGINAL_LOCAL_BEFORE_STREAM_ERR".getBytes(StandardCharsets.UTF_8);
        Files.write(existingLocal, oldLocalBytes);

        harness.injectFailDownloadReadAfter(80 * 1024);

        SftpException err = assertThrows(SftpException.class, () ->
                ctx.getFileDownloadService().downloadSynchronously(
                        "/releases/stream-err.bin", remoteBytes.length, existingLocal, true, false, null));
        assertTrue(err.getUserMessage().contains("原本地文件保持完整"));
        assertArrayEquals(oldLocalBytes, Files.readAllBytes(existingLocal));
        assertTrue(findFilesMatching(tempDir, ".servermanage-download-").isEmpty());
    }

    private static byte[] makePayload(int size, byte fill) {
        byte[] data = new byte[size];
        Arrays.fill(data, fill);
        return data;
    }

    private static List<Path> findFilesMatching(Path dir, String prefix) throws IOException {
        try (var stream = Files.list(dir)) {
            return stream.filter(p -> p.getFileName().toString().startsWith(prefix)).toList();
        }
    }

    private static class DelegatingLocalFileOps implements LocalAtomicFileOps {
        private final LocalAtomicFileOps delegate;

        DelegatingLocalFileOps(LocalAtomicFileOps delegate) {
            this.delegate = delegate;
        }

        @Override public void createDirectories(Path dir) throws IOException { delegate.createDirectories(dir); }
        @Override public OutputStream openNewTempFile(Path tempFile) throws IOException { return delegate.openNewTempFile(tempFile); }
        @Override public boolean exists(Path path) { return delegate.exists(path); }
        @Override public boolean isRegularFile(Path path) { return delegate.isRegularFile(path); }
        @Override public long size(Path path) throws IOException { return delegate.size(path); }
        @Override public void deleteIfExists(Path path) throws IOException { delegate.deleteIfExists(path); }
        @Override public void atomicReplace(Path source, Path target) throws IOException { delegate.atomicReplace(source, target); }
        @Override public void moveReplace(Path source, Path target) throws IOException { delegate.moveReplace(source, target); }
    }
}
