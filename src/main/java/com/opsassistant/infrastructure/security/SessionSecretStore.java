package com.opsassistant.infrastructure.security;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Secret store for SSH credentials (memory-only by default, with opt-in encrypted local vault persistence)
 * and AI API keys (backed by the hardened DPAPI + AES-256-GCM LocalSecretVault).
 * Never writes plaintext secrets to SQLite, plain config files, or logs.
 */
public class SessionSecretStore {
    private static final String PREFIX_SERVER_PASSWORD = "srv:pwd:";
    private static final String PREFIX_SERVER_PASSPHRASE = "srv:pass:";

    private final Map<String, char[]> serverPasswords = new ConcurrentHashMap<>();
    private final Map<String, char[]> serverPassphrases = new ConcurrentHashMap<>();
    private final Map<String, char[]> aiApiKeys = new ConcurrentHashMap<>();

    private final Set<String> persistedServerPasswordIds = ConcurrentHashMap.newKeySet();
    private final Set<String> persistedServerPassphraseIds = ConcurrentHashMap.newKeySet();

    private final LocalSecretVault secretVault;

    public SessionSecretStore() {
        this(null);
    }

    public SessionSecretStore(LocalSecretVault secretVault) {
        this.secretVault = secretVault;
        if (this.secretVault != null) {
            Map<String, String> persisted = this.secretVault.loadAll();
            for (Map.Entry<String, String> entry : persisted.entrySet()) {
                String k = entry.getKey();
                String v = entry.getValue();
                if (k == null || v == null || v.isEmpty()) continue;
                if (k.startsWith(PREFIX_SERVER_PASSWORD)) {
                    String serverId = k.substring(PREFIX_SERVER_PASSWORD.length());
                    putSecret(serverPasswords, serverId, v);
                    persistedServerPasswordIds.add(serverId);
                } else if (k.startsWith(PREFIX_SERVER_PASSPHRASE)) {
                    String serverId = k.substring(PREFIX_SERVER_PASSPHRASE.length());
                    putSecret(serverPassphrases, serverId, v);
                    persistedServerPassphraseIds.add(serverId);
                } else {
                    putSecret(aiApiKeys, k, v);
                }
            }
        }
    }

    public boolean isVaultDpapiBacked() {
        return secretVault != null && secretVault.isDpapiBacked();
    }

    /**
     * Stores server password in session memory only (does not enable vault persistence).
     */
    public void putServerPassword(String serverId, String password) {
        if (serverId == null) return;
        if (persistedServerPasswordIds.contains(serverId)) {
            if (password != null && !password.isEmpty()) {
                putSecret(serverPasswords, serverId, password);
                persistVaultIfEnabled();
            }
        } else {
            putSecret(serverPasswords, serverId, password);
        }
    }

    /**
     * Stores or updates server password with explicit opt-in encrypted local persistence control.
     */
    public void saveServerPassword(String serverId, String password, boolean persistToVault) {
        if (serverId == null) return;
        boolean changedVault = false;
        if (password != null && !password.isEmpty()) {
            putSecret(serverPasswords, serverId, password);
            if (persistToVault) {
                persistedServerPasswordIds.add(serverId);
                changedVault = true;
            } else if (persistedServerPasswordIds.remove(serverId)) {
                changedVault = true;
            }
        } else {
            if (persistToVault) {
                if (hasSecret(serverPasswords, serverId)) {
                    if (persistedServerPasswordIds.add(serverId)) {
                        changedVault = true;
                    }
                }
            } else {
                if (persistedServerPasswordIds.remove(serverId)) {
                    clearSecret(serverPasswords, serverId);
                    changedVault = true;
                }
            }
        }
        if (changedVault) {
            persistVaultIfEnabled();
        }
    }

    public Optional<String> getServerPassword(String serverId) {
        return getSecret(serverPasswords, serverId);
    }

    public boolean hasServerPassword(String serverId) {
        return hasSecret(serverPasswords, serverId);
    }

    public boolean isServerPasswordPersisted(String serverId) {
        return serverId != null && persistedServerPasswordIds.contains(serverId) && hasSecret(serverPasswords, serverId);
    }

    public void clearServerPassword(String serverId) {
        clearSecret(serverPasswords, serverId);
        if (serverId != null && persistedServerPasswordIds.remove(serverId)) {
            persistVaultIfEnabled();
        }
    }

    /**
     * Stores private key passphrase in session memory only (does not enable vault persistence).
     */
    public void putServerPassphrase(String serverId, String passphrase) {
        if (serverId == null) return;
        if (persistedServerPassphraseIds.contains(serverId)) {
            if (passphrase != null && !passphrase.isEmpty()) {
                putSecret(serverPassphrases, serverId, passphrase);
                persistVaultIfEnabled();
            }
        } else {
            putSecret(serverPassphrases, serverId, passphrase);
        }
    }

    /**
     * Stores or updates private key passphrase with explicit opt-in encrypted local persistence control.
     */
    public void saveServerPassphrase(String serverId, String passphrase, boolean persistToVault) {
        if (serverId == null) return;
        boolean changedVault = false;
        if (passphrase != null && !passphrase.isEmpty()) {
            putSecret(serverPassphrases, serverId, passphrase);
            if (persistToVault) {
                persistedServerPassphraseIds.add(serverId);
                changedVault = true;
            } else if (persistedServerPassphraseIds.remove(serverId)) {
                changedVault = true;
            }
        } else {
            if (persistToVault) {
                if (hasSecret(serverPassphrases, serverId)) {
                    if (persistedServerPassphraseIds.add(serverId)) {
                        changedVault = true;
                    }
                }
            } else {
                if (persistedServerPassphraseIds.remove(serverId)) {
                    clearSecret(serverPassphrases, serverId);
                    changedVault = true;
                }
            }
        }
        if (changedVault) {
            persistVaultIfEnabled();
        }
    }

    public Optional<String> getServerPassphrase(String serverId) {
        return getSecret(serverPassphrases, serverId);
    }

    public boolean hasServerPassphrase(String serverId) {
        return hasSecret(serverPassphrases, serverId);
    }

    public boolean isServerPassphrasePersisted(String serverId) {
        return serverId != null && persistedServerPassphraseIds.contains(serverId) && hasSecret(serverPassphrases, serverId);
    }

    public void clearServerPassphrase(String serverId) {
        clearSecret(serverPassphrases, serverId);
        if (serverId != null && persistedServerPassphraseIds.remove(serverId)) {
            persistVaultIfEnabled();
        }
    }

    public void clearServerSecrets(String serverId) {
        clearSecret(serverPasswords, serverId);
        clearSecret(serverPassphrases, serverId);
        boolean removedPwd = serverId != null && persistedServerPasswordIds.remove(serverId);
        boolean removedPass = serverId != null && persistedServerPassphraseIds.remove(serverId);
        if (removedPwd || removedPass) {
            persistVaultIfEnabled();
        }
    }

    public void putAiApiKey(String providerId, String apiKey) {
        putSecret(aiApiKeys, providerId, apiKey);
        persistVaultIfEnabled();
    }

    public Optional<String> getAiApiKey(String providerId) {
        return getSecret(aiApiKeys, providerId);
    }

    public boolean hasAiApiKey(String providerId) {
        return hasSecret(aiApiKeys, providerId);
    }

    public void clearAiApiKey(String providerId) {
        clearSecret(aiApiKeys, providerId);
        persistVaultIfEnabled();
    }

    /**
     * Clears in-memory secrets and master key only (used on normal exit while preserving encrypted vault on disk).
     */
    public void clearAll() {
        clearMap(serverPasswords);
        clearMap(serverPassphrases);
        clearMap(aiApiKeys);
        persistedServerPasswordIds.clear();
        persistedServerPassphraseIds.clear();
        if (secretVault != null) {
            secretVault.clearMemoryKey();
        }
    }

    /**
     * Clears in-memory secrets AND deletes the encrypted local vault & master key (used on "wipe all local data").
     */
    public void clearAndWipeVault() {
        clearAll();
        if (secretVault != null) {
            secretVault.deleteVault();
        }
    }

    private void persistVaultIfEnabled() {
        if (secretVault == null) return;
        Map<String, String> snapshot = new LinkedHashMap<>();
        for (Map.Entry<String, char[]> entry : aiApiKeys.entrySet()) {
            if (entry.getValue() != null && entry.getValue().length > 0) {
                snapshot.put(entry.getKey(), new String(entry.getValue()));
            }
        }
        for (String serverId : persistedServerPasswordIds) {
            char[] val = serverPasswords.get(serverId);
            if (val != null && val.length > 0) {
                snapshot.put(PREFIX_SERVER_PASSWORD + serverId, new String(val));
            }
        }
        for (String serverId : persistedServerPassphraseIds) {
            char[] val = serverPassphrases.get(serverId);
            if (val != null && val.length > 0) {
                snapshot.put(PREFIX_SERVER_PASSPHRASE + serverId, new String(val));
            }
        }
        secretVault.saveAll(snapshot);
    }

    private void putSecret(Map<String, char[]> map, String key, String value) {
        if (key == null) return;
        clearSecret(map, key);
        if (value != null && !value.isEmpty()) {
            map.put(key, value.toCharArray());
        }
    }

    private Optional<String> getSecret(Map<String, char[]> map, String key) {
        if (key == null) return Optional.empty();
        char[] chars = map.get(key);
        if (chars == null || chars.length == 0) {
            return Optional.empty();
        }
        return Optional.of(new String(chars));
    }

    private boolean hasSecret(Map<String, char[]> map, String key) {
        char[] val = key == null ? null : map.get(key);
        return val != null && val.length > 0;
    }

    private void clearSecret(Map<String, char[]> map, String key) {
        if (key == null) return;
        char[] old = map.remove(key);
        if (old != null) {
            Arrays.fill(old, '\0');
        }
    }

    private void clearMap(Map<String, char[]> map) {
        for (char[] val : map.values()) {
            if (val != null) {
                Arrays.fill(val, '\0');
            }
        }
        map.clear();
    }
}
