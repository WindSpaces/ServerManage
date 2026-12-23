package com.opsassistant.support;

import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.ExitCallback;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.Command;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.server.session.ServerSession;
import org.apache.sshd.sftp.server.FileHandle;
import org.apache.sshd.sftp.server.Handle;
import org.apache.sshd.sftp.server.SftpEventListener;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.CopyOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * Reusable embedded Apache MINA SSHD SFTP test server with deterministic protocol-level fault injection.
 */
public class FaultInjectingSftpHarness implements AutoCloseable {
    private final Path sftpRoot;
    private final SshServer sshServer;

    private final AtomicLong failWriteAfterBytes = new AtomicLong(-1L);
    private final AtomicLong writtenOnTempAccumulator = new AtomicLong(0L);

    private final AtomicLong failReadAfterBytes = new AtomicLong(-1L);
    private final AtomicLong readAccumulator = new AtomicLong(0L);

    private final AtomicLong truncateTempOnCloseToBytes = new AtomicLong(-1L);
    private final AtomicReference<String> failRenameIntoTargetName = new AtomicReference<>(null);
    private final AtomicReference<String> disconnectOnRenameIntoTargetName = new AtomicReference<>(null);
    private final AtomicReference<String> failMkdirForName = new AtomicReference<>(null);
    private final AtomicReference<Function<String, String>> execCommandHandler = new AtomicReference<>(null);
    private final AtomicInteger tempFilesOpenedCount = new AtomicInteger(0);

    public FaultInjectingSftpHarness(Path tempDir) throws Exception {
        this.sftpRoot = tempDir.resolve("fault-sftp-root");
        Files.createDirectories(sftpRoot);

        SftpSubsystemFactory sftpFactory = new SftpSubsystemFactory.Builder().build();
        sftpFactory.addSftpEventListener(new SftpEventListener() {
            @Override
            public void open(ServerSession session, String remoteHandle, Handle localHandle) {
                Path p = localHandle.getFile();
                if (p != null && p.getFileName() != null
                        && p.getFileName().toString().startsWith(".servermanage-upload-")) {
                    tempFilesOpenedCount.incrementAndGet();
                }
            }

            @Override
            public void writing(ServerSession session, String remoteHandle, FileHandle localHandle,
                                long offset, byte[] data, int dataOffset, int dataLen) throws IOException {
                long limit = failWriteAfterBytes.get();
                if (limit >= 0) {
                    long total = writtenOnTempAccumulator.addAndGet(dataLen);
                    if (total >= limit) {
                        session.close(true);
                        throw new IOException("Injected mid-upload network disconnect at " + total + " bytes");
                    }
                }
            }

            @Override
            public void closed(ServerSession session, String remoteHandle, Handle localHandle, Throwable thrown)
                    throws IOException {
                long truncateTo = truncateTempOnCloseToBytes.get();
                if (truncateTo >= 0 && thrown == null && localHandle != null && localHandle.getFile() != null) {
                    Path f = localHandle.getFile();
                    String name = f.getFileName() == null ? "" : f.getFileName().toString();
                    if (name.startsWith(".servermanage-upload-") && name.endsWith(".part") && Files.isRegularFile(f)) {
                        try (FileChannel ch = FileChannel.open(f, StandardOpenOption.WRITE)) {
                            ch.truncate(Math.min(truncateTo, ch.size()));
                        }
                    }
                }
            }

            @Override
            public void creating(ServerSession session, Path path, Map<String, ?> attrs) throws IOException {
                String blockedDir = failMkdirForName.get();
                if (blockedDir != null && path != null && path.getFileName() != null
                        && blockedDir.equals(path.getFileName().toString())) {
                    throw new IOException("Injected mkdir failure for " + blockedDir);
                }
            }

            @Override
            public void moving(ServerSession session, Path srcPath, Path dstPath, Collection<CopyOption> opts)
                    throws IOException {
                if (srcPath != null && dstPath != null) {
                    String srcName = srcPath.getFileName() == null ? "" : srcPath.getFileName().toString();
                    String dstName = dstPath.getFileName() == null ? "" : dstPath.getFileName().toString();
                    String disconnectTarget = disconnectOnRenameIntoTargetName.get();
                    if (disconnectTarget != null && srcName.startsWith(".servermanage-upload-")
                            && disconnectTarget.equals(dstName)) {
                        session.close(true);
                        throw new IOException("Injected disconnect during publish rename for " + dstName);
                    }
                    String blockedTarget = failRenameIntoTargetName.get();
                    if (blockedTarget != null && srcName.startsWith(".servermanage-upload-")
                            && blockedTarget.equals(dstName)) {
                        throw new IOException("Injected publish rename failure for " + dstName);
                    }
                }
            }

            @Override
            public void reading(ServerSession session, String remoteHandle, FileHandle localHandle,
                                long offset, byte[] data, int dataOffset, int dataLen) throws IOException {
                long limit = failReadAfterBytes.get();
                if (limit >= 0) {
                    long total = readAccumulator.addAndGet(dataLen);
                    if (total >= limit) {
                        session.close(true);
                        throw new IOException("Injected mid-download stream interruption at " + total + " bytes");
                    }
                }
            }
        });

        sshServer = SshServer.setUpDefaultServer();
        sshServer.setHost("127.0.0.1");
        sshServer.setPort(0);
        sshServer.setKeyPairProvider(new SimpleGeneratorHostKeyProvider(tempDir.resolve("fault-hostkey.ser")));
        sshServer.setPasswordAuthenticator((u, p, s) -> "testuser".equals(u) && "testpass".equals(p));
        sshServer.setSubsystemFactories(List.of(sftpFactory));
        sshServer.setCommandFactory((channelSession, command) -> new Command() {
            private OutputStream out;
            private ExitCallback exitCallback;

            @Override public void setInputStream(InputStream in) {}
            @Override public void setOutputStream(OutputStream out) { this.out = out; }
            @Override public void setErrorStream(OutputStream err) {}
            @Override public void setExitCallback(ExitCallback callback) { this.exitCallback = callback; }

            @Override
            public void start(ChannelSession channel, Environment env) throws IOException {
                Function<String, String> handler = execCommandHandler.get();
                String result = handler == null ? "" : handler.apply(command);
                if (result != null && !result.isEmpty() && out != null) {
                    out.write(result.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
                if (exitCallback != null) {
                    exitCallback.onExit(handler == null ? 127 : 0);
                }
            }

            @Override public void destroy(ChannelSession channel) {}
        });
        sshServer.setFileSystemFactory(new VirtualFileSystemFactory(sftpRoot));
        sshServer.start();
    }

    public int getPort() {
        return sshServer.getPort();
    }

    public Path getSftpRoot() {
        return sftpRoot;
    }

    public void resetFaults() {
        failWriteAfterBytes.set(-1L);
        writtenOnTempAccumulator.set(0L);
        failReadAfterBytes.set(-1L);
        readAccumulator.set(0L);
        truncateTempOnCloseToBytes.set(-1L);
        failRenameIntoTargetName.set(null);
        disconnectOnRenameIntoTargetName.set(null);
        failMkdirForName.set(null);
        execCommandHandler.set(null);
        tempFilesOpenedCount.set(0);
    }

    public void injectDisconnectDuringPublishRenameTo(String targetFileName) {
        disconnectOnRenameIntoTargetName.set(targetFileName);
    }

    public void injectFailMkdirForName(String dirName) {
        failMkdirForName.set(dirName);
    }

    public void setExecCommandHandler(Function<String, String> handler) {
        execCommandHandler.set(handler);
    }

    public void injectDisconnectDuringWriteAfter(long bytes) {
        writtenOnTempAccumulator.set(0L);
        failWriteAfterBytes.set(bytes);
    }

    public void injectTruncateTempFileOnClose(long truncatedBytes) {
        truncateTempOnCloseToBytes.set(truncatedBytes);
    }

    public void injectFailPublishRenameTo(String targetFileName) {
        failRenameIntoTargetName.set(targetFileName);
    }

    public void injectFailDownloadReadAfter(long bytes) {
        readAccumulator.set(0L);
        failReadAfterBytes.set(bytes);
    }

    public int getTempFilesOpenedCount() {
        return tempFilesOpenedCount.get();
    }

    @Override
    public void close() throws Exception {
        EmbeddedSshdLifecycle.stopGracefully(sshServer);
    }
}
