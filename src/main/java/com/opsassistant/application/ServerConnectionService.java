package com.opsassistant.application;

import com.opsassistant.domain.server.ConnectionState;
import com.opsassistant.domain.server.HostKeyInfo;
import com.opsassistant.domain.server.RemoteFileEntry;
import com.opsassistant.domain.server.ServerProfile;
import com.opsassistant.domain.transfer.SafeDownloadOptions;
import com.opsassistant.domain.transfer.SafeDownloadResult;
import com.opsassistant.infrastructure.persistence.AppSettingRepository;
import com.opsassistant.infrastructure.persistence.ServerProfileRepository;
import com.opsassistant.infrastructure.security.SessionSecretStore;
import com.opsassistant.infrastructure.sftp.HostKeyPromptCallback;
import com.opsassistant.infrastructure.sftp.SftpException;
import com.opsassistant.infrastructure.sftp.SftpGateway;
import com.opsassistant.infrastructure.sftp.SshShellSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import java.util.function.Supplier;

public class ServerConnectionService {
    private static final Logger log = LoggerFactory.getLogger(ServerConnectionService.class);
    private static final long DEFAULT_HEALTH_INTERVAL_MS = 8_000L;
    private static final int MAX_AUTO_RECONNECT_ATTEMPTS = 2;
    private static final long AUTO_RECONNECT_DELAY_MS = 1_500L;

    private final ServerProfileRepository repository;
    private final AppSettingRepository settingRepository;
    private final SessionSecretStore secretStore;
    private volatile Supplier<SftpGateway> gatewayFactory;

    private final Object connectLock = new Object();
    private volatile SftpGateway activeGateway;
    private volatile ServerProfile activeServer;
    private volatile ServerProfile lastAttemptedServer;
    private volatile ConnectionState connectionState = ConnectionState.DISCONNECTED;
    private volatile String lastStateDetail = "尚未连接服务器";
    private volatile String currentRemoteDir = "/";
    private volatile boolean manualDisconnectRequested = false;
    private volatile boolean autoReconnectEnabled = false;
    private volatile long healthIntervalMs = DEFAULT_HEALTH_INTERVAL_MS;
    private final AtomicInteger consecutiveHealthFailures = new AtomicInteger(0);
    private final AtomicBoolean reconnecting = new AtomicBoolean(false);
    private final List<BiConsumer<ServerProfile, ConnectionState>> listeners = new CopyOnWriteArrayList<>();

    private final ScheduledExecutorService healthScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "sftp-health-probe");
        t.setDaemon(true);
        return t;
    });
    private volatile ScheduledFuture<?> healthTask;

    public ServerConnectionService(ServerProfileRepository repository,
                                   SessionSecretStore secretStore,
                                   Supplier<SftpGateway> gatewayFactory) {
        this(repository, null, secretStore, gatewayFactory);
    }

    public ServerConnectionService(ServerProfileRepository repository,
                                   AppSettingRepository settingRepository,
                                   SessionSecretStore secretStore,
                                   Supplier<SftpGateway> gatewayFactory) {
        this.repository = repository;
        this.settingRepository = settingRepository;
        this.secretStore = secretStore;
        this.gatewayFactory = gatewayFactory;
        if (settingRepository != null) {
            this.autoReconnectEnabled = settingRepository.get(AppSettingRepository.KEY_AUTO_RECONNECT_ENABLED)
                    .map(Boolean::parseBoolean)
                    .orElse(false);
        }
    }

    public void setGatewayFactory(Supplier<SftpGateway> gatewayFactory) {
        if (gatewayFactory != null) {
            this.gatewayFactory = gatewayFactory;
        }
    }

    public void setHealthCheckIntervalMillis(long intervalMs) {
        this.healthIntervalMs = Math.max(200L, intervalMs);
        if (connectionState.isOperational()) {
            scheduleHealthProbe();
        }
    }

    public boolean isAutoReconnectEnabled() {
        return autoReconnectEnabled;
    }

    public void setAutoReconnectEnabled(boolean enabled) {
        this.autoReconnectEnabled = enabled;
        if (settingRepository != null) {
            settingRepository.set(AppSettingRepository.KEY_AUTO_RECONNECT_ENABLED, String.valueOf(enabled));
        }
    }

    public List<ServerProfile> listProfiles() {
        return repository.findAll();
    }

    public Optional<ServerProfile> findProfile(String id) {
        return repository.findById(id);
    }

    public ServerProfile saveProfile(ServerProfile profile) {
        validateProfile(profile);
        repository.save(profile);
        return profile;
    }

    public void deleteProfile(String id) {
        if (activeServer != null && activeServer.getId().equals(id)) {
            disconnect();
        }
        secretStore.clearServerSecrets(id);
        repository.deleteById(id);
    }

    public void setSessionPassword(String serverId, String password) {
        secretStore.putServerPassword(serverId, password);
    }

    public void saveServerPassword(String serverId, String password, boolean persistToVault) {
        secretStore.saveServerPassword(serverId, password, persistToVault);
    }

    public void setSessionPassphrase(String serverId, String passphrase) {
        secretStore.putServerPassphrase(serverId, passphrase);
    }

    public void saveServerPassphrase(String serverId, String passphrase, boolean persistToVault) {
        secretStore.saveServerPassphrase(serverId, passphrase, persistToVault);
    }

    public Optional<String> getSessionPassword(String serverId) {
        return secretStore.getServerPassword(serverId);
    }

    public Optional<String> getSessionPassphrase(String serverId) {
        return secretStore.getServerPassphrase(serverId);
    }

    public boolean hasSavedPassword(String serverId) {
        return secretStore.hasServerPassword(serverId);
    }

    public boolean isPasswordPersisted(String serverId) {
        return secretStore.isServerPasswordPersisted(serverId);
    }

    public boolean hasSavedPassphrase(String serverId) {
        return secretStore.hasServerPassphrase(serverId);
    }

    public boolean isPassphrasePersisted(String serverId) {
        return secretStore.isServerPassphrasePersisted(serverId);
    }

    public void clearServerPassword(String serverId) {
        secretStore.clearServerPassword(serverId);
    }

    public void clearServerPassphrase(String serverId) {
        secretStore.clearServerPassphrase(serverId);
    }

    public void addStateListener(BiConsumer<ServerProfile, ConnectionState> listener) {
        listeners.add(listener);
    }

    public String getLastStateDetail() {
        return lastStateDetail;
    }

    public String connect(ServerProfile profile,
                          String passwordOverride,
                          String passphraseOverride,
                          HostKeyPromptCallback uiHostKeyCallback) {
        synchronized (connectLock) {
            disconnectInternal(true);
            manualDisconnectRequested = false;
            consecutiveHealthFailures.set(0);

            String password = (passwordOverride != null && !passwordOverride.isEmpty())
                    ? passwordOverride
                    : secretStore.getServerPassword(profile.getId()).orElse(null);
            String passphrase = (passphraseOverride != null && !passphraseOverride.isEmpty())
                    ? passphraseOverride
                    : secretStore.getServerPassphrase(profile.getId()).orElse(null);

            if (passwordOverride != null && !passwordOverride.isEmpty()) {
                secretStore.putServerPassword(profile.getId(), passwordOverride);
            }
            if (passphraseOverride != null && !passphraseOverride.isEmpty()) {
                secretStore.putServerPassphrase(profile.getId(), passphraseOverride);
            }

            // Reload latest saved fingerprint from DB if profile exists
            ServerProfile effective = repository.findById(profile.getId()).orElse(profile);
            this.lastAttemptedServer = effective;
            updateState(effective, ConnectionState.CONNECTING, "正在连接 " + effective.getName() + "...");

            SftpGateway gateway = gatewayFactory.get();
            HostKeyPromptCallback persistingCallback = new HostKeyPromptCallback() {
                @Override
                public boolean confirmUnknownHostKey(HostKeyInfo info) {
                    return uiHostKeyCallback != null && uiHostKeyCallback.confirmUnknownHostKey(info);
                }

                @Override
                public void onHostKeyMismatch(HostKeyInfo info) {
                    if (uiHostKeyCallback != null) {
                        uiHostKeyCallback.onHostKeyMismatch(info);
                    }
                }

                @Override
                public void onHostKeyAccepted(HostKeyInfo info) {
                    effective.setHostKeyAlgorithm(info.algorithm());
                    effective.setHostKeyFingerprint(info.sha256Fingerprint());
                    profile.setHostKeyAlgorithm(info.algorithm());
                    profile.setHostKeyFingerprint(info.sha256Fingerprint());
                    if (repository.findById(effective.getId()).isPresent()) {
                        repository.updateHostKeyFingerprint(effective.getId(), info.algorithm(), info.sha256Fingerprint());
                    }
                    if (uiHostKeyCallback != null) {
                        uiHostKeyCallback.onHostKeyAccepted(info);
                    }
                }
            };

            try {
                gateway.connect(effective, password, passphrase, persistingCallback);
                String initialDir = gateway.resolveInitialDirectory(effective.getDefaultRemoteDir());
                this.activeGateway = gateway;
                this.activeServer = effective;
                this.currentRemoteDir = initialDir;
                consecutiveHealthFailures.set(0);
                updateState(effective, ConnectionState.CONNECTED, "已连接到 " + effective.getName());
                scheduleHealthProbe();
                return initialDir;
            } catch (SftpException e) {
                gateway.disconnect();
                ConnectionState errState = classifyFailureState(e);
                updateState(effective, errState, e.getUserMessage());
                throw e;
            } catch (RuntimeException e) {
                gateway.disconnect();
                updateState(effective, ConnectionState.ERROR, e.getMessage());
                throw e;
            }
        }
    }

    private ConnectionState classifyFailureState(SftpException e) {
        if (e == null || e.getKind() == null) {
            return ConnectionState.ERROR;
        }
        return switch (e.getKind()) {
            case AUTH_FAILED, PRIVATE_KEY_INVALID -> ConnectionState.AUTH_FAILED;
            case HOST_KEY_MISMATCH, HOST_KEY_REJECTED -> ConnectionState.HOST_KEY_MISMATCH;
            default -> ConnectionState.ERROR;
        };
    }

    public void testConnection(ServerProfile profile,
                               String passwordOverride,
                               String passphraseOverride,
                               HostKeyPromptCallback uiHostKeyCallback) {
        validateProfile(profile);
        ServerProfile effective = repository.findById(profile.getId()).orElse(profile);
        String password = (passwordOverride != null && !passwordOverride.isEmpty())
                ? passwordOverride
                : secretStore.getServerPassword(effective.getId()).orElse(null);
        String passphrase = (passphraseOverride != null && !passphraseOverride.isEmpty())
                ? passphraseOverride
                : secretStore.getServerPassphrase(effective.getId()).orElse(null);
        try (SftpGateway testGateway = gatewayFactory.get()) {
            HostKeyPromptCallback persistingCallback = new HostKeyPromptCallback() {
                @Override
                public boolean confirmUnknownHostKey(HostKeyInfo info) {
                    return uiHostKeyCallback != null && uiHostKeyCallback.confirmUnknownHostKey(info);
                }

                @Override
                public void onHostKeyMismatch(HostKeyInfo info) {
                    if (uiHostKeyCallback != null) {
                        uiHostKeyCallback.onHostKeyMismatch(info);
                    }
                }

                @Override
                public void onHostKeyAccepted(HostKeyInfo info) {
                    profile.setHostKeyAlgorithm(info.algorithm());
                    profile.setHostKeyFingerprint(info.sha256Fingerprint());
                    if (repository.findById(effective.getId()).isPresent()) {
                        repository.updateHostKeyFingerprint(effective.getId(), info.algorithm(), info.sha256Fingerprint());
                    }
                    if (uiHostKeyCallback != null) {
                        uiHostKeyCallback.onHostKeyAccepted(info);
                    }
                }
            };
            testGateway.connect(effective, password, passphrase, persistingCallback);
            testGateway.resolveInitialDirectory(effective.getDefaultRemoteDir());
        }
    }

    public void disconnect() {
        manualDisconnectRequested = true;
        disconnectInternal(true);
    }

    private void disconnectInternal(boolean emitDisconnected) {
        cancelHealthProbe();
        consecutiveHealthFailures.set(0);
        SftpGateway gw = this.activeGateway;
        this.activeGateway = null;
        this.activeServer = null;
        this.currentRemoteDir = "/";
        if (gw != null) {
            gw.disconnect();
        }
        if (emitDisconnected) {
            updateState(null, ConnectionState.DISCONNECTED, "已断开服务器连接");
        }
    }

    /**
     * Triggers an immediate asynchronous health check (e.g., after an upload error, so upload failures
     * never assume disconnection without verifying at the connection layer).
     */
    public void checkHealthAsync() {
        if (!healthScheduler.isShutdown()) {
            healthScheduler.execute(this::checkHealthOnce);
        }
    }

    /**
     * Performs one lightweight liveness check on the active SSH/SFTP session and updates ConnectionState
     * automatically if the remote session dropped.
     */
    public boolean checkHealthOnce() {
        SftpGateway gw = this.activeGateway;
        ServerProfile srv = this.activeServer;
        if (gw == null || srv == null) {
            if (connectionState.isOperational()) {
                updateState(null, ConnectionState.DISCONNECTED, "服务器会话已断开");
            }
            return false;
        }

        // Fast check: underlying transport already closed
        if (!gw.isConnected()) {
            handleDetectedDisconnect(srv, "检测到 SSH/SFTP 连接已断开");
            return false;
        }

        boolean healthy = gw.checkHealth();
        if (healthy) {
            consecutiveHealthFailures.set(0);
            if (connectionState == ConnectionState.UNSTABLE) {
                updateState(srv, ConnectionState.CONNECTED, "已恢复稳定连接：" + srv.getName());
            }
            return true;
        }

        int failures = consecutiveHealthFailures.incrementAndGet();
        if (!gw.isConnected() || failures >= 2) {
            handleDetectedDisconnect(srv, "健康检查连续失败，SSH/SFTP 会话已中断");
            return false;
        }

        // First transient failure -> mark UNSTABLE without prematurely destroying active session
        if (connectionState == ConnectionState.CONNECTED) {
            updateState(srv, ConnectionState.UNSTABLE, "连接探测超时，网络可能不稳定");
        }
        return false;
    }

    private void handleDetectedDisconnect(ServerProfile droppedServer, String reason) {
        if (manualDisconnectRequested) {
            return;
        }
        boolean allowAutoReconnect = isAutoReconnectEnabled()
                && droppedServer != null
                && droppedServer.getHostKeyFingerprint() != null
                && !droppedServer.getHostKeyFingerprint().isBlank()
                && reconnecting.compareAndSet(false, true);

        disconnectInternal(false);
        updateState(droppedServer, ConnectionState.DISCONNECTED, reason);

        if (allowAutoReconnect && !healthScheduler.isShutdown()) {
            healthScheduler.schedule(() -> attemptControlledAutoReconnect(droppedServer),
                    AUTO_RECONNECT_DELAY_MS, TimeUnit.MILLISECONDS);
        } else if (allowAutoReconnect) {
            reconnecting.set(false);
        }
    }

    private void attemptControlledAutoReconnect(ServerProfile target) {
        try {
            for (int attempt = 1; attempt <= MAX_AUTO_RECONNECT_ATTEMPTS; attempt++) {
                if (manualDisconnectRequested || isConnected() || healthScheduler.isShutdown()) {
                    return;
                }
                log.info("Auto-reconnect attempt {}/{} for {}", attempt, MAX_AUTO_RECONNECT_ATTEMPTS, target.getName());
                try {
                    // Strictly reject unknown host keys during silent auto-reconnect; never loop on auth/hostkey errors
                    connect(target, null, null, new HostKeyPromptCallback() {
                        @Override public boolean confirmUnknownHostKey(HostKeyInfo info) { return false; }
                        @Override public void onHostKeyMismatch(HostKeyInfo info) {}
                        @Override public void onHostKeyAccepted(HostKeyInfo info) {}
                    });
                    return;
                } catch (SftpException e) {
                    if (e.getKind() == SftpException.ErrorKind.AUTH_FAILED
                            || e.getKind() == SftpException.ErrorKind.PRIVATE_KEY_INVALID
                            || e.getKind() == SftpException.ErrorKind.HOST_KEY_MISMATCH
                            || e.getKind() == SftpException.ErrorKind.HOST_KEY_REJECTED) {
                        log.warn("Stopping auto-reconnect permanently due to {}: {}", e.getKind(), e.getUserMessage());
                        return;
                    }
                    if (attempt < MAX_AUTO_RECONNECT_ATTEMPTS) {
                        try {
                            Thread.sleep(AUTO_RECONNECT_DELAY_MS);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                } catch (Exception e) {
                    if (attempt < MAX_AUTO_RECONNECT_ATTEMPTS) {
                        try {
                            Thread.sleep(AUTO_RECONNECT_DELAY_MS);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                }
            }
        } finally {
            reconnecting.set(false);
        }
    }

    private void scheduleHealthProbe() {
        cancelHealthProbe();
        if (healthScheduler.isShutdown()) return;
        long interval = this.healthIntervalMs;
        healthTask = healthScheduler.scheduleWithFixedDelay(() -> {
            try {
                if (activeGateway != null) {
                    checkHealthOnce();
                }
            } catch (Exception e) {
                log.debug("Health probe tick error: {}", e.getMessage());
            }
        }, interval, interval, TimeUnit.MILLISECONDS);
    }

    private void cancelHealthProbe() {
        ScheduledFuture<?> task = this.healthTask;
        this.healthTask = null;
        if (task != null) {
            task.cancel(false);
        }
    }

    public void shutdown() {
        manualDisconnectRequested = true;
        cancelHealthProbe();
        disconnectInternal(false);
        healthScheduler.shutdownNow();
        try {
            healthScheduler.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Lock-free connection check so JavaFX UI thread never stalls during SFTP transfers.
     */
    public boolean isConnected() {
        SftpGateway gw = this.activeGateway;
        return gw != null && gw.isConnected();
    }

    public ServerProfile getActiveServer() {
        return activeServer;
    }

    public ServerProfile getLastAttemptedServer() {
        return lastAttemptedServer;
    }

    public ConnectionState getConnectionState() {
        return connectionState;
    }

    public String getCurrentRemoteDir() {
        return currentRemoteDir;
    }

    public List<RemoteFileEntry> listDirectory(String path) {
        SftpGateway gw = getActiveGateway();
        List<RemoteFileEntry> entries = gw.listDirectory(path);
        this.currentRemoteDir = path;
        return entries;
    }

    public void createDirectory(String parentDir, String folderName) {
        SftpGateway gw = getActiveGateway();
        if (folderName == null || folderName.isBlank() || folderName.contains("/") || folderName.contains("\\")) {
            throw new IllegalArgumentException("文件夹名称不能为空且不能包含路径分隔符。");
        }
        String target = "/".equals(parentDir) ? "/" + folderName.trim() : parentDir + "/" + folderName.trim();
        gw.createDirectory(target);
    }

    public void downloadFile(String remoteFullPath, Path localTarget,
                             AtomicBoolean cancelFlag, LongConsumer progressCallback) {
        SftpGateway gw = getActiveGateway();
        gw.downloadFile(remoteFullPath, localTarget, cancelFlag, progressCallback);
    }

    public SafeDownloadResult downloadFileSafely(String remoteFullPath, Path localTarget,
                                                 SafeDownloadOptions options,
                                                 AtomicBoolean cancelFlag, LongConsumer progressCallback) {
        SftpGateway gw = getActiveGateway();
        return gw.downloadFileSafely(remoteFullPath, localTarget, options, cancelFlag, progressCallback);
    }

    public void deleteManagedTempFile(String remoteTempFullPath) {
        getActiveGateway().deleteManagedTempFile(remoteTempFullPath);
    }

    public List<String> cleanupExpiredBackups(String remoteDir, int retentionDays, Instant now) {
        return getActiveGateway().cleanupExpiredBackups(remoteDir, retentionDays, now);
    }

    public void deleteRemoteFile(RemoteFileEntry entry) {
        if (entry == null) {
            throw new IllegalArgumentException("请选择要删除的远程文件。");
        }
        if (entry.directory()) {
            throw new SftpException(SftpException.ErrorKind.REMOTE_PATH_ERROR,
                    "出于安全考虑，仅支持删除单个文件，不支持删除文件夹。", "Directory delete blocked");
        }
        getActiveGateway().deleteFile(entry.fullPath());
    }

    public SshShellSession openShellSession(Consumer<String> onOutput, Consumer<String> onClosed) {
        return getActiveGateway().openShellSession(onOutput, onClosed);
    }

    public String executeReadOnlyCommand(String command, Duration timeout) {
        return getActiveGateway().executeReadOnlyCommand(command, timeout);
    }

    public SftpGateway getActiveGateway() {
        SftpGateway gw = this.activeGateway;
        if (gw == null || !gw.isConnected()) {
            throw new SftpException(SftpException.ErrorKind.NOT_CONNECTED,
                    "当前未连接服务器，请先在“服务器”页面建立连接。", "No active SFTP session");
        }
        return gw;
    }

    private void validateProfile(ServerProfile profile) {
        if (profile.getName() == null || profile.getName().isBlank()) {
            throw new IllegalArgumentException("服务器显示名称不能为空。");
        }
        if (profile.getHost() == null || profile.getHost().isBlank()) {
            throw new IllegalArgumentException("主机名或 IP 不能为空。");
        }
        if (profile.getPort() <= 0 || profile.getPort() > 65535) {
            throw new IllegalArgumentException("端口必须在 1 到 65535 之间。");
        }
        if (profile.getUsername() == null || profile.getUsername().isBlank()) {
            throw new IllegalArgumentException("用户名不能为空。");
        }
    }

    private void updateState(ServerProfile server, ConnectionState state, String detail) {
        this.connectionState = state;
        this.lastStateDetail = detail == null ? state.getDisplayName() : detail;
        for (BiConsumer<ServerProfile, ConnectionState> listener : listeners) {
            listener.accept(server, state);
        }
    }
}
