package com.opsassistant;

import com.opsassistant.app.AppContext;
import com.opsassistant.domain.ai.AiProviderProfile;
import com.opsassistant.domain.ai.AiProviderType;
import com.opsassistant.domain.knowledge.KnowledgeEntry;
import com.opsassistant.domain.knowledge.KnowledgeStatus;
import com.opsassistant.domain.server.AuthType;
import com.opsassistant.domain.server.ServerProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DatabaseAndRepositoryTest {

    @Test
    void persistsNonSensitiveConfigAndNeverWritesSecretsToDatabase(@TempDir Path tempDir) throws Exception {
        String secretPassword = "ULTRA_SECRET_SSH_PASSWORD_999";
        String secretApiKey = "sk-ULTRA_SECRET_API_KEY_88888888";

        AppContext ctx = new AppContext(tempDir);
        try {
            ServerProfile srv = new ServerProfile();
            srv.setName("prod-01");
            srv.setHost("10.0.0.10");
            srv.setPort(22);
            srv.setUsername("deploy");
            srv.setAuthType(AuthType.PASSWORD);
            ctx.getServerConnectionService().saveProfile(srv);
            ctx.getServerConnectionService().setSessionPassword(srv.getId(), secretPassword);

            AiProviderProfile ai = ctx.getAiProviderService().createPreset(AiProviderType.DEEPSEEK);
            ctx.getAiProviderService().saveProvider(ai, secretApiKey);

            KnowledgeEntry entry = new KnowledgeEntry();
            entry.setTitle("订单服务升级手册");
            entry.setAppName("order-service");
            entry.setServerTags(List.of("prod-01"));
            entry.setApplicableVersion("2.4.0");
            entry.setStatus(KnowledgeStatus.VERIFIED);
            entry.setContentMarkdown("## 升级步骤\n替换 jar 包并重启");
            ctx.getKnowledgeService().saveEntry(entry);

            // Export markdown check
            Path exportDir = tempDir.resolve("export");
            int exported = ctx.getKnowledgeService().exportAllToMarkdown(exportDir);
            assertEquals(1, exported);
            assertEquals(1, Files.list(exportDir).count());

            // Verify raw database file does NOT contain secrets in plaintext
            byte[] dbBytes = Files.readAllBytes(ctx.getDatabaseManager().getDbFile());
            String dbAscii = new String(dbBytes, StandardCharsets.ISO_8859_1);
            assertFalse(dbAscii.contains(secretPassword), "Password must never be written to SQLite");
            assertFalse(dbAscii.contains(secretApiKey), "API Key must never be written to SQLite");

            // Verify encrypted vault file exists and does NOT contain plaintext API key
            Path vaultFile = ctx.getSecretVault().getVaultFile();
            assertTrue(Files.exists(vaultFile), "Encrypted AI key vault should be created on save");
            String vaultRaw = new String(Files.readAllBytes(vaultFile), StandardCharsets.ISO_8859_1);
            assertFalse(vaultRaw.contains(secretApiKey), "Vault must encrypt API key, never store plaintext");
        } finally {
            ctx.shutdown();
        }

        // Re-open AppContext to verify persistence across restarts
        AppContext restarted = new AppContext(tempDir);
        try {
            assertEquals(1, restarted.getServerConnectionService().listProfiles().size());
            assertEquals(1, restarted.getKnowledgeService().listAll().size());
            assertTrue(restarted.getServerConnectionService().getSessionPassword(
                    restarted.getServerConnectionService().listProfiles().get(0).getId()).isEmpty());

            // Verify AI API key is transparently restored from encrypted local vault
            var savedDeepSeek = restarted.getAiProviderService().listProviders().stream()
                    .filter(p -> restarted.getAiProviderService().hasSessionApiKey(p.getId()))
                    .findFirst().orElseThrow();
            assertEquals(secretApiKey, restarted.getAiProviderService().getSessionApiKey(savedDeepSeek.getId()).orElseThrow());

            // Wipe all local data removes encrypted vault too
            restarted.wipeAllLocalData();
            assertFalse(Files.exists(restarted.getSecretVault().getVaultFile()));
            assertFalse(Files.exists(restarted.getSecretVault().getMasterKeyFile()));
        } finally {
            restarted.shutdown();
        }
    }

    @Test
    void optInEncryptedServerPasswordPersistsSecurelyWithoutPlaintextLeak(@TempDir Path tempDir) throws Exception {
        String savedPwd = "Prod_SSH_Secret_!2026#XYZ";
        String savedPassphrase = "Key_Passphrase_@9876";
        String serverId;

        AppContext ctx = new AppContext(tempDir);
        try {
            ServerProfile srv = new ServerProfile();
            srv.setName("prod-secure-01");
            srv.setHost("10.0.0.25");
            srv.setPort(22);
            srv.setUsername("ops");
            srv.setAuthType(AuthType.PASSWORD);
            ctx.getServerConnectionService().saveProfile(srv);
            serverId = srv.getId();

            ctx.getServerConnectionService().saveServerPassword(serverId, savedPwd, true);
            ctx.getServerConnectionService().saveServerPassphrase(serverId, savedPassphrase, true);

            assertTrue(ctx.getServerConnectionService().isPasswordPersisted(serverId));
            assertTrue(ctx.getServerConnectionService().isPassphrasePersisted(serverId));

            // 1. Plaintext must NEVER appear in SQLite DB, vault, or master key file
            String dbRaw = new String(Files.readAllBytes(ctx.getDatabaseManager().getDbFile()), StandardCharsets.ISO_8859_1);
            assertFalse(dbRaw.contains(savedPwd), "SQLite must never contain server password");
            assertFalse(dbRaw.contains(savedPassphrase), "SQLite must never contain passphrase");

            Path vaultFile = ctx.getSecretVault().getVaultFile();
            Path keyFile = ctx.getSecretVault().getMasterKeyFile();
            assertTrue(Files.exists(vaultFile), "Encrypted vault must exist");
            assertTrue(Files.exists(keyFile), "Sealed master key file must exist");

            byte[] vaultBytes = Files.readAllBytes(vaultFile);
            String vaultRaw = new String(vaultBytes, StandardCharsets.ISO_8859_1);
            assertTrue(vaultRaw.startsWith("OKV2"), "Vault must use hardened OKV2 format");
            assertFalse(vaultRaw.contains(savedPwd), "Vault must not store plaintext password");
            assertFalse(vaultRaw.contains(savedPassphrase), "Vault must not store plaintext passphrase");

            String keyRaw = new String(Files.readAllBytes(keyFile), StandardCharsets.ISO_8859_1);
            assertFalse(keyRaw.contains(savedPwd));
            if (com.opsassistant.infrastructure.security.OsSecuritySupport.isWindows()) {
                assertTrue(keyRaw.startsWith("OKD1"), "On Windows, master key should be sealed with DPAPI");
                assertTrue(ctx.getSecretStore().isVaultDpapiBacked());
            }
        } finally {
            ctx.shutdown();
        }

        // 2. Restart AppContext and verify saved credentials transparently restore
        AppContext restarted = new AppContext(tempDir);
        try {
            assertTrue(restarted.getServerConnectionService().isPasswordPersisted(serverId));
            assertTrue(restarted.getServerConnectionService().isPassphrasePersisted(serverId));
            assertEquals(savedPwd, restarted.getServerConnectionService().getSessionPassword(serverId).orElseThrow());
            assertEquals(savedPassphrase, restarted.getServerConnectionService().getSessionPassphrase(serverId).orElseThrow());

            // 3. Opting out removes password from disk immediately
            restarted.getServerConnectionService().saveServerPassword(serverId, "", false);
            assertFalse(restarted.getServerConnectionService().isPasswordPersisted(serverId));
            assertTrue(restarted.getServerConnectionService().getSessionPassword(serverId).isEmpty());
        } finally {
            restarted.shutdown();
        }

        // 4. Restart again and verify opted-out password stays erased while passphrase remains
        AppContext thirdRun = new AppContext(tempDir);
        try {
            assertFalse(thirdRun.getServerConnectionService().isPasswordPersisted(serverId));
            assertTrue(thirdRun.getServerConnectionService().getSessionPassword(serverId).isEmpty());
            assertEquals(savedPassphrase, thirdRun.getServerConnectionService().getSessionPassphrase(serverId).orElseThrow());

            // 5. Deleting profile clears all persisted credentials too
            thirdRun.getServerConnectionService().deleteProfile(serverId);
            assertTrue(thirdRun.getServerConnectionService().getSessionPassphrase(serverId).isEmpty());
        } finally {
            thirdRun.shutdown();
        }
    }
}
