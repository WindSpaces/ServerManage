package com.opsassistant;

import com.opsassistant.app.AppContext;
import com.opsassistant.domain.server.AuthType;
import com.opsassistant.domain.server.HostKeyInfo;
import com.opsassistant.domain.server.RemoteFileEntry;
import com.opsassistant.domain.server.ServerProfile;
import com.opsassistant.domain.transfer.ConflictDecision;
import com.opsassistant.domain.transfer.UploadStatus;
import com.opsassistant.domain.transfer.UploadTask;
import com.opsassistant.infrastructure.sftp.AnsiStripper;
import com.opsassistant.infrastructure.sftp.HostKeyPromptCallback;
import com.opsassistant.infrastructure.sftp.SftpException;
import com.opsassistant.infrastructure.sftp.SshShellSession;
import com.opsassistant.support.EmbeddedSshdLifecycle;
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.ExitCallback;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.Command;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class SftpIntegrationTest {

    @TempDir
    Path tempDir;

    private SshServer sshServer;
    private Path sftpRoot;
    private Path hostKeyFile;
    private AppContext ctx;

    @BeforeEach
    void setUp() throws Exception {
        sftpRoot = tempDir.resolve("sftp-root");
        Files.createDirectories(sftpRoot);
        hostKeyFile = tempDir.resolve("server-hostkey.ser");

        sshServer = startEmbeddedSftpServer(hostKeyFile, sftpRoot);
        ctx = new AppContext(tempDir.resolve("app-data"));
    }

    @AfterEach
    void tearDown() throws Exception {
        if (ctx != null) ctx.shutdown();
        EmbeddedSshdLifecycle.stopGracefully(sshServer);
    }

    private SshServer startEmbeddedSftpServer(Path keyFile, Path root) throws Exception {
        SshServer server = SshServer.setUpDefaultServer();
        server.setHost("127.0.0.1");
        server.setPort(0);
        server.setKeyPairProvider(new SimpleGeneratorHostKeyProvider(keyFile));
        server.setPasswordAuthenticator((username, password, session) ->
                "testuser".equals(username) && "testpass".equals(password));
        server.setPublickeyAuthenticator((username, key, session) -> "testuser".equals(username));
        server.setShellFactory(channel -> new EchoTestShellCommand());
        server.setSubsystemFactories(List.of(new SftpSubsystemFactory()));
        server.setFileSystemFactory(new VirtualFileSystemFactory(root));
        server.start();
        return server;
    }

    @Test
    void hostKeyVerificationAcceptRejectAndMismatchBlock() throws Exception {
        ServerProfile profile = new ServerProfile();
        profile.setName("local-test");
        profile.setHost("127.0.0.1");
        profile.setPort(sshServer.getPort());
        profile.setUsername("testuser");
        profile.setAuthType(AuthType.PASSWORD);
        ctx.getServerConnectionService().saveProfile(profile);

        // 1. Rejecting unknown host key must abort connection
        SftpException rejected = assertThrows(SftpException.class, () ->
                ctx.getServerConnectionService().connect(profile, "testpass", null, new HostKeyPromptCallback() {
                    @Override public boolean confirmUnknownHostKey(HostKeyInfo info) { return false; }
                    @Override public void onHostKeyMismatch(HostKeyInfo info) {}
                    @Override public void onHostKeyAccepted(HostKeyInfo info) {}
                }));
        assertEquals(SftpException.ErrorKind.HOST_KEY_REJECTED, rejected.getKind());
        assertFalse(ctx.getServerConnectionService().isConnected());

        // 2. Accepting unknown host key connects & persists SHA-256 fingerprint
        ctx.getServerConnectionService().connect(profile, "testpass", null, new HostKeyPromptCallback() {
            @Override public boolean confirmUnknownHostKey(HostKeyInfo info) {
                assertTrue(info.sha256Fingerprint().startsWith("SHA256:"));
                return true;
            }
            @Override public void onHostKeyMismatch(HostKeyInfo info) {}
            @Override public void onHostKeyAccepted(HostKeyInfo info) {}
        });
        assertTrue(ctx.getServerConnectionService().isConnected());
        ServerProfile saved = ctx.getServerConnectionService().findProfile(profile.getId()).orElseThrow();
        assertNotNull(saved.getHostKeyFingerprint());
        assertTrue(saved.getHostKeyFingerprint().startsWith("SHA256:"));

        // 3. Changing server host key must block connection with HOST_KEY_MISMATCH
        ctx.getServerConnectionService().disconnect();
        EmbeddedSshdLifecycle.stopGracefully(sshServer);
        Path newKeyFile = tempDir.resolve("different-hostkey.ser");
        sshServer = startEmbeddedSftpServer(newKeyFile, sftpRoot);
        saved.setPort(sshServer.getPort());
        ctx.getServerConnectionService().saveProfile(saved);

        AtomicBoolean mismatchNotified = new AtomicBoolean(false);
        SftpException mismatch = assertThrows(SftpException.class, () ->
                ctx.getServerConnectionService().connect(saved, "testpass", null, new HostKeyPromptCallback() {
                    @Override public boolean confirmUnknownHostKey(HostKeyInfo info) { return true; }
                    @Override public void onHostKeyMismatch(HostKeyInfo info) { mismatchNotified.set(true); }
                    @Override public void onHostKeyAccepted(HostKeyInfo info) {}
                }));
        assertEquals(SftpException.ErrorKind.HOST_KEY_MISMATCH, mismatch.getKind());
        assertTrue(mismatchNotified.get());
    }

    @Test
    void directoryOperationsUploadConflictsAndRetry() throws Exception {
        ServerProfile profile = new ServerProfile();
        profile.setName("local-upload");
        profile.setHost("127.0.0.1");
        profile.setPort(sshServer.getPort());
        profile.setUsername("testuser");
        profile.setAuthType(AuthType.PASSWORD);
        ctx.getServerConnectionService().saveProfile(profile);

        ctx.getServerConnectionService().connect(profile, "testpass", null, new HostKeyPromptCallback() {
            @Override public boolean confirmUnknownHostKey(HostKeyInfo info) { return true; }
            @Override public void onHostKeyMismatch(HostKeyInfo info) {}
            @Override public void onHostKeyAccepted(HostKeyInfo info) {}
        });

        // Create directory & verify listing
        ctx.getServerConnectionService().createDirectory("/", "releases");
        List<RemoteFileEntry> rootEntries = ctx.getServerConnectionService().listDirectory("/");
        assertTrue(rootEntries.stream().anyMatch(e -> e.directory() && "releases".equals(e.name())));

        // Prepare two local files
        Path file1 = tempDir.resolve("app-2.4.0.jar");
        Path file2 = tempDir.resolve("config.yml");
        Files.writeString(file1, "BINARY_JAR_CONTENT_V240", StandardCharsets.UTF_8);
        Files.writeString(file2, "server:\n  port: 8080\n", StandardCharsets.UTF_8);

        // Upload both files
        CountDownLatch firstBatch = new CountDownLatch(2);
        ctx.getFileUploadService().addTaskListener(t -> {
            if (t.getStatus() == UploadStatus.COMPLETED) {
                firstBatch.countDown();
            }
        });
        ctx.getFileUploadService().enqueueFiles(List.of(file1, file2), "/releases");
        assertTrue(firstBatch.await(15, TimeUnit.SECONDS));
        assertTrue(Files.exists(sftpRoot.resolve("releases/app-2.4.0.jar")));
        assertTrue(Files.exists(sftpRoot.resolve("releases/config.yml")));

        // Upload duplicate with RENAME conflict decision
        CountDownLatch renameLatch = new CountDownLatch(1);
        ctx.getFileUploadService().setConflictResolver((task, suggested) -> ConflictDecision.rename("config-v2.yml"));
        ctx.getFileUploadService().addTaskListener(t -> {
            if ("config-v2.yml".equals(t.getTargetFileName()) && t.getStatus() == UploadStatus.COMPLETED) {
                renameLatch.countDown();
            }
        });
        ctx.getFileUploadService().enqueueFiles(List.of(file2), "/releases");
        assertTrue(renameLatch.await(15, TimeUnit.SECONDS));
        assertTrue(Files.exists(sftpRoot.resolve("releases/config-v2.yml")));

        // Upload duplicate with SKIP conflict decision
        CountDownLatch skipLatch = new CountDownLatch(1);
        ctx.getFileUploadService().setConflictResolver((task, suggested) -> ConflictDecision.skip());
        ctx.getFileUploadService().addTaskListener(t -> {
            if (t.getStatus() == UploadStatus.SKIPPED) {
                skipLatch.countDown();
            }
        });
        List<UploadTask> skippedTasks = ctx.getFileUploadService().enqueueFiles(List.of(file1), "/releases");
        assertTrue(skipLatch.await(15, TimeUnit.SECONDS));
        assertEquals(UploadStatus.SKIPPED, skippedTasks.get(0).getStatus());
    }

    @Test
    void ed25519OpenSshPrivateKeyAuthenticationWorks() throws Exception {
        assertTrue(org.apache.sshd.common.util.security.SecurityUtils.isEDDSACurveSupported(),
                "Ed25519 support must be enabled on classpath");

        Path edKey = tempDir.resolve("test_ed25519");
        Process p = new ProcessBuilder("ssh-keygen", "-t", "ed25519", "-N", "", "-f", edKey.toString(), "-q")
                .redirectErrorStream(true)
                .start();
        assertEquals(0, p.waitFor(10, TimeUnit.SECONDS) ? p.exitValue() : -1);

        ServerProfile profile = new ServerProfile();
        profile.setName("local-ed25519");
        profile.setHost("127.0.0.1");
        profile.setPort(sshServer.getPort());
        profile.setUsername("testuser");
        profile.setAuthType(AuthType.PRIVATE_KEY);
        profile.setPrivateKeyPath(edKey.toString());
        ctx.getServerConnectionService().saveProfile(profile);

        ctx.getServerConnectionService().connect(profile, null, null, new HostKeyPromptCallback() {
            @Override public boolean confirmUnknownHostKey(HostKeyInfo info) { return true; }
            @Override public void onHostKeyMismatch(HostKeyInfo info) {}
            @Override public void onHostKeyAccepted(HostKeyInfo info) {}
        });
        assertTrue(ctx.getServerConnectionService().isConnected());
    }

    @Test
    void downloadSingleFileDeleteAndInteractiveShellWork() throws Exception {
        ServerProfile profile = new ServerProfile();
        profile.setName("local-ops");
        profile.setHost("127.0.0.1");
        profile.setPort(sshServer.getPort());
        profile.setUsername("testuser");
        profile.setAuthType(AuthType.PASSWORD);
        ctx.getServerConnectionService().saveProfile(profile);

        ctx.getServerConnectionService().connect(profile, "testpass", null, new HostKeyPromptCallback() {
            @Override public boolean confirmUnknownHostKey(HostKeyInfo info) { return true; }
            @Override public void onHostKeyMismatch(HostKeyInfo info) {}
            @Override public void onHostKeyAccepted(HostKeyInfo info) {}
        });

        // 1. Create remote file and directory
        ctx.getServerConnectionService().createDirectory("/", "logs");
        Path remoteFile = sftpRoot.resolve("logs/app.log");
        Files.writeString(remoteFile, "INFO service started successfully\n", StandardCharsets.UTF_8);

        // 2. Download remote file and verify exact contents
        Path downloaded = tempDir.resolve("downloaded-app.log");
        AtomicBoolean cancelFlag = new AtomicBoolean(false);
        ctx.getServerConnectionService().downloadFile("/logs/app.log", downloaded, cancelFlag, bytes -> {});
        assertEquals("INFO service started successfully\n", Files.readString(downloaded, StandardCharsets.UTF_8));

        // 3. Delete single file succeeds
        List<RemoteFileEntry> logEntries = ctx.getServerConnectionService().listDirectory("/logs");
        RemoteFileEntry appLogEntry = logEntries.stream()
                .filter(e -> "app.log".equals(e.name()))
                .findFirst().orElseThrow();
        ctx.getServerConnectionService().deleteRemoteFile(appLogEntry);
        assertFalse(Files.exists(remoteFile));

        // 4. Deleting a directory must be blocked by policy
        RemoteFileEntry logsDirEntry = ctx.getServerConnectionService().listDirectory("/").stream()
                .filter(e -> e.directory() && "logs".equals(e.name()))
                .findFirst().orElseThrow();
        SftpException dirDeleteErr = assertThrows(SftpException.class,
                () -> ctx.getServerConnectionService().deleteRemoteFile(logsDirEntry));
        assertTrue(dirDeleteErr.getUserMessage().contains("仅支持删除单个文件"));
        assertTrue(Files.exists(sftpRoot.resolve("logs")));

        // 5. Interactive SSH shell streams output and strips ANSI escape codes
        StringBuilder terminalOutput = new StringBuilder();
        CountDownLatch outputLatch = new CountDownLatch(1);
        try (SshShellSession shell = ctx.getServerConnectionService().openShellSession(
                chunk -> {
                    synchronized (terminalOutput) {
                        terminalOutput.append(chunk);
                        if (terminalOutput.toString().contains("ECHO: uname -a")) {
                            outputLatch.countDown();
                        }
                    }
                },
                reason -> {})) {
            assertTrue(shell.isOpen());
            shell.sendCommand("uname -a");
            assertTrue(outputLatch.await(10, TimeUnit.SECONDS), "Should receive interactive shell output");
            assertFalse(terminalOutput.toString().contains("\u001B["), "ANSI codes should be stripped");
        }
        assertEquals("hello", AnsiStripper.strip("\u001B[32mhello\u001B[0m"));
    }

    private static final class EchoTestShellCommand implements Command {
        private InputStream in;
        private OutputStream out;
        private ExitCallback exitCallback;
        private Thread worker;

        @Override public void setInputStream(InputStream in) { this.in = in; }
        @Override public void setOutputStream(OutputStream out) { this.out = out; }
        @Override public void setErrorStream(OutputStream err) {}
        @Override public void setExitCallback(ExitCallback callback) { this.exitCallback = callback; }

        @Override
        public void start(ChannelSession channel, Environment env) {
            worker = new Thread(() -> {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        String response = "\u001B[32mECHO: " + line + "\u001B[0m\r\n";
                        out.write(response.getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    }
                } catch (Exception ignored) {
                } finally {
                    if (exitCallback != null) exitCallback.onExit(0);
                }
            }, "mock-shell");
            worker.setDaemon(true);
            worker.start();
        }

        @Override
        public void destroy(ChannelSession channel) {
            if (worker != null) worker.interrupt();
        }
    }
}
