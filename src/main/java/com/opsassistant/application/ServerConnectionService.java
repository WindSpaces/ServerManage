package com.opsassistant.application;

import com.opsassistant.domain.server.ConnectionState;
import com.opsassistant.domain.server.HostKeyInfo;
import com.opsassistant.domain.server.RemoteFileEntry;
import com.opsassistant.domain.server.ServerProfile;
import com.opsassistant.infrastructure.persistence.ServerProfileRepository;
import com.opsassistant.infrastructure.security.SessionSecretStore;
import com.opsassistant.infrastructure.sftp.HostKeyPromptCallback;
import com.opsassistant.infrastructure.sftp.SftpException;
import com.opsassistant.infrastructure.sftp.SftpGateway;
import com.opsassistant.infrastructure.sftp.SshShellSession;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import java.util.function.Supplier;

public class ServerConnectionService {
    private final ServerProfileRepository repository;
    private final SessionSecretStore secretStore;
    private final Supplier<SftpGateway> gatewayFactory;

    private final Object connectLock = new Object();
    private volatile SftpGateway activeGateway;
    private volatile ServerProfile activeServer;
    private volatile ConnectionState connectionState = ConnectionState.DISCONNECTED;
    private volatile String currentRemoteDir = "/";
    private final List<BiConsumer<ServerProfile, ConnectionState>> listeners = new CopyOnWriteArrayList<>();

    public ServerConnectionService(ServerProfileRepository repository,
                                   SessionSecretStore secretStore,
                                   Supplier<SftpGateway> gatewayFactory) {
        this.repository = repository;
        this.secretStore = secretStore;
        this.gatewayFactory = gatewayFactory;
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

    public String connect(ServerProfile profile,
                          String passwordOverride,
                          String passphraseOverride,
                          HostKeyPromptCallback uiHostKeyCallback) {
        synchronized (connectLock) {
            disconnect();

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
            updateState(effective, ConnectionState.CONNECTING);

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
                updateState(effective, ConnectionState.CONNECTED);
                return initialDir;
            } catch (SftpException e) {
                gateway.disconnect();
                updateState(effective, ConnectionState.ERROR);
                throw e;
            } catch (RuntimeException e) {
                gateway.disconnect();
                updateState(effective, ConnectionState.ERROR);
                throw e;
            }
        }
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
        SftpGateway gw = this.activeGateway;
        this.activeGateway = null;
        this.activeServer = null;
        this.currentRemoteDir = "/";
        if (gw != null) {
            gw.disconnect();
        }
        updateState(null, ConnectionState.DISCONNECTED);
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

    private void updateState(ServerProfile server, ConnectionState state) {
        this.connectionState = state;
        for (BiConsumer<ServerProfile, ConnectionState> listener : listeners) {
            listener.accept(server, state);
        }
    }
}
