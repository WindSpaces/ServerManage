package com.opsassistant.infrastructure.sftp;

import com.opsassistant.domain.server.AuthType;
import com.opsassistant.domain.server.HostKeyInfo;
import com.opsassistant.domain.server.RemoteFileEntry;
import com.opsassistant.domain.server.ServerProfile;
import com.opsassistant.domain.transfer.OriginalFileSafety;
import com.opsassistant.domain.transfer.PublishPhase;
import com.opsassistant.domain.transfer.PublishPlanCheckpoint;
import com.opsassistant.domain.transfer.SafeDownloadOptions;
import com.opsassistant.domain.transfer.SafeDownloadResult;
import com.opsassistant.domain.transfer.SafeUploadOptions;
import com.opsassistant.domain.transfer.SafeUploadResult;
import com.opsassistant.domain.transfer.UploadVerificationMethod;
import com.opsassistant.domain.transfer.UploadVerificationStatus;
import com.opsassistant.infrastructure.security.LogSanitizer;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.channel.ChannelExec;
import org.apache.sshd.client.channel.ChannelShell;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.client.keyverifier.ServerKeyVerifier;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.SshException;
import org.apache.sshd.common.channel.PtyMode;
import org.apache.sshd.common.config.keys.FilePasswordProvider;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.digest.BuiltinDigests;
import org.apache.sshd.common.util.security.SecurityUtils;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;
import org.apache.sshd.sftp.client.extensions.CheckFileNameExtension;
import org.apache.sshd.sftp.client.extensions.CopyDataExtension;
import org.apache.sshd.sftp.client.extensions.openssh.OpenSSHPosixRenameExtension;
import org.apache.sshd.sftp.common.SftpConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.PublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

public class MinaSftpGateway implements SftpGateway {
    private static final Logger log = LoggerFactory.getLogger(MinaSftpGateway.class);
    private static final int STREAM_BUFFER_SIZE = 64 * 1024;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration AUTH_TIMEOUT = Duration.ofSeconds(15);

    private final Object sftpLock = new Object();
    private final AtomicInteger activeTransferOps = new AtomicInteger(0);
    private final LocalAtomicFileOps localFileOps;
    private final boolean allowServerExtensions;
    private volatile SshClient sshClient;
    private volatile ClientSession session;
    private volatile SftpClient sftpClient;

    public MinaSftpGateway() {
        this(LocalAtomicFileOps.defaultOps(), true);
    }

    public MinaSftpGateway(LocalAtomicFileOps localFileOps, boolean allowServerExtensions) {
        this.localFileOps = localFileOps == null ? LocalAtomicFileOps.defaultOps() : localFileOps;
        this.allowServerExtensions = allowServerExtensions;
    }

    @Override
    public void connect(ServerProfile profile, String password, String passphrase, HostKeyPromptCallback callback) {
        synchronized (sftpLock) {
            disconnect();

            AtomicReference<SftpException> hostKeyFailure = new AtomicReference<>();
            AtomicReference<HostKeyInfo> acceptedUnknownKey = new AtomicReference<>();

            SshClient client = SshClient.setUpDefaultClient();
            client.setServerKeyVerifier(new ServerKeyVerifier() {
                @Override
                public boolean verifyServerKey(ClientSession clientSession, SocketAddress remoteAddress, PublicKey serverKey) {
                    String algorithm = KeyUtils.getKeyType(serverKey);
                    String fingerprint = KeyUtils.getFingerPrint(BuiltinDigests.sha256, serverKey);
                    String expected = profile.getHostKeyFingerprint();
                    HostKeyInfo info = new HostKeyInfo(profile.getHost(), profile.getPort(), algorithm, fingerprint, expected);

                    if (expected == null || expected.isBlank()) {
                        boolean trusted = callback != null && callback.confirmUnknownHostKey(info);
                        if (!trusted) {
                            hostKeyFailure.set(new SftpException(
                                    SftpException.ErrorKind.HOST_KEY_REJECTED,
                                    "已取消连接：未信任目标主机指纹（" + fingerprint + "）",
                                    "User rejected unknown host key: " + algorithm + " " + fingerprint));
                            return false;
                        }
                        acceptedUnknownKey.set(info);
                        return true;
                    }

                    if (!expected.equals(fingerprint)) {
                        if (callback != null) {
                            callback.onHostKeyMismatch(info);
                        }
                        hostKeyFailure.set(new SftpException(
                                SftpException.ErrorKind.HOST_KEY_MISMATCH,
                                "安全警告：主机指纹已发生变化，连接已被阻止！期望 " + expected + "，实际 " + fingerprint,
                                "Host key mismatch for " + profile.getHost() + ":" + profile.getPort()));
                        return false;
                    }
                    return true;
                }
            });

            try {
                client.start();
                ClientSession clientSession = client.connect(profile.getUsername(), profile.getHost(), profile.getPort())
                        .verify(CONNECT_TIMEOUT)
                        .getSession();

                if (profile.getAuthType() == AuthType.PASSWORD) {
                    if (password == null || password.isEmpty()) {
                        throw new SftpException(SftpException.ErrorKind.AUTH_FAILED,
                                "请输入服务器登录密码。", "Empty password");
                    }
                    clientSession.addPasswordIdentity(password);
                } else {
                    loadPrivateKeyIdentities(clientSession, profile.getPrivateKeyPath(), passphrase);
                }

                clientSession.auth().verify(AUTH_TIMEOUT);

                if (acceptedUnknownKey.get() != null && callback != null) {
                    callback.onHostKeyAccepted(acceptedUnknownKey.get());
                }

                SftpClient sftp = SftpClientFactory.instance().createSftpClient(clientSession);
                this.sshClient = client;
                this.session = clientSession;
                this.sftpClient = sftp;
                log.info("SFTP connected to {}@{}:{}", profile.getUsername(), profile.getHost(), profile.getPort());
            } catch (SftpException e) {
                safeClose(client, null, null);
                throw e;
            } catch (Exception e) {
                safeClose(client, null, null);
                if (hostKeyFailure.get() != null) {
                    throw hostKeyFailure.get();
                }
                throw translateConnectException(e, profile, password, passphrase);
            }
        }
    }

    private void loadPrivateKeyIdentities(ClientSession clientSession, String keyPathStr, String passphrase) {
        if (keyPathStr == null || keyPathStr.isBlank()) {
            throw new SftpException(SftpException.ErrorKind.PRIVATE_KEY_INVALID,
                    "未指定私钥文件路径。", "Missing privateKeyPath");
        }
        Path keyPath = Path.of(keyPathStr);
        if (!Files.exists(keyPath) || !Files.isRegularFile(keyPath) || !Files.isReadable(keyPath)) {
            throw new SftpException(SftpException.ErrorKind.PRIVATE_KEY_INVALID,
                    "私钥文件不存在或不可读：" + keyPathStr, "Unreadable key file");
        }
        try {
            FilePasswordProvider passwordProvider = (passphrase != null && !passphrase.isEmpty())
                    ? FilePasswordProvider.of(passphrase)
                    : FilePasswordProvider.EMPTY;
            Iterable<KeyPair> keyPairs = SecurityUtils.loadKeyPairIdentities(
                    clientSession,
                    org.apache.sshd.common.NamedResource.ofName(keyPath.toString()),
                    Files.newInputStream(keyPath),
                    passwordProvider);
            boolean added = false;
            if (keyPairs != null) {
                for (KeyPair kp : keyPairs) {
                    clientSession.addPublicKeyIdentity(kp);
                    added = true;
                }
            }
            if (!added) {
                throw new SftpException(SftpException.ErrorKind.PRIVATE_KEY_INVALID,
                        "无法从私钥文件解析出有效密钥，请检查密钥格式或私钥口令。", "No keypairs loaded");
            }
        } catch (SftpException e) {
            throw e;
        } catch (Exception e) {
            throw new SftpException(SftpException.ErrorKind.PRIVATE_KEY_INVALID,
                    "加载私钥失败，请检查私钥格式或口令是否正确。",
                    LogSanitizer.sanitize(e.getMessage(), passphrase), e);
        }
    }

    @Override
    public void disconnect() {
        SshClient c = this.sshClient;
        ClientSession s = this.session;
        SftpClient sftp = this.sftpClient;
        this.sftpClient = null;
        this.session = null;
        this.sshClient = null;
        safeClose(c, s, sftp);
    }

    /**
     * Lock-free connection state check so JavaFX UI thread never blocks on active SFTP I/O.
     */
    @Override
    public boolean isConnected() {
        SftpClient sftp = this.sftpClient;
        ClientSession sess = this.session;
        return sftp != null && sftp.isOpen() && sess != null && sess.isOpen();
    }

    @Override
    public boolean checkHealth() {
        if (!isConnected()) {
            return false;
        }
        // Do not block an ongoing upload/download stream — rely on live transport channel state while busy
        if (activeTransferOps.get() > 0) {
            return isConnected();
        }
        synchronized (sftpLock) {
            if (!isConnected()) {
                return false;
            }
            try {
                sftpClient.stat(".");
                return true;
            } catch (Exception e) {
                log.debug("SFTP lightweight health probe failed: {}", e.getMessage());
                return false;
            }
        }
    }

    @Override
    public String resolveInitialDirectory(String preferredDir) {
        synchronized (sftpLock) {
            ensureConnected();
            if (preferredDir != null && !preferredDir.isBlank()) {
                try {
                    String canonical = sftpClient.canonicalPath(preferredDir.trim());
                    SftpClient.Attributes attrs = sftpClient.stat(canonical);
                    if (attrs != null && attrs.isDirectory()) {
                        return canonical;
                    }
                } catch (IOException ignored) {
                    // Fall back to user's home directory
                }
            }
            try {
                return sftpClient.canonicalPath(".");
            } catch (IOException e) {
                return "/";
            }
        }
    }

    @Override
    public List<RemoteFileEntry> listDirectory(String remotePath) {
        synchronized (sftpLock) {
            ensureConnected();
            String target = (remotePath == null || remotePath.isBlank()) ? "/" : remotePath.trim();
            try {
                // Skip redundant canonicalPath round-trip when target is already a clean absolute POSIX path
                String canonical = isNormalizedAbsolutePath(target) ? target : sftpClient.canonicalPath(target);
                List<RemoteFileEntry> entries = new ArrayList<>();
                for (SftpClient.DirEntry entry : sftpClient.readDir(canonical)) {
                    String name = entry.getFilename();
                    if (".".equals(name) || "..".equals(name)) {
                        continue;
                    }
                    SftpClient.Attributes attrs = entry.getAttributes();
                    boolean isDir = attrs != null && attrs.isDirectory();
                    long size = attrs != null ? attrs.getSize() : 0L;
                    Instant mtime = (attrs != null && attrs.getModifyTime() != null)
                            ? attrs.getModifyTime().toInstant()
                            : Instant.EPOCH;
                    String perms = formatPermissions(attrs);
                    String fullPath = "/".equals(canonical) ? "/" + name : canonical + "/" + name;
                    entries.add(new RemoteFileEntry(name, fullPath, isDir, size, mtime, perms));
                }
                entries.sort(Comparator.comparing(RemoteFileEntry::directory).reversed()
                        .thenComparing(RemoteFileEntry::name, String.CASE_INSENSITIVE_ORDER));
                return entries;
            } catch (org.apache.sshd.sftp.common.SftpException e) {
                throw translateSftpStatus(e, target);
            } catch (UncheckedIOException e) {
                if (e.getCause() instanceof org.apache.sshd.sftp.common.SftpException sftpEx) {
                    throw translateSftpStatus(sftpEx, target);
                }
                throw new SftpException(SftpException.ErrorKind.REMOTE_PATH_ERROR,
                        "读取远程目录失败：" + target, LogSanitizer.sanitize(e.getMessage()), e);
            } catch (IOException e) {
                throw new SftpException(SftpException.ErrorKind.REMOTE_PATH_ERROR,
                        "读取远程目录失败：" + target, LogSanitizer.sanitize(e.getMessage()), e);
            }
        }
    }

    private boolean isNormalizedAbsolutePath(String path) {
        if (!path.startsWith("/")) return false;
        if (path.length() > 1 && path.endsWith("/")) return false;
        return !path.contains("//") && !path.contains("/.") && !path.endsWith("/.");
    }

    @Override
    public void createDirectory(String remotePath) {
        synchronized (sftpLock) {
            ensureConnected();
            try {
                sftpClient.mkdir(remotePath);
            } catch (org.apache.sshd.sftp.common.SftpException e) {
                throw translateSftpStatus(e, remotePath);
            } catch (IOException e) {
                throw new SftpException(SftpException.ErrorKind.REMOTE_PATH_ERROR,
                        "新建远程目录失败：" + remotePath, LogSanitizer.sanitize(e.getMessage()), e);
            }
        }
    }

    @Override
    public void removeEmptyDirectory(String remotePath) {
        synchronized (sftpLock) {
            ensureConnected();
            if (remotePath == null || remotePath.isBlank() || "/".equals(remotePath.trim())) {
                return;
            }
            try {
                sftpClient.rmdir(remotePath);
            } catch (Exception e) {
                log.debug("Could not rmdir {} (may be non-empty or already absent): {}", remotePath, e.getMessage());
            }
        }
    }

    @Override
    public boolean exists(String remotePath) {
        synchronized (sftpLock) {
            ensureConnected();
            try {
                sftpClient.stat(remotePath);
                return true;
            } catch (org.apache.sshd.sftp.common.SftpException e) {
                if (e.getStatus() == SftpConstants.SSH_FX_NO_SUCH_FILE) {
                    return false;
                }
                throw translateSftpStatus(e, remotePath);
            } catch (IOException e) {
                throw new SftpException(SftpException.ErrorKind.REMOTE_PATH_ERROR,
                        "检查远程路径失败：" + remotePath, LogSanitizer.sanitize(e.getMessage()), e);
            }
        }
    }

    @Override
    public long getRemoteFileSizeIfExists(String remotePath) {
        synchronized (sftpLock) {
            ensureConnected();
            SftpClient.Attributes attrs = statIfExists(remotePath);
            if (attrs == null || !attrs.isRegularFile()) {
                return -1L;
            }
            return attrs.getSize();
        }
    }

    @Override
    public boolean isDirectoryWritable(String remoteDir) {
        synchronized (sftpLock) {
            ensureConnected();
            try {
                SftpClient.Attributes attrs = sftpClient.stat(remoteDir);
                if (attrs == null || !attrs.isDirectory()) {
                    return false;
                }
                int perms = attrs.getPermissions();
                int rwx = perms & 0777;
                return rwx == 0 || (rwx & 0222) != 0;
            } catch (IOException e) {
                return false;
            }
        }
    }

    @Override
    public SafeUploadResult uploadFileSafely(Path localFile,
                                             String remoteFullPath,
                                             SafeUploadOptions options,
                                             AtomicBoolean cancelFlag,
                                             LongConsumer bytesTransferredCallback) {
        SafeUploadOptions effectiveOpts = options == null
                ? SafeUploadOptions.defaults(true, true, RemoteTempBackupNaming.DEFAULT_BACKUP_RETENTION_DAYS)
                : options;
        activeTransferOps.incrementAndGet();
        try {
            synchronized (sftpLock) {
            ensureConnected();
            if (localFile == null || !Files.exists(localFile) || !Files.isRegularFile(localFile) || !Files.isReadable(localFile)) {
                throw new SftpException(SftpException.ErrorKind.LOCAL_FILE_ERROR,
                        "本地文件不存在或不可读：" + (localFile == null ? "" : localFile.getFileName()),
                        String.valueOf(localFile));
            }

            long localSize;
            try {
                localSize = Files.size(localFile);
            } catch (IOException e) {
                throw new SftpException(SftpException.ErrorKind.LOCAL_FILE_ERROR,
                        "无法读取本地文件大小：" + localFile.getFileName(),
                        LogSanitizer.sanitize(e.getMessage()), e);
            }

            // Inspect current remote target before creating any temporary file
            SftpClient.Attributes existingTargetAttrs = statIfExists(remoteFullPath);
            boolean targetExisted = existingTargetAttrs != null;
            if (targetExisted && existingTargetAttrs.isDirectory()) {
                throw new SftpException(SftpException.ErrorKind.REMOTE_PATH_ERROR,
                        "远程目标路径是目录，不能直接覆盖：" + remoteFullPath, "Target is directory");
            }
            if (targetExisted && !effectiveOpts.overwriteExisting()) {
                throw new SftpException(SftpException.ErrorKind.CONFLICT,
                        "远程目标文件已存在且未授权覆盖，原文件保持完整：" + remoteFullPath,
                        "Target exists and overwriteExisting=false");
            }
            int preservedPerms = (targetExisted && existingTargetAttrs.getPermissions() > 0)
                    ? (existingTargetAttrs.getPermissions() & 07777)
                    : 0;
            long originalTargetSize = targetExisted ? existingTargetAttrs.getSize() : -1L;

            String tempRemotePath;
            long resumeOffset = 0L;
            boolean resumedFromTemp = false;
            String requestedResumeTemp = effectiveOpts.resumeFromTempRemotePath();
            if (requestedResumeTemp != null && !requestedResumeTemp.isBlank()
                    && RemoteTempBackupNaming.isUploadTempFileName(requestedResumeTemp)
                    && RemoteTempBackupNaming.parentRemoteDir(remoteFullPath)
                            .equals(RemoteTempBackupNaming.parentRemoteDir(requestedResumeTemp))) {
                SftpClient.Attributes partialAttrs = statIfExists(requestedResumeTemp);
                if (partialAttrs != null && partialAttrs.isRegularFile() && !partialAttrs.isSymbolicLink()
                        && partialAttrs.getSize() > 0 && partialAttrs.getSize() < localSize) {
                    tempRemotePath = requestedResumeTemp;
                    resumeOffset = partialAttrs.getSize();
                    resumedFromTemp = true;
                } else {
                    tempRemotePath = RemoteTempBackupNaming.newRemoteUploadTempPath(remoteFullPath);
                }
            } else {
                tempRemotePath = RemoteTempBackupNaming.newRemoteUploadTempPath(remoteFullPath);
            }

            byte[] buffer = new byte[STREAM_BUFFER_SIZE];
            long transferred = resumeOffset;
            boolean cancelled = false;
            boolean tempCreated = resumedFromTemp;

            EnumSet<SftpClient.OpenMode> openModes = resumedFromTemp
                    ? EnumSet.of(SftpClient.OpenMode.Write, SftpClient.OpenMode.Append)
                    : EnumSet.of(SftpClient.OpenMode.Write, SftpClient.OpenMode.Create, SftpClient.OpenMode.Exclusive);

            // Phase 1: Stream exclusively into a same-directory hidden temp file (NEVER open final target with Truncate)
            try (InputStream in = Files.newInputStream(localFile);
                 OutputStream out = sftpClient.write(tempRemotePath, openModes)) {
                tempCreated = true;
                if (effectiveOpts.onTempFileCreated() != null) {
                    effectiveOpts.onTempFileCreated().accept(tempRemotePath);
                }
                if (resumeOffset > 0) {
                    in.skipNBytes(resumeOffset);
                    if (bytesTransferredCallback != null) {
                        bytesTransferredCallback.accept(transferred);
                    }
                }
                int read;
                while ((read = in.read(buffer)) != -1) {
                    if ((cancelFlag != null && cancelFlag.get()) || Thread.currentThread().isInterrupted()) {
                        cancelled = true;
                        break;
                    }
                    out.write(buffer, 0, read);
                    transferred += read;
                    if (bytesTransferredCallback != null) {
                        bytesTransferredCallback.accept(transferred);
                    }
                }
                if (!cancelled) {
                    out.flush();
                }
            } catch (org.apache.sshd.sftp.common.SftpException e) {
                if (tempCreated) {
                    cleanupRemoteTempSilently(tempRemotePath);
                }
                String safetyNote = targetExisted ? "（原文件保持完整）" : "";
                SftpException translated = translateSftpStatus(e, remoteFullPath);
                throw new SftpException(translated.getKind(), translated.getUserMessage() + safetyNote,
                        translated.getTechnicalDetail(), e);
            } catch (IOException e) {
                boolean wasCancelled = (cancelFlag != null && cancelFlag.get()) || Thread.currentThread().isInterrupted();
                if (wasCancelled) {
                    cancelled = true;
                } else {
                    if (tempCreated && !resumedFromTemp) {
                        cleanupRemoteTempSilently(tempRemotePath);
                    }
                    String safetyNote = targetExisted ? "，原文件保持完整" : "";
                    throw new SftpException(SftpException.ErrorKind.TRANSFER_INTERRUPTED,
                            "文件上传中断（" + localFile.getFileName() + " → " + remoteFullPath + "）：连接已断开或网络超时" + safetyNote,
                            LogSanitizer.sanitize(e.getMessage()), e);
                }
            }

            if (cancelled) {
                // Clear interrupt flag temporarily so SFTP cleanup can execute cleanly over the session
                boolean wasInterrupted = Thread.interrupted();
                try {
                    if (tempCreated) {
                        cleanupRemoteTempSilently(tempRemotePath);
                    }
                } finally {
                    if (wasInterrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
                throw new CancellationException(targetExisted
                        ? "上传已取消：已清理临时文件，原文件保持完整"
                        : "上传已取消：已清理临时文件");
            }

            // Phase 2: Record TEMP_WRITTEN checkpoint, verify closed temporary file exists, is regular non-symlink,
            // matches exact local size, and optionally verify SHA-256 integrity
            emitCheckpointOrAbortBeforeTouch(effectiveOpts,
                    new PublishPlanCheckpoint(PublishPhase.TEMP_WRITTEN, targetExisted, remoteFullPath,
                            tempRemotePath, null, false, null),
                    tempRemotePath, targetExisted);

            if (effectiveOpts.onVerifying() != null) {
                effectiveOpts.onVerifying().run();
            }
            verifyRemoteTempFile(tempRemotePath, localSize, targetExisted);
            ChecksumCheckOutcome checksum = verifyRemoteTempSha256IfRequested(
                    localFile, tempRemotePath, targetExisted, effectiveOpts, cancelFlag);

            emitCheckpointOrAbortBeforeTouch(effectiveOpts,
                    new PublishPlanCheckpoint(PublishPhase.TEMP_VERIFIED, targetExisted, remoteFullPath,
                            tempRemotePath, null, false, null),
                    tempRemotePath, targetExisted);

            if (preservedPerms > 0) {
                try {
                    SftpClient.Attributes permAttrs = new SftpClient.Attributes();
                    permAttrs.setPermissions(preservedPerms);
                    sftpClient.setStat(tempRemotePath, permAttrs);
                } catch (Exception e) {
                    log.debug("Could not preserve POSIX permissions on {}: {}", tempRemotePath, e.getMessage());
                }
            }

            // Phase 3: Publish temp file to final target safely (atomic or durable backup+rollback)
            if (effectiveOpts.onReplacing() != null) {
                effectiveOpts.onReplacing().run();
            }
            return publishVerifiedRemoteTemp(
                    tempRemotePath, remoteFullPath, localSize, targetExisted, originalTargetSize,
                    effectiveOpts, checksum, resumedFromTemp);
            }
        } finally {
            activeTransferOps.decrementAndGet();
        }
    }

    private record ChecksumCheckOutcome(
            UploadVerificationStatus verificationStatus,
            UploadVerificationMethod verificationMethod,
            String localSha256,
            String remoteSha256
    ) {}

    private ChecksumCheckOutcome verifyRemoteTempSha256IfRequested(Path localFile,
                                                                   String tempRemotePath,
                                                                   boolean targetExisted,
                                                                   SafeUploadOptions opts,
                                                                   AtomicBoolean cancelFlag) {
        if (!opts.verifySha256()) {
            return new ChecksumCheckOutcome(
                    UploadVerificationStatus.SIZE_VERIFIED,
                    UploadVerificationMethod.SIZE_ONLY,
                    null, null);
        }
        String safetyNote = targetExisted ? "，原文件保持完整" : "";
        String localSha;
        try {
            localSha = LocalDigestUtil.sha256Hex(localFile, cancelFlag);
        } catch (CancellationException ce) {
            cleanupRemoteTempSilently(tempRemotePath);
            throw ce;
        } catch (IOException e) {
            cleanupRemoteTempSilently(tempRemotePath);
            throw new SftpException(SftpException.ErrorKind.VERIFICATION_FAILED,
                    "计算本地文件 SHA-256 失败，已中止发布" + safetyNote,
                    LogSanitizer.sanitize(e.getMessage()), e);
        }

        String remoteSha = null;
        UploadVerificationMethod method = UploadVerificationMethod.SIZE_ONLY;

        // Priority 1: Standard SFTP check-file-name extension
        if (allowServerExtensions && sftpClient != null) {
            try {
                CheckFileNameExtension checkExt = sftpClient.getExtension(CheckFileNameExtension.class);
                if (checkExt != null && checkExt.isSupported()) {
                    var entry = checkExt.checkFileName(tempRemotePath, List.of("sha256"), 0L, 0L, 0);
                    if (entry != null && entry.getValue() != null && !entry.getValue().isEmpty()) {
                        byte[] hashBytes = entry.getValue().iterator().next();
                        if (hashBytes != null && hashBytes.length == 32) {
                            remoteSha = LocalDigestUtil.toLowerHex(hashBytes);
                            method = UploadVerificationMethod.SFTP_CHECK_FILE_EXTENSION;
                        }
                    }
                }
            } catch (Exception e) {
                log.debug("SFTP check-file-name extension unavailable for {}: {}", tempRemotePath, e.getMessage());
            }
        }

        // Priority 2: User-approved fixed read-only checksum command (hardcoded template, strictly POSIX-escaped)
        if (remoteSha == null && opts.allowReadOnlyHashCommand()) {
            try {
                String cmd = LocalDigestUtil.buildReadOnlySha256Command(tempRemotePath);
                String output = executeReadOnlyCommand(cmd, Duration.ofSeconds(15));
                var parsed = LocalDigestUtil.parseHexSha256FromOutput(output);
                if (parsed.isPresent()) {
                    remoteSha = parsed.get();
                    method = UploadVerificationMethod.READONLY_EXEC_SHA256;
                }
            } catch (Exception e) {
                log.debug("Read-only SHA-256 command fallback unavailable for {}: {}", tempRemotePath, e.getMessage());
            }
        }

        // Priority 3: Neither available
        if (remoteSha == null) {
            if (opts.requireSha256Strict()) {
                cleanupRemoteTempSilently(tempRemotePath);
                throw new SftpException(SftpException.ErrorKind.VERIFICATION_FAILED,
                        "安全续传要求完成 SHA-256 内容校验，但当前服务端不支持且无法完成 SHA-256 校验，已阻断发布" + safetyNote,
                        "Strict SHA-256 required for safe resume, but server could not compute SHA-256");
            }
            return new ChecksumCheckOutcome(
                    UploadVerificationStatus.SIZE_VERIFIED,
                    UploadVerificationMethod.SIZE_ONLY,
                    localSha, null);
        }

        if (!localSha.equalsIgnoreCase(remoteSha)) {
            cleanupRemoteTempSilently(tempRemotePath);
            throw new SftpException(SftpException.ErrorKind.VERIFICATION_FAILED,
                    "SHA-256 完整性校验失败，已拒绝发布" + safetyNote
                            + "\n校验方式：" + method.getDisplayName()
                            + "\n本地 SHA-256：" + localSha
                            + "\n远端 SHA-256：" + remoteSha,
                    "SHA-256 mismatch (" + method + "): local=" + localSha + ", remote=" + remoteSha);
        }

        return new ChecksumCheckOutcome(
                UploadVerificationStatus.SHA256_VERIFIED,
                method,
                localSha,
                remoteSha);
    }

    private void verifyRemoteTempFile(String tempRemotePath, long expectedBytes, boolean targetExisted) {
        String safetyNote = targetExisted ? "，原文件保持完整" : "";
        try {
            SftpClient.Attributes attrs = sftpClient.lstat(tempRemotePath);
            if (attrs == null) {
                cleanupRemoteTempSilently(tempRemotePath);
                throw new SftpException(SftpException.ErrorKind.VERIFICATION_FAILED,
                        "上传校验失败：未找到远程临时文件，已中止发布" + safetyNote,
                        "lstat returned null for " + tempRemotePath);
            }
            if (!attrs.isRegularFile() || attrs.isSymbolicLink()) {
                cleanupRemoteTempSilently(tempRemotePath);
                throw new SftpException(SftpException.ErrorKind.VERIFICATION_FAILED,
                        "上传校验失败：远程临时目标不是普通文件，已中止发布" + safetyNote,
                        "Temp file is not regular file: " + tempRemotePath);
            }
            long remoteSize = attrs.getSize();
            if (remoteSize != expectedBytes) {
                cleanupRemoteTempSilently(tempRemotePath);
                throw new SftpException(SftpException.ErrorKind.VERIFICATION_FAILED,
                        "上传大小校验失败（本地 " + expectedBytes + " 字节，远程临时文件 " + remoteSize + " 字节），已拒绝替换" + safetyNote,
                        "Size mismatch: local=" + expectedBytes + ", remote=" + remoteSize);
            }
        } catch (SftpException e) {
            throw e;
        } catch (Exception e) {
            cleanupRemoteTempSilently(tempRemotePath);
            throw new SftpException(SftpException.ErrorKind.VERIFICATION_FAILED,
                    "上传校验失败：无法读取远程临时文件属性，已中止发布" + safetyNote,
                    LogSanitizer.sanitize(e.getMessage()), e);
        }
    }

    private void emitCheckpointOrAbortBeforeTouch(SafeUploadOptions opts,
                                                  PublishPlanCheckpoint checkpoint,
                                                  String tempToCleanOnFailure,
                                                  boolean targetExisted) {
        if (opts == null || opts.onPublishCheckpoint() == null) {
            return;
        }
        try {
            opts.onPublishCheckpoint().accept(checkpoint);
        } catch (Exception e) {
            if (tempToCleanOnFailure != null) {
                cleanupRemoteTempSilently(tempToCleanOnFailure);
            }
            String msg = targetExisted
                    ? "无法记录可恢复发布状态，原文件未修改：" + e.getMessage()
                    : "无法记录发布状态，已中止发布：" + e.getMessage();
            throw new SftpException(SftpException.ErrorKind.LOCAL_FILE_ERROR, msg,
                    LogSanitizer.sanitize(e.getMessage()), e);
        }
    }

    private void emitCheckpointBestEffort(SafeUploadOptions opts, PublishPlanCheckpoint checkpoint) {
        if (opts == null || opts.onPublishCheckpoint() == null) {
            return;
        }
        try {
            opts.onPublishCheckpoint().accept(checkpoint);
        } catch (Exception e) {
            log.warn("Failed to persist post-publish checkpoint {}: {}", checkpoint.phase(), e.getMessage());
        }
    }

    private SafeUploadResult publishVerifiedRemoteTemp(String tempRemotePath,
                                                       String remoteFullPath,
                                                       long verifiedBytes,
                                                       boolean targetExisted,
                                                       long originalTargetSize,
                                                       SafeUploadOptions opts,
                                                       ChecksumCheckOutcome checksum,
                                                       boolean resumedFromTemp) {
        // Case 1: New target (did not exist before upload)
        if (!targetExisted) {
            emitCheckpointOrAbortBeforeTouch(opts,
                    new PublishPlanCheckpoint(PublishPhase.TARGET_REPLACING, false, remoteFullPath,
                            tempRemotePath, null, false, null),
                    tempRemotePath, false);
            try {
                // Re-check in case another process created the file during upload
                if (statIfExists(remoteFullPath) != null) {
                    cleanupRemoteTempSilently(tempRemotePath);
                    throw new SftpException(SftpException.ErrorKind.CONFLICT,
                            "发布冲突：上传期间远程已出现同名文件，已保留原有文件并清理临时文件：" + remoteFullPath,
                            "Concurrent target creation detected");
                }
                sftpClient.rename(tempRemotePath, remoteFullPath);
                emitCheckpointBestEffort(opts,
                        new PublishPlanCheckpoint(PublishPhase.COMPLETED, false, remoteFullPath,
                                null, null, false, null));
                return new SafeUploadResult(
                        remoteFullPath, tempRemotePath, null, verifiedBytes,
                        checksum.verificationStatus(), checksum.verificationMethod(),
                        checksum.localSha256(), checksum.remoteSha256(),
                        OriginalFileSafety.NOT_APPLICABLE,
                        true, false, resumedFromTemp);
            } catch (SftpException e) {
                throw e;
            } catch (Exception e) {
                cleanupRemoteTempSilently(tempRemotePath);
                throw new SftpException(SftpException.ErrorKind.TRANSFER_INTERRUPTED,
                        "发布新文件失败（" + remoteFullPath + "），已清理临时文件。",
                        LogSanitizer.sanitize(e.getMessage()), e);
            }
        }

        // Case 2: Overwrite existing target WITHOUT retaining backup -> MUST use true atomic overwrite, else refuse
        boolean shouldKeepBackup = opts.retainBackupOnOverwrite() && opts.backupRetentionDays() > 0;
        if (!shouldKeepBackup) {
            if (!supportsAtomicOverwrite()) {
                cleanupRemoteTempSilently(tempRemotePath);
                throw new SftpException(SftpException.ErrorKind.REMOTE_PATH_ERROR,
                        "当前服务器不支持原子覆盖替换，为防止原文件受损，已拒绝不保留备份的覆盖发布（原文件保持完整）。请保留旧文件备份后重试：" + remoteFullPath,
                        "Non-backup overwrite refused because server lacks atomic overwrite");
            }
            emitCheckpointOrAbortBeforeTouch(opts,
                    new PublishPlanCheckpoint(PublishPhase.TARGET_REPLACING, true, remoteFullPath,
                            tempRemotePath, null, false, null),
                    tempRemotePath, true);
            try {
                performAtomicOverwrite(tempRemotePath, remoteFullPath);
                emitCheckpointBestEffort(opts,
                        new PublishPlanCheckpoint(PublishPhase.COMPLETED, true, remoteFullPath,
                                null, null, false, null));
                return new SafeUploadResult(
                        remoteFullPath, tempRemotePath, null, verifiedBytes,
                        checksum.verificationStatus(), checksum.verificationMethod(),
                        checksum.localSha256(), checksum.remoteSha256(),
                        OriginalFileSafety.REPLACED_ATOMICALLY,
                        true, true, resumedFromTemp);
            } catch (Exception e) {
                cleanupRemoteTempSilently(tempRemotePath);
                emitCheckpointBestEffort(opts,
                        new PublishPlanCheckpoint(PublishPhase.NONE, true, remoteFullPath,
                                null, null, false, "原子覆盖失败，原文件未修改"));
                throw new SftpException(SftpException.ErrorKind.TRANSFER_INTERRUPTED,
                        "原子覆盖发布失败，原文件保持完整：" + remoteFullPath,
                        LogSanitizer.sanitize(e.getMessage()), e);
            }
        }

        // Precompute deterministic backup path and persist durable publish plan BEFORE touching original target!
        String backupPath = RemoteTempBackupNaming.newRemoteBackupPath(remoteFullPath, Instant.now());
        emitCheckpointOrAbortBeforeTouch(opts,
                new PublishPlanCheckpoint(PublishPhase.BACKUP_CREATING, true, remoteFullPath,
                        tempRemotePath, backupPath, false, null),
                tempRemotePath, true);

        // Case 3: Zero-gap backup + atomic overwrite when server supports BOTH copy-data and atomic overwrite
        if (supportsCopyData() && supportsAtomicOverwrite()) {
            boolean backupCopied = tryServerSideCopyBackup(remoteFullPath, backupPath);
            if (backupCopied) {
                try {
                    emitCheckpointOrAbortBeforeTouch(opts,
                            new PublishPlanCheckpoint(PublishPhase.BACKUP_READY, true, remoteFullPath,
                                    tempRemotePath, backupPath, false, null),
                            null, true);
                    emitCheckpointOrAbortBeforeTouch(opts,
                            new PublishPlanCheckpoint(PublishPhase.TARGET_REPLACING, true, remoteFullPath,
                                    tempRemotePath, backupPath, false, null),
                            null, true);
                } catch (SftpException dbErr) {
                    cleanupRemoteTempSilently(tempRemotePath);
                    cleanupRemoteTempSilently(backupPath);
                    throw dbErr;
                }
                try {
                    performAtomicOverwrite(tempRemotePath, remoteFullPath);
                    emitCheckpointBestEffort(opts,
                            new PublishPlanCheckpoint(PublishPhase.COMPLETED, true, remoteFullPath,
                                    null, backupPath, false, null));
                    return new SafeUploadResult(
                            remoteFullPath, tempRemotePath, backupPath, verifiedBytes,
                            checksum.verificationStatus(), checksum.verificationMethod(),
                            checksum.localSha256(), checksum.remoteSha256(),
                            OriginalFileSafety.BACKUP_RETAINED,
                            true, true, resumedFromTemp);
                } catch (Exception e) {
                    cleanupRemoteTempSilently(tempRemotePath);
                    cleanupRemoteTempSilently(backupPath);
                    emitCheckpointBestEffort(opts,
                            new PublishPlanCheckpoint(PublishPhase.NONE, true, remoteFullPath,
                                    null, null, false, "原子替换失败，原文件保持完整"));
                    throw new SftpException(SftpException.ErrorKind.TRANSFER_INTERRUPTED,
                            "原子替换发布失败，原文件保持完整：" + remoteFullPath,
                            LogSanitizer.sanitize(e.getMessage()), e);
                }
            }
        }

        // Case 4: Universal recoverable two-phase switch with durable publish plan & automatic rollback
        try {
            sftpClient.rename(remoteFullPath, backupPath);
        } catch (Exception e) {
            cleanupRemoteTempSilently(tempRemotePath);
            emitCheckpointBestEffort(opts,
                    new PublishPlanCheckpoint(PublishPhase.NONE, true, remoteFullPath,
                            null, null, false, "创建旧文件备份失败，原文件未修改"));
            throw new SftpException(SftpException.ErrorKind.TRANSFER_INTERRUPTED,
                    "创建旧文件备份失败，已中止替换，原文件保持完整：" + remoteFullPath,
                    LogSanitizer.sanitize(e.getMessage()), e);
        }

        // Verify backup exists and matches original target size BEFORE proceeding
        try {
            SftpClient.Attributes bakAttrs = sftpClient.lstat(backupPath);
            if (bakAttrs == null || !bakAttrs.isRegularFile()
                    || (originalTargetSize >= 0 && bakAttrs.getSize() != originalTargetSize)) {
                throw new IOException("备份文件大小与原文件不一致");
            }
        } catch (Exception verifyBakErr) {
            boolean restored = tryRollbackBackup(backupPath, remoteFullPath);
            if (restored) {
                cleanupRemoteTempSilently(tempRemotePath);
                emitCheckpointBestEffort(opts,
                        new PublishPlanCheckpoint(PublishPhase.NONE, true, remoteFullPath,
                                null, null, false, "备份校验失败，已自动恢复原文件"));
                throw new SftpException(SftpException.ErrorKind.TRANSFER_INTERRUPTED,
                        "旧文件备份校验异常，已自动从备份恢复原文件：" + remoteFullPath,
                        LogSanitizer.sanitize(verifyBakErr.getMessage()), verifyBakErr);
            } else {
                emitCheckpointBestEffort(opts,
                        new PublishPlanCheckpoint(PublishPhase.NEED_RECOVERY, true, remoteFullPath,
                                tempRemotePath, backupPath, true,
                                "备份校验后自动回滚受阻，请重连服务器核查恢复"));
                throw new SftpException(SftpException.ErrorKind.TRANSFER_INTERRUPTED,
                        "发布未完成且自动恢复受阻，旧文件备份位于：" + backupPath,
                        LogSanitizer.sanitize(verifyBakErr.getMessage()), verifyBakErr);
            }
        }

        // Persist BACKUP_READY and TARGET_REPLACING; if persistence fails here, immediately rollback original file
        try {
            if (opts != null && opts.onPublishCheckpoint() != null) {
                opts.onPublishCheckpoint().accept(
                        new PublishPlanCheckpoint(PublishPhase.BACKUP_READY, true, remoteFullPath,
                                tempRemotePath, backupPath, false, null));
                opts.onPublishCheckpoint().accept(
                        new PublishPlanCheckpoint(PublishPhase.TARGET_REPLACING, true, remoteFullPath,
                                tempRemotePath, backupPath, false, null));
            }
        } catch (Exception persistErr) {
            boolean restored = tryRollbackBackup(backupPath, remoteFullPath);
            if (restored) {
                cleanupRemoteTempSilently(tempRemotePath);
                throw new SftpException(SftpException.ErrorKind.LOCAL_FILE_ERROR,
                        "更新发布状态失败，已自动从备份恢复原文件：" + persistErr.getMessage(),
                        LogSanitizer.sanitize(persistErr.getMessage()), persistErr);
            } else {
                throw new SftpException(SftpException.ErrorKind.LOCAL_FILE_ERROR,
                        "更新发布状态失败且自动恢复受阻，原文件备份位于：" + backupPath,
                        LogSanitizer.sanitize(persistErr.getMessage()), persistErr);
            }
        }

        // Second rename: promote verified temp file into final target
        try {
            sftpClient.rename(tempRemotePath, remoteFullPath);
        } catch (Exception publishErr) {
            boolean restored = tryRollbackBackup(backupPath, remoteFullPath);
            if (restored) {
                cleanupRemoteTempSilently(tempRemotePath);
                emitCheckpointBestEffort(opts,
                        new PublishPlanCheckpoint(PublishPhase.NONE, true, remoteFullPath,
                                null, null, false, "发布失败，已恢复原文件"));
                throw new SftpException(SftpException.ErrorKind.TRANSFER_INTERRUPTED,
                        "发布新文件失败，已自动从备份恢复原文件，原文件保持完整：" + remoteFullPath,
                        LogSanitizer.sanitize(publishErr.getMessage()), publishErr);
            } else {
                // Keep BOTH backupPath and tempRemotePath intact for post-reconnect recovery!
                emitCheckpointBestEffort(opts,
                        new PublishPlanCheckpoint(PublishPhase.NEED_RECOVERY, true, remoteFullPath,
                                tempRemotePath, backupPath, true,
                                "发布未完成，旧文件备份仍在，请先恢复"));
                throw new SftpException(SftpException.ErrorKind.TRANSFER_INTERRUPTED,
                        "发布未完成，旧文件备份仍在，自动恢复受阻。请重连后恢复：" + backupPath,
                        LogSanitizer.sanitize(publishErr.getMessage()), publishErr);
            }
        }

        emitCheckpointBestEffort(opts,
                new PublishPlanCheckpoint(PublishPhase.COMPLETED, true, remoteFullPath,
                        null, backupPath, false, null));
        return new SafeUploadResult(
                remoteFullPath, tempRemotePath, backupPath, verifiedBytes,
                checksum.verificationStatus(), checksum.verificationMethod(),
                checksum.localSha256(), checksum.remoteSha256(),
                OriginalFileSafety.BACKUP_RETAINED,
                true, false, resumedFromTemp);
    }

    private boolean tryRollbackBackup(String backupPath, String remoteFullPath) {
        try {
            if (sftpClient != null && sftpClient.isOpen()) {
                sftpClient.rename(backupPath, remoteFullPath);
                return true;
            }
        } catch (Exception rollbackErr) {
            log.error("CRITICAL: Failed to rollback {} from backup {}: {}",
                    remoteFullPath, backupPath, rollbackErr.getMessage());
        }
        return false;
    }

    private boolean supportsAtomicOverwrite() {
        if (!allowServerExtensions || sftpClient == null) {
            return false;
        }
        try {
            OpenSSHPosixRenameExtension posixExt = sftpClient.getExtension(OpenSSHPosixRenameExtension.class);
            if (posixExt != null && posixExt.isSupported()) {
                return true;
            }
        } catch (Exception ignored) {}
        return sftpClient.getVersion() >= 5;
    }

    private void performAtomicOverwrite(String src, String dst) throws IOException {
        OpenSSHPosixRenameExtension posixExt = sftpClient.getExtension(OpenSSHPosixRenameExtension.class);
        if (posixExt != null && posixExt.isSupported()) {
            posixExt.posixRename(src, dst);
            return;
        }
        sftpClient.rename(src, dst, SftpClient.CopyMode.Atomic, SftpClient.CopyMode.Overwrite);
    }

    private boolean supportsCopyData() {
        if (!allowServerExtensions || sftpClient == null) {
            return false;
        }
        try {
            CopyDataExtension copyExt = sftpClient.getExtension(CopyDataExtension.class);
            return copyExt != null && copyExt.isSupported();
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean tryServerSideCopyBackup(String sourcePath, String backupPath) {
        try {
            CopyDataExtension copyExt = sftpClient.getExtension(CopyDataExtension.class);
            if (copyExt == null || !copyExt.isSupported()) {
                return false;
            }
            SftpClient.Attributes srcAttrs = sftpClient.stat(sourcePath);
            long srcSize = srcAttrs == null ? 0L : srcAttrs.getSize();
            try (SftpClient.CloseableHandle readHandle = sftpClient.open(sourcePath, EnumSet.of(SftpClient.OpenMode.Read));
                 SftpClient.CloseableHandle writeHandle = sftpClient.open(backupPath,
                         EnumSet.of(SftpClient.OpenMode.Write, SftpClient.OpenMode.Create, SftpClient.OpenMode.Exclusive))) {
                if (srcSize > 0) {
                    copyExt.copyData(readHandle, 0L, srcSize, writeHandle, 0L);
                }
            }
            SftpClient.Attributes bakAttrs = sftpClient.lstat(backupPath);
            if (bakAttrs != null && bakAttrs.isRegularFile() && bakAttrs.getSize() == srcSize) {
                return true;
            }
            cleanupRemoteTempSilently(backupPath);
            return false;
        } catch (Exception e) {
            cleanupRemoteTempSilently(backupPath);
            log.debug("Server-side copy-data backup unavailable for {}: {}", sourcePath, e.getMessage());
            return false;
        }
    }

    private SftpClient.Attributes statIfExists(String remotePath) {
        try {
            return sftpClient.stat(remotePath);
        } catch (org.apache.sshd.sftp.common.SftpException e) {
            if (e.getStatus() == SftpConstants.SSH_FX_NO_SUCH_FILE) {
                return null;
            }
            throw translateSftpStatus(e, remotePath);
        } catch (IOException e) {
            throw new SftpException(SftpException.ErrorKind.REMOTE_PATH_ERROR,
                    "检查远程路径失败：" + remotePath, LogSanitizer.sanitize(e.getMessage()), e);
        }
    }

    private void cleanupRemoteTempSilently(String remotePath) {
        if (remotePath == null || remotePath.isBlank()) return;
        if (!RemoteTempBackupNaming.isManagedTempOrBackup(remotePath)) {
            log.warn("Refused to auto-clean non-managed remote path: {}", remotePath);
            return;
        }
        try {
            if (sftpClient != null && sftpClient.isOpen()) {
                sftpClient.remove(remotePath);
            }
        } catch (Exception ignored) {
            // Best-effort cleanup; leftover temp files can still be discovered and cleaned on refresh
        }
    }

    @Override
    public SafeDownloadResult downloadFileSafely(String remoteFullPath,
                                                 Path localFile,
                                                 SafeDownloadOptions options,
                                                 AtomicBoolean cancelFlag,
                                                 LongConsumer bytesTransferredCallback) {
        SafeDownloadOptions effectiveOpts = options == null
                ? SafeDownloadOptions.defaults(true, false)
                : options;
        activeTransferOps.incrementAndGet();
        try {
            synchronized (sftpLock) {
            ensureConnected();
            if (localFile == null) {
                throw new SftpException(SftpException.ErrorKind.LOCAL_FILE_ERROR,
                        "未指定本地保存路径。", "Null localFile");
            }

            Path normalizedTarget = localFile.toAbsolutePath().normalize();
            boolean targetExisted = localFileOps.exists(normalizedTarget);
            if (targetExisted && !effectiveOpts.overwriteExisting()) {
                throw new SftpException(SftpException.ErrorKind.CONFLICT,
                        "本地文件已存在且未授权覆盖，原本地文件保持完整：" + normalizedTarget,
                        "Local target exists and overwriteExisting=false");
            }

            long expectedRemoteSize;
            try {
                SftpClient.Attributes attrs = sftpClient.stat(remoteFullPath);
                if (attrs != null && attrs.isDirectory()) {
                    throw new SftpException(SftpException.ErrorKind.REMOTE_PATH_ERROR,
                            "不支持直接下载文件夹，请选择单个文件：" + remoteFullPath, "Target is directory");
                }
                expectedRemoteSize = attrs == null ? -1L : attrs.getSize();
            } catch (SftpException e) {
                throw e;
            } catch (org.apache.sshd.sftp.common.SftpException e) {
                throw translateSftpStatus(e, remoteFullPath);
            } catch (IOException e) {
                throw new SftpException(SftpException.ErrorKind.REMOTE_PATH_ERROR,
                        "读取远程文件属性失败：" + remoteFullPath, LogSanitizer.sanitize(e.getMessage()), e);
            }

            Path tempLocal = RemoteTempBackupNaming.newLocalDownloadTempPath(normalizedTarget);
            byte[] buffer = new byte[STREAM_BUFFER_SIZE];
            long transferred = 0L;
            boolean cancelled = false;
            boolean tempCreated = false;

            // Phase 1: Download into same-directory hidden temp file (NEVER truncate localTarget)
            try {
                localFileOps.createDirectories(normalizedTarget.getParent());
                try (InputStream in = sftpClient.read(remoteFullPath);
                     OutputStream out = localFileOps.openNewTempFile(tempLocal)) {
                    tempCreated = true;
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        if ((cancelFlag != null && cancelFlag.get()) || Thread.currentThread().isInterrupted()) {
                            cancelled = true;
                            break;
                        }
                        out.write(buffer, 0, read);
                        transferred += read;
                        if (bytesTransferredCallback != null) {
                            bytesTransferredCallback.accept(transferred);
                        }
                    }
                    if (!cancelled) {
                        out.flush();
                    }
                }
            } catch (SftpException e) {
                if (tempCreated) deleteLocalSilently(tempLocal);
                throw e;
            } catch (org.apache.sshd.sftp.common.SftpException e) {
                if (tempCreated) deleteLocalSilently(tempLocal);
                String safetyNote = targetExisted ? "（原本地文件保持完整）" : "";
                SftpException translated = translateSftpStatus(e, remoteFullPath);
                throw new SftpException(translated.getKind(), translated.getUserMessage() + safetyNote,
                        translated.getTechnicalDetail(), e);
            } catch (IOException e) {
                boolean wasCancelled = (cancelFlag != null && cancelFlag.get()) || Thread.currentThread().isInterrupted();
                if (wasCancelled) {
                    cancelled = true;
                } else {
                    if (tempCreated) deleteLocalSilently(tempLocal);
                    String safetyNote = targetExisted ? "，原本地文件保持完整" : "";
                    String msg = e.getMessage() == null ? "" : e.getMessage();
                    boolean diskFull = msg.toLowerCase().contains("space") || msg.contains("空间");
                    throw new SftpException(SftpException.ErrorKind.TRANSFER_INTERRUPTED,
                            (diskFull ? "本地磁盘空间不足，下载已中止" : "文件下载中断（" + remoteFullPath + "）：连接已断开或本地写入失败") + safetyNote,
                            LogSanitizer.sanitize(msg), e);
                }
            }

            if (cancelled) {
                if (tempCreated) deleteLocalSilently(tempLocal);
                throw new CancellationException(targetExisted
                        ? "下载已取消：已清理临时文件，原本地文件保持完整"
                        : "下载已取消：已清理临时文件");
            }

            // Phase 2: Verify closed local temp file matches remote size
            if (effectiveOpts.onVerifying() != null) {
                effectiveOpts.onVerifying().run();
            }
            long actualLocalSize;
            try {
                if (!localFileOps.exists(tempLocal) || !localFileOps.isRegularFile(tempLocal)) {
                    deleteLocalSilently(tempLocal);
                    throw new SftpException(SftpException.ErrorKind.VERIFICATION_FAILED,
                            "下载校验失败：本地临时文件缺失" + (targetExisted ? "，原本地文件保持完整" : ""),
                            "Missing local temp " + tempLocal);
                }
                actualLocalSize = localFileOps.size(tempLocal);
                if (expectedRemoteSize >= 0 && actualLocalSize != expectedRemoteSize) {
                    deleteLocalSilently(tempLocal);
                    throw new SftpException(SftpException.ErrorKind.VERIFICATION_FAILED,
                            "下载大小校验失败（远程 " + expectedRemoteSize + " 字节，本地临时文件 " + actualLocalSize + " 字节），已中止替换"
                                    + (targetExisted ? "，原本地文件保持完整" : ""),
                            "Download size mismatch: remote=" + expectedRemoteSize + ", local=" + actualLocalSize);
                }
            } catch (SftpException e) {
                throw e;
            } catch (IOException e) {
                deleteLocalSilently(tempLocal);
                throw new SftpException(SftpException.ErrorKind.VERIFICATION_FAILED,
                        "下载校验失败：无法检查本地临时文件" + (targetExisted ? "，原本地文件保持完整" : ""),
                        LogSanitizer.sanitize(e.getMessage()), e);
            }

            // Phase 3: Replace local target safely (atomic move preferred; backup + rollback fallback)
            if (effectiveOpts.onReplacing() != null) {
                effectiveOpts.onReplacing().run();
            }
            return publishVerifiedLocalTemp(tempLocal, normalizedTarget, actualLocalSize, targetExisted, effectiveOpts);
            }
        } finally {
            activeTransferOps.decrementAndGet();
        }
    }

    private SafeDownloadResult publishVerifiedLocalTemp(Path tempLocal,
                                                        Path localTarget,
                                                        long verifiedBytes,
                                                        boolean targetExisted,
                                                        SafeDownloadOptions opts) {
        if (!targetExisted) {
            try {
                localFileOps.atomicReplace(tempLocal, localTarget);
                return new SafeDownloadResult(localTarget, tempLocal, null, verifiedBytes,
                        true, OriginalFileSafety.NOT_APPLICABLE);
            } catch (AtomicMoveNotSupportedException e) {
                try {
                    localFileOps.moveReplace(tempLocal, localTarget);
                    return new SafeDownloadResult(localTarget, tempLocal, null, verifiedBytes,
                            false, OriginalFileSafety.NOT_APPLICABLE);
                } catch (IOException ioe) {
                    deleteLocalSilently(tempLocal);
                    throw new SftpException(SftpException.ErrorKind.LOCAL_FILE_ERROR,
                            "保存下载文件失败：" + localTarget, LogSanitizer.sanitize(ioe.getMessage()), ioe);
                }
            } catch (IOException e) {
                deleteLocalSilently(tempLocal);
                throw new SftpException(SftpException.ErrorKind.LOCAL_FILE_ERROR,
                        "保存下载文件失败：" + localTarget, LogSanitizer.sanitize(e.getMessage()), e);
            }
        }

        // Overwrite existing local file
        if (!opts.retainLocalBackup()) {
            try {
                localFileOps.atomicReplace(tempLocal, localTarget);
                return new SafeDownloadResult(localTarget, tempLocal, null, verifiedBytes,
                        true, OriginalFileSafety.REPLACED_ATOMICALLY);
            } catch (AtomicMoveNotSupportedException e) {
                // Fall through to backup + rollback strategy
                log.debug("Atomic local move not supported for {}, falling back to local backup+rollback", localTarget);
            } catch (IOException e) {
                deleteLocalSilently(tempLocal);
                throw new SftpException(SftpException.ErrorKind.LOCAL_FILE_ERROR,
                        "替换本地文件失败，原本地文件保持完整：" + localTarget,
                        LogSanitizer.sanitize(e.getMessage()), e);
            }
        }

        Path localBackup = RemoteTempBackupNaming.newLocalBackupPath(localTarget, Instant.now());
        try {
            localFileOps.moveReplace(localTarget, localBackup);
        } catch (IOException e) {
            deleteLocalSilently(tempLocal);
            throw new SftpException(SftpException.ErrorKind.LOCAL_FILE_ERROR,
                    "创建本地旧文件备份失败，已中止替换，原本地文件保持完整：" + localTarget,
                    LogSanitizer.sanitize(e.getMessage()), e);
        }

        try {
            localFileOps.moveReplace(tempLocal, localTarget);
        } catch (IOException replaceErr) {
            boolean restored = false;
            try {
                localFileOps.moveReplace(localBackup, localTarget);
                restored = true;
            } catch (IOException rollbackErr) {
                log.error("Failed to restore local file {} from backup {}: {}",
                        localTarget, localBackup, rollbackErr.getMessage());
            }
            deleteLocalSilently(tempLocal);
            if (restored) {
                throw new SftpException(SftpException.ErrorKind.LOCAL_FILE_ERROR,
                        "替换本地文件失败，已自动从备份恢复原本地文件：" + localTarget,
                        LogSanitizer.sanitize(replaceErr.getMessage()), replaceErr);
            }
            throw new SftpException(SftpException.ErrorKind.LOCAL_FILE_ERROR,
                    "替换本地文件失败且自动恢复受阻，原文件完整备份位于：" + localBackup,
                    LogSanitizer.sanitize(replaceErr.getMessage()), replaceErr);
        }

        if (!opts.retainLocalBackup()) {
            deleteLocalSilently(localBackup);
            return new SafeDownloadResult(localTarget, tempLocal, null, verifiedBytes,
                    false, OriginalFileSafety.REPLACED_ATOMICALLY);
        }
        return new SafeDownloadResult(localTarget, tempLocal, localBackup, verifiedBytes,
                false, OriginalFileSafety.BACKUP_RETAINED);
    }

    private void deleteLocalSilently(Path path) {
        try {
            localFileOps.deleteIfExists(path);
        } catch (Exception ignored) {}
    }

    @Override
    public void deleteManagedTempFile(String remoteTempFullPath) {
        synchronized (sftpLock) {
            ensureConnected();
            if (!RemoteTempBackupNaming.isUploadTempFileName(remoteTempFullPath)) {
                throw new IllegalArgumentException("仅允许通过临时文件清理入口删除应用生成的 .servermanage-upload-*.part 文件：" + remoteTempFullPath);
            }
            try {
                SftpClient.Attributes attrs = sftpClient.lstat(remoteTempFullPath);
                if (attrs != null && attrs.isDirectory()) {
                    throw new SftpException(SftpException.ErrorKind.REMOTE_PATH_ERROR,
                            "拒绝删除目录：" + remoteTempFullPath, "Target is directory");
                }
                sftpClient.remove(remoteTempFullPath);
                log.info("Cleaned up leftover upload temp file: {}", remoteTempFullPath);
            } catch (SftpException e) {
                throw e;
            } catch (org.apache.sshd.sftp.common.SftpException e) {
                throw translateSftpStatus(e, remoteTempFullPath);
            } catch (IOException e) {
                throw new SftpException(SftpException.ErrorKind.REMOTE_PATH_ERROR,
                        "清理临时文件失败：" + remoteTempFullPath, LogSanitizer.sanitize(e.getMessage()), e);
            }
        }
    }

    @Override
    public UploadVerificationMethod probeSha256Capability(boolean allowReadOnlyHashCommand) {
        synchronized (sftpLock) {
            if (!isConnected()) {
                return UploadVerificationMethod.SIZE_ONLY;
            }
            if (allowServerExtensions && sftpClient != null) {
                try {
                    CheckFileNameExtension checkExt = sftpClient.getExtension(CheckFileNameExtension.class);
                    if (checkExt != null && checkExt.isSupported()) {
                        return UploadVerificationMethod.SFTP_CHECK_FILE_EXTENSION;
                    }
                } catch (Exception ignored) {}
            }
            if (allowReadOnlyHashCommand) {
                try {
                    String out = executeReadOnlyCommand(
                            "if command -v sha256sum >/dev/null 2>&1 || command -v shasum >/dev/null 2>&1 || command -v openssl >/dev/null 2>&1; then echo OK; fi",
                            Duration.ofSeconds(5));
                    if (out != null && out.contains("OK")) {
                        return UploadVerificationMethod.READONLY_EXEC_SHA256;
                    }
                } catch (Exception ignored) {}
            }
            return UploadVerificationMethod.SIZE_ONLY;
        }
    }

    @Override
    public void restoreFromManagedBackup(String backupRemotePath, String targetRemotePath, boolean overwriteExistingTarget) {
        synchronized (sftpLock) {
            ensureConnected();
            if (!RemoteTempBackupNaming.isBackupFileName(backupRemotePath)) {
                throw new IllegalArgumentException("仅允许从本应用创建的备份文件恢复：" + backupRemotePath);
            }
            SftpClient.Attributes bakAttrs = statIfExists(backupRemotePath);
            if (bakAttrs == null || !bakAttrs.isRegularFile()) {
                throw new SftpException(SftpException.ErrorKind.REMOTE_PATH_ERROR,
                        "远程备份文件不存在，无法恢复：" + backupRemotePath, "Missing backup");
            }
            SftpClient.Attributes targetAttrs = statIfExists(targetRemotePath);
            try {
                if (targetAttrs == null) {
                    sftpClient.rename(backupRemotePath, targetRemotePath);
                    log.info("Restored {} from managed backup {}", targetRemotePath, backupRemotePath);
                    return;
                }
                if (!overwriteExistingTarget) {
                    throw new SftpException(SftpException.ErrorKind.CONFLICT,
                            "远程正式文件已存在且未授权覆盖恢复：" + targetRemotePath, "Target exists");
                }
                if (supportsAtomicOverwrite()) {
                    performAtomicOverwrite(backupRemotePath, targetRemotePath);
                    log.info("Atomically restored {} from managed backup {}", targetRemotePath, backupRemotePath);
                    return;
                }
                // Safe non-atomic restore when target exists: move existing target to safety backup first
                String displaced = RemoteTempBackupNaming.newRemoteBackupPath(targetRemotePath, Instant.now());
                sftpClient.rename(targetRemotePath, displaced);
                try {
                    sftpClient.rename(backupRemotePath, targetRemotePath);
                    cleanupRemoteTempSilently(displaced);
                } catch (Exception restoreErr) {
                    tryRollbackBackup(displaced, targetRemotePath);
                    throw restoreErr;
                }
            } catch (SftpException e) {
                throw e;
            } catch (Exception e) {
                throw new SftpException(SftpException.ErrorKind.REMOTE_PATH_ERROR,
                        "从备份恢复旧文件失败：" + targetRemotePath, LogSanitizer.sanitize(e.getMessage()), e);
            }
        }
    }

    @Override
    public SafeUploadResult continuePublishFromVerifiedTemp(Path localFile,
                                                            String tempRemotePath,
                                                            String targetRemotePath,
                                                            String backupRemotePath,
                                                            boolean verifySha256,
                                                            boolean allowReadOnlyHashCommand) {
        synchronized (sftpLock) {
            ensureConnected();
            if (!RemoteTempBackupNaming.isUploadTempFileName(tempRemotePath)) {
                throw new IllegalArgumentException("仅允许从本应用创建的临时文件继续发布：" + tempRemotePath);
            }
            long expectedSize;
            try {
                if (localFile == null || !Files.isRegularFile(localFile)) {
                    throw new SftpException(SftpException.ErrorKind.LOCAL_FILE_ERROR,
                            "本地源文件不存在，无法核对临时文件完整性：" + localFile, "Missing local file");
                }
                expectedSize = Files.size(localFile);
            } catch (SftpException e) {
                throw e;
            } catch (IOException e) {
                throw new SftpException(SftpException.ErrorKind.LOCAL_FILE_ERROR,
                        "无法读取本地源文件大小：" + localFile, LogSanitizer.sanitize(e.getMessage()), e);
            }

            if (statIfExists(targetRemotePath) != null) {
                throw new SftpException(SftpException.ErrorKind.CONFLICT,
                        "远程正式路径已存在文件，请先核查后再操作：" + targetRemotePath, "Target already exists");
            }
            verifyRemoteTempFile(tempRemotePath, expectedSize, true);
            SafeUploadOptions verifyOpts = new SafeUploadOptions(
                    true, true, RemoteTempBackupNaming.DEFAULT_BACKUP_RETENTION_DAYS,
                    verifySha256, allowReadOnlyHashCommand, false,
                    null, null, null, null, null);
            ChecksumCheckOutcome checksum = verifyRemoteTempSha256IfRequested(
                    localFile, tempRemotePath, true, verifyOpts, null);
            try {
                sftpClient.rename(tempRemotePath, targetRemotePath);
                return new SafeUploadResult(
                        targetRemotePath, tempRemotePath, backupRemotePath, expectedSize,
                        checksum.verificationStatus(), checksum.verificationMethod(),
                        checksum.localSha256(), checksum.remoteSha256(),
                        OriginalFileSafety.BACKUP_RETAINED,
                        true, false, false);
            } catch (Exception e) {
                throw new SftpException(SftpException.ErrorKind.TRANSFER_INTERRUPTED,
                        "继续发布临时文件失败（旧文件备份仍保留在 " + backupRemotePath + "）：" + targetRemotePath,
                        LogSanitizer.sanitize(e.getMessage()), e);
            }
        }
    }

    @Override
    public List<String> cleanupExpiredBackups(String remoteDir, int retentionDays, Instant now, Set<String> protectedBackupPaths) {
        synchronized (sftpLock) {
            ensureConnected();
            Set<String> protectedSet = protectedBackupPaths == null ? Set.of() : protectedBackupPaths;
            List<RemoteFileEntry> entries = listDirectory(remoteDir);
            List<String> removed = new ArrayList<>();
            Instant refNow = now == null ? Instant.now() : now;
            for (RemoteFileEntry entry : entries) {
                if (entry.directory()) {
                    continue;
                }
                if (protectedSet.contains(entry.fullPath())) {
                    log.info("Skipped expired cleanup for protected recovery backup: {}", entry.fullPath());
                    continue;
                }
                if (RemoteTempBackupNaming.isExpiredBackup(entry.name(), refNow, retentionDays)) {
                    try {
                        sftpClient.remove(entry.fullPath());
                        removed.add(entry.fullPath());
                        log.info("Removed expired backup file: {}", entry.fullPath());
                    } catch (Exception e) {
                        log.warn("Failed to remove expired backup {}: {}", entry.fullPath(), e.getMessage());
                    }
                }
            }
            return removed;
        }
    }

    @Override
    public void deleteFile(String remoteFullPath) {
        synchronized (sftpLock) {
            ensureConnected();
            if (remoteFullPath == null || remoteFullPath.isBlank() || "/".equals(remoteFullPath.trim())) {
                throw new SftpException(SftpException.ErrorKind.REMOTE_PATH_ERROR,
                        "无效的远程文件路径。", "Invalid delete path");
            }
            try {
                SftpClient.Attributes attrs = sftpClient.stat(remoteFullPath);
                if (attrs != null && attrs.isDirectory()) {
                    throw new SftpException(SftpException.ErrorKind.REMOTE_PATH_ERROR,
                            "出于安全考虑，仅支持删除单个文件，不支持删除文件夹：" + remoteFullPath,
                            "Directory deletion blocked by policy");
                }
                sftpClient.remove(remoteFullPath);
                log.info("Deleted remote file: {}", remoteFullPath);
            } catch (SftpException e) {
                throw e;
            } catch (org.apache.sshd.sftp.common.SftpException e) {
                throw translateSftpStatus(e, remoteFullPath);
            } catch (IOException e) {
                throw new SftpException(SftpException.ErrorKind.REMOTE_PATH_ERROR,
                        "删除远程文件失败：" + remoteFullPath, LogSanitizer.sanitize(e.getMessage()), e);
            }
        }
    }

    @Override
    public SshShellSession openShellSession(Consumer<String> onOutput, Consumer<String> onClosed) {
        ClientSession activeSession;
        synchronized (this) {
            ensureConnected();
            activeSession = this.session;
        }

        try {
            ChannelShell channel = activeSession.createShellChannel();
            channel.setPtyType("xterm");
            channel.setPtyColumns(120);
            channel.setPtyLines(36);
            channel.setPtyModes(Map.of(PtyMode.ECHO, 1));
            channel.setRedirectErrorStream(true);
            channel.open().verify(CONNECT_TIMEOUT);

            OutputStream stdin = channel.getInvertedIn();
            InputStream stdout = channel.getInvertedOut();
            AtomicBoolean closedNotified = new AtomicBoolean(false);

            Runnable notifyClosed = () -> {
                if (closedNotified.compareAndSet(false, true) && onClosed != null) {
                    onClosed.accept("终端会话已关闭");
                }
            };

            Thread readerThread = new Thread(() -> {
                byte[] buf = new byte[4096];
                try {
                    int n;
                    while ((n = stdout.read(buf)) != -1) {
                        String raw = new String(buf, 0, n, StandardCharsets.UTF_8);
                        String clean = AnsiStripper.strip(raw);
                        if (!clean.isEmpty() && onOutput != null) {
                            onOutput.accept(clean);
                        }
                    }
                } catch (IOException ignored) {
                    // Expected when channel is closed
                } finally {
                    notifyClosed.run();
                }
            }, "ssh-shell-reader");
            readerThread.setDaemon(true);
            readerThread.start();

            return new SshShellSession() {
                @Override
                public synchronized void sendCommand(String commandLine) {
                    if (!isOpen()) {
                        throw new SftpException(SftpException.ErrorKind.NOT_CONNECTED,
                                "终端会话未打开或已断开，请重新打开终端。", "Shell channel closed");
                    }
                    try {
                        String payload = (commandLine == null ? "" : commandLine) + "\n";
                        stdin.write(payload.getBytes(StandardCharsets.UTF_8));
                        stdin.flush();
                    } catch (IOException e) {
                        close();
                        throw new SftpException(SftpException.ErrorKind.TRANSFER_INTERRUPTED,
                                "发送命令失败，SSH 会话可能已断开。", LogSanitizer.sanitize(e.getMessage()), e);
                    }
                }

                @Override
                public synchronized void sendRaw(byte[] bytes) {
                    if (!isOpen() || bytes == null || bytes.length == 0) return;
                    try {
                        stdin.write(bytes);
                        stdin.flush();
                    } catch (IOException e) {
                        close();
                    }
                }

                @Override
                public void sendInterrupt() {
                    sendRaw(new byte[]{0x03}); // Ctrl+C (ETX)
                }

                @Override
                public boolean isOpen() {
                    return channel.isOpen() && activeSession.isOpen();
                }

                @Override
                public void close() {
                    try { channel.close(); } catch (Exception ignored) {}
                    notifyClosed.run();
                }
            };
        } catch (SftpException e) {
            throw e;
        } catch (Exception e) {
            throw new SftpException(SftpException.ErrorKind.UNKNOWN,
                    "打开交互式 SSH 终端失败：" + e.getMessage(), LogSanitizer.sanitize(e.getMessage()), e);
        }
    }

    @Override
    public String executeReadOnlyCommand(String command, Duration timeout) {
        ClientSession activeSession = this.session;
        if (activeSession == null || !activeSession.isOpen()) {
            throw new SftpException(SftpException.ErrorKind.NOT_CONNECTED,
                    "当前未连接到任何 SSH 服务器，请先建立连接。", "Not connected");
        }
        Duration effectiveTimeout = (timeout == null || timeout.isNegative() || timeout.isZero())
                ? Duration.ofSeconds(5) : timeout;
        BoundedByteArrayOutputStream out = new BoundedByteArrayOutputStream(128 * 1024);
        BoundedByteArrayOutputStream err = new BoundedByteArrayOutputStream(16 * 1024);
        try (ChannelExec channel = activeSession.createExecChannel(command)) {
            channel.setOut(out);
            channel.setErr(err);
            channel.open().verify(effectiveTimeout);
            Set<ClientChannelEvent> events = channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), effectiveTimeout);
            if (events.contains(ClientChannelEvent.TIMEOUT)) {
                throw new SftpException(SftpException.ErrorKind.TRANSFER_INTERRUPTED,
                        "读取服务器状态超时。", "Exec channel timed out after " + effectiveTimeout.toMillis() + "ms");
            }
            return out.toUtf8String();
        } catch (SftpException e) {
            throw e;
        } catch (Exception e) {
            throw new SftpException(SftpException.ErrorKind.UNKNOWN,
                    "读取服务器状态失败：" + e.getMessage(), LogSanitizer.sanitize(e.getMessage()), e);
        }
    }

    private static final class BoundedByteArrayOutputStream extends OutputStream {
        private final ByteArrayOutputStream delegate = new ByteArrayOutputStream(2048);
        private final int maxBytes;

        BoundedByteArrayOutputStream(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        @Override
        public void write(int b) {
            if (delegate.size() < maxBytes) {
                delegate.write(b);
            }
        }

        @Override
        public void write(byte[] b, int off, int len) {
            int remaining = maxBytes - delegate.size();
            if (remaining > 0) {
                delegate.write(b, off, Math.min(len, remaining));
            }
        }

        String toUtf8String() {
            return delegate.toString(StandardCharsets.UTF_8);
        }
    }

    private void ensureConnected() {
        if (!isConnected()) {
            throw new SftpException(SftpException.ErrorKind.NOT_CONNECTED,
                    "当前未连接到任何 SFTP 服务器，请先建立连接。", "Not connected");
        }
    }

    private SftpException translateSftpStatus(org.apache.sshd.sftp.common.SftpException e, String path) {
        return switch (e.getStatus()) {
            case SftpConstants.SSH_FX_PERMISSION_DENIED -> new SftpException(
                    SftpException.ErrorKind.PERMISSION_DENIED,
                    "远程路径无操作权限：" + path, e.getMessage(), e);
            case SftpConstants.SSH_FX_NO_SUCH_FILE -> new SftpException(
                    SftpException.ErrorKind.REMOTE_PATH_ERROR,
                    "远程路径不存在：" + path, e.getMessage(), e);
            default -> new SftpException(
                    SftpException.ErrorKind.REMOTE_PATH_ERROR,
                    "远程 SFTP 操作失败（" + path + "）：" + e.getMessage(), e.getMessage(), e);
        };
    }

    private SftpException translateConnectException(Exception e, ServerProfile profile, String password, String passphrase) {
        String detail = LogSanitizer.sanitize(e.getMessage(), password, passphrase);
        Throwable root = rootCause(e);
        if (root instanceof UnknownHostException) {
            return new SftpException(SftpException.ErrorKind.HOST_UNREACHABLE,
                    "无法解析主机地址：" + profile.getHost(), detail, e);
        }
        if (root instanceof ConnectException) {
            return new SftpException(SftpException.ErrorKind.HOST_UNREACHABLE,
                    "无法连接到 " + profile.getHost() + ":" + profile.getPort() + "，请检查主机地址、端口和网络。", detail, e);
        }
        if (root instanceof SocketTimeoutException || (e.getMessage() != null && e.getMessage().toLowerCase().contains("timeout"))) {
            return new SftpException(SftpException.ErrorKind.HOST_UNREACHABLE,
                    "连接 " + profile.getHost() + ":" + profile.getPort() + " 超时。", detail, e);
        }
        if (e instanceof SshException || (e.getMessage() != null && e.getMessage().toLowerCase().contains("auth"))) {
            return new SftpException(SftpException.ErrorKind.AUTH_FAILED,
                    "SSH 认证失败，请检查用户名、密码或私钥及口令。", detail, e);
        }
        return new SftpException(SftpException.ErrorKind.UNKNOWN,
                "连接服务器失败：" + profile.getHost() + ":" + profile.getPort(), detail, e);
    }

    private Throwable rootCause(Throwable t) {
        Throwable curr = t;
        while (curr.getCause() != null && curr.getCause() != curr) {
            curr = curr.getCause();
        }
        return curr;
    }

    private String formatPermissions(SftpClient.Attributes attrs) {
        if (attrs == null) return "---------";
        int p = attrs.getPermissions();
        char[] c = new char[9];
        c[0] = (p & 0400) != 0 ? 'r' : '-';
        c[1] = (p & 0200) != 0 ? 'w' : '-';
        c[2] = (p & 0100) != 0 ? 'x' : '-';
        c[3] = (p & 0040) != 0 ? 'r' : '-';
        c[4] = (p & 0020) != 0 ? 'w' : '-';
        c[5] = (p & 0010) != 0 ? 'x' : '-';
        c[6] = (p & 0004) != 0 ? 'r' : '-';
        c[7] = (p & 0002) != 0 ? 'w' : '-';
        c[8] = (p & 0001) != 0 ? 'x' : '-';
        return new String(c);
    }

    private void safeClose(SshClient client, ClientSession sess, SftpClient sftp) {
        if (sftp != null) {
            try { sftp.close(); } catch (Exception ignored) {}
        }
        if (sess != null) {
            try { sess.close(); } catch (Exception ignored) {}
        }
        if (client != null) {
            try { client.stop(); } catch (Exception ignored) {}
        }
    }
}
