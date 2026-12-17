package com.opsassistant.infrastructure.security;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Hardened local encrypted vault for persisting AI API keys and opt-in SSH server passwords/passphrases
 * without ever writing plaintext to SQLite, config files, or logs.
 *
 * Format V2 (OKV2):
 *  - Random 256-bit Master Key sealed by Windows DPAPI (CurrentUser scope) in sibling `vault.key`
 *    with strict owner-only NTFS ACL (falls back cleanly on non-Windows OS).
 *  - Vault payload encrypted via AES-256-GCM with fresh random 128-bit salt, 96-bit IV,
 *    PBKDF2-HMAC-SHA256 subkey derivation, and AAD authentication over header+salt+IV.
 *  - Atomic temp-file write + owner-only ACL enforcement.
 *  - Transparently reads legacy V1 (OKV1) vaults and upgrades them to OKV2 on next write.
 */
public class LocalSecretVault {
    private static final Logger log = LoggerFactory.getLogger(LocalSecretVault.class);
    private static final byte[] MAGIC_V1 = {'O', 'K', 'V', '1'};
    private static final byte[] MAGIC_V2 = {'O', 'K', 'V', '2'};
    private static final byte[] KEY_MAGIC_DPAPI = {'O', 'K', 'D', '1'};
    private static final byte[] KEY_MAGIC_FALLBACK = {'O', 'K', 'F', '1'};

    private static final int MASTER_KEY_LEN = 32;
    private static final int SALT_LEN = 16;
    private static final int IV_LEN = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final int PBKDF2_ITERATIONS = 65_536;
    private static final TypeReference<LinkedHashMap<String, String>> MAP_TYPE = new TypeReference<>() {};

    private final Path vaultFile;
    private final Path masterKeyFile;
    private final ObjectMapper objectMapper;
    private final SecureRandom secureRandom = new SecureRandom();

    private byte[] cachedMasterKey;
    private volatile boolean dpapiBacked = false;

    public LocalSecretVault(Path vaultFile, ObjectMapper objectMapper) {
        this.vaultFile = vaultFile;
        this.masterKeyFile = vaultFile.resolveSibling("vault.key");
        this.objectMapper = objectMapper;
    }

    public boolean isDpapiBacked() {
        return dpapiBacked;
    }

    public synchronized Map<String, String> loadAll() {
        if (!Files.exists(vaultFile)) {
            return Collections.emptyMap();
        }
        try {
            byte[] raw = Files.readAllBytes(vaultFile);
            if (raw.length < 4 + SALT_LEN + IV_LEN + 16) {
                return Collections.emptyMap();
            }
            boolean isV2 = matchesMagic(raw, MAGIC_V2);
            boolean isV1 = !isV2 && matchesMagic(raw, MAGIC_V1);
            if (!isV2 && !isV1) {
                log.warn("Invalid vault header, ignoring {}", vaultFile.getFileName());
                return Collections.emptyMap();
            }

            ByteBuffer buf = ByteBuffer.wrap(raw);
            byte[] headerAad = new byte[4 + SALT_LEN + IV_LEN];
            buf.get(headerAad);

            byte[] salt = Arrays.copyOfRange(headerAad, 4, 4 + SALT_LEN);
            byte[] iv = Arrays.copyOfRange(headerAad, 4 + SALT_LEN, headerAad.length);
            byte[] ciphertext = new byte[buf.remaining()];
            buf.get(ciphertext);

            SecretKey key = isV2 ? deriveKeyV2(salt) : deriveKeyV1(salt);
            if (key == null) {
                log.warn("Unable to unlock master key for local secret vault");
                return Collections.emptyMap();
            }

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
            if (isV2) {
                cipher.updateAAD(headerAad);
            }
            byte[] plain = cipher.doFinal(ciphertext);
            try {
                Map<String, String> map = objectMapper.readValue(plain, MAP_TYPE);
                return map == null ? Collections.emptyMap() : map;
            } finally {
                Arrays.fill(plain, (byte) 0);
            }
        } catch (Exception e) {
            log.warn("Failed to decrypt local secret vault (starting fresh): {}", e.getClass().getSimpleName());
            return Collections.emptyMap();
        }
    }

    public synchronized void saveAll(Map<String, String> secrets) {
        try {
            if (secrets == null || secrets.isEmpty()) {
                Files.deleteIfExists(vaultFile);
                return;
            }
            if (vaultFile.getParent() != null) {
                Files.createDirectories(vaultFile.getParent());
            }

            byte[] plain = objectMapper.writeValueAsBytes(secrets);
            try {
                byte[] salt = new byte[SALT_LEN];
                byte[] iv = new byte[IV_LEN];
                secureRandom.nextBytes(salt);
                secureRandom.nextBytes(iv);

                SecretKey key = deriveKeyV2(salt);
                byte[] headerAad = new byte[4 + SALT_LEN + IV_LEN];
                System.arraycopy(MAGIC_V2, 0, headerAad, 0, 4);
                System.arraycopy(salt, 0, headerAad, 4, SALT_LEN);
                System.arraycopy(iv, 0, headerAad, 4 + SALT_LEN, IV_LEN);

                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
                cipher.updateAAD(headerAad);
                byte[] ciphertext = cipher.doFinal(plain);

                ByteBuffer out = ByteBuffer.allocate(headerAad.length + ciphertext.length);
                out.put(headerAad);
                out.put(ciphertext);

                writeProtectedAtomic(vaultFile, out.array());
            } finally {
                Arrays.fill(plain, (byte) 0);
            }
        } catch (Exception e) {
            throw new IllegalStateException("本地加密保存凭据失败：" + e.getMessage(), e);
        }
    }

    /**
     * Zeroes the cached master key in RAM on normal application exit without deleting disk files.
     */
    public synchronized void clearMemoryKey() {
        if (cachedMasterKey != null) {
            Arrays.fill(cachedMasterKey, (byte) 0);
            cachedMasterKey = null;
        }
    }

    public synchronized void deleteVault() {
        clearMemoryKey();
        dpapiBacked = false;
        try {
            Files.deleteIfExists(vaultFile);
            Files.deleteIfExists(masterKeyFile);
        } catch (IOException e) {
            log.warn("Failed to delete vault files: {}", e.getMessage());
        }
    }

    public Path getVaultFile() {
        return vaultFile;
    }

    public Path getMasterKeyFile() {
        return masterKeyFile;
    }

    private SecretKey deriveKeyV2(byte[] salt) throws Exception {
        byte[] master = getOrCreateMasterKey();
        if (master == null) {
            return null;
        }
        String material = "OpsKnowledgeSftp-v2|"
                + Base64.getEncoder().encodeToString(master) + "|"
                + System.getProperty("user.name", "local") + "|"
                + vaultFile.toAbsolutePath().normalize();
        char[] chars = material.toCharArray();
        try {
            PBEKeySpec spec = new PBEKeySpec(chars, salt, PBKDF2_ITERATIONS, 256);
            SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            byte[] encoded = skf.generateSecret(spec).getEncoded();
            try {
                return new SecretKeySpec(encoded, "AES");
            } finally {
                Arrays.fill(encoded, (byte) 0);
            }
        } finally {
            Arrays.fill(chars, '\0');
        }
    }

    private SecretKey deriveKeyV1(byte[] salt) throws Exception {
        String material = "OpsKnowledgeSftp-v1|"
                + System.getProperty("user.name", "local") + "|"
                + System.getProperty("user.home", "") + "|"
                + vaultFile.toAbsolutePath().normalize();
        char[] chars = material.toCharArray();
        try {
            PBEKeySpec spec = new PBEKeySpec(chars, salt, PBKDF2_ITERATIONS, 256);
            SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            byte[] encoded = skf.generateSecret(spec).getEncoded();
            try {
                return new SecretKeySpec(encoded, "AES");
            } finally {
                Arrays.fill(encoded, (byte) 0);
            }
        } finally {
            Arrays.fill(chars, '\0');
        }
    }

    private byte[] getOrCreateMasterKey() throws IOException {
        if (cachedMasterKey != null) {
            return cachedMasterKey;
        }

        if (Files.isRegularFile(masterKeyFile)) {
            byte[] raw = Files.readAllBytes(masterKeyFile);
            if (raw.length > 4 && matchesMagic(raw, KEY_MAGIC_DPAPI)) {
                byte[] blob = Arrays.copyOfRange(raw, 4, raw.length);
                byte[] unsealed = OsSecuritySupport.dpapiUnprotect(blob);
                if (unsealed != null && unsealed.length == MASTER_KEY_LEN) {
                    cachedMasterKey = unsealed;
                    dpapiBacked = true;
                    return cachedMasterKey;
                }
                log.warn("Windows DPAPI failed to unseal vault.key (possibly copied from another user/machine)");
                return null;
            }
            if (raw.length == 4 + MASTER_KEY_LEN && matchesMagic(raw, KEY_MAGIC_FALLBACK)) {
                cachedMasterKey = Arrays.copyOfRange(raw, 4, raw.length);
                dpapiBacked = false;
                return cachedMasterKey;
            }
        }

        // Generate a fresh 256-bit cryptographically random master key
        byte[] freshKey = new byte[MASTER_KEY_LEN];
        secureRandom.nextBytes(freshKey);

        byte[] dpapiSealed = OsSecuritySupport.dpapiProtect(freshKey);
        if (dpapiSealed != null && dpapiSealed.length > 0) {
            byte[] out = new byte[4 + dpapiSealed.length];
            System.arraycopy(KEY_MAGIC_DPAPI, 0, out, 0, 4);
            System.arraycopy(dpapiSealed, 0, out, 4, dpapiSealed.length);
            writeProtectedAtomic(masterKeyFile, out);
            dpapiBacked = true;
        } else {
            byte[] out = new byte[4 + freshKey.length];
            System.arraycopy(KEY_MAGIC_FALLBACK, 0, out, 0, 4);
            System.arraycopy(freshKey, 0, out, 4, freshKey.length);
            writeProtectedAtomic(masterKeyFile, out);
            dpapiBacked = false;
        }

        cachedMasterKey = freshKey;
        return cachedMasterKey;
    }

    private void writeProtectedAtomic(Path target, byte[] data) throws IOException {
        if (target.getParent() != null) {
            Files.createDirectories(target.getParent());
        }
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.write(tmp, data);
        OsSecuritySupport.restrictToCurrentUser(tmp);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicUnsupported) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
        OsSecuritySupport.restrictToCurrentUser(target);
    }

    private static boolean matchesMagic(byte[] data, byte[] magic) {
        if (data.length < magic.length) return false;
        for (int i = 0; i < magic.length; i++) {
            if (data[i] != magic[i]) return false;
        }
        return true;
    }
}
