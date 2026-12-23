package com.opsassistant.application;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opsassistant.domain.knowledge.KnowledgeBackupPreview;
import com.opsassistant.domain.knowledge.KnowledgeChunk;
import com.opsassistant.domain.knowledge.KnowledgeEntry;
import com.opsassistant.domain.knowledge.KnowledgeRevision;
import com.opsassistant.infrastructure.persistence.AppSettingRepository;
import com.opsassistant.infrastructure.persistence.DatabaseManager;
import com.opsassistant.infrastructure.persistence.KnowledgeRepository;
import com.opsassistant.infrastructure.persistence.KnowledgeRevisionRepository;
import com.opsassistant.infrastructure.rag.MarkdownChunker;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Full Knowledge Base ZIP backup & verified restore service (P3-2).
 * Includes: knowledge entries + metadata, full revision history, non-sensitive app settings, format/schema version,
 * and SHA-256 payload integrity checksum.
 * STRICTLY EXCLUDES all credentials (passwords, passphrases, API keys, vault.key, secrets.vault).
 */
public class KnowledgeBackupService {
    public static final String BACKUP_FORMAT_VERSION = "1.0";
    public static final int BACKUP_SCHEMA_VERSION = 4;

    private static final String ENTRY_MANIFEST = "manifest.json";
    private static final String ENTRY_ENTRIES = "entries.json";
    private static final String ENTRY_REVISIONS = "revisions.json";
    private static final String ENTRY_SETTINGS = "settings.json";

    private static final Set<String> NON_SENSITIVE_SETTING_KEYS = Set.of(
            AppSettingRepository.KEY_RAG_TOP_K,
            AppSettingRepository.KEY_BACKUP_RETENTION_DAYS,
            AppSettingRepository.KEY_UPLOAD_VERIFY_SHA256,
            AppSettingRepository.KEY_UPLOAD_ALLOW_READONLY_HASH_CMD,
            AppSettingRepository.KEY_UPLOAD_HISTORY_RETENTION_DAYS,
            AppSettingRepository.KEY_DIR_UPLOAD_EXCLUDES,
            AppSettingRepository.KEY_UI_APPEARANCE_MODE,
            AppSettingRepository.KEY_KB_SPLIT_DIVIDER,
            AppSettingRepository.KEY_AUTO_RECONNECT_ENABLED
    );

    public record BackupManifest(
            String formatVersion,
            int schemaVersion,
            Instant createdAt,
            int entryCount,
            int revisionCount,
            int settingCount,
            boolean excludesCredentials,
            String payloadSha256
    ) {}

    public record RestoreResult(int restoredEntries, int restoredRevisions, int restoredSettings) {}

    private final DatabaseManager dbManager;
    private final KnowledgeRepository knowledgeRepository;
    private final KnowledgeRevisionRepository revisionRepository;
    private final AppSettingRepository appSettingRepository;
    private final MarkdownChunker chunker;
    private final ObjectMapper objectMapper;

    public KnowledgeBackupService(DatabaseManager dbManager,
                                  KnowledgeRepository knowledgeRepository,
                                  KnowledgeRevisionRepository revisionRepository,
                                  AppSettingRepository appSettingRepository,
                                  MarkdownChunker chunker,
                                  ObjectMapper objectMapper) {
        this.dbManager = dbManager;
        this.knowledgeRepository = knowledgeRepository;
        this.revisionRepository = revisionRepository;
        this.appSettingRepository = appSettingRepository;
        this.chunker = chunker;
        this.objectMapper = objectMapper;
    }

    public BackupManifest exportBackup(Path targetZip) throws IOException {
        if (targetZip == null) {
            throw new IllegalArgumentException("备份目标文件路径不能为空。");
        }
        Path normalized = targetZip.toAbsolutePath().normalize();
        if (normalized.getParent() != null) {
            Files.createDirectories(normalized.getParent());
        }

        List<KnowledgeEntry> entries = knowledgeRepository.findAllEntries();
        List<KnowledgeRevision> revisions = revisionRepository.findAll();
        Map<String, String> settings = readNonSensitiveSettings();

        byte[] entriesBytes = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(entries);
        byte[] revisionsBytes = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(revisions);
        byte[] settingsBytes = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(settings);

        String payloadSha = computeCombinedSha256(entriesBytes, revisionsBytes, settingsBytes);
        BackupManifest manifest = new BackupManifest(
                BACKUP_FORMAT_VERSION,
                BACKUP_SCHEMA_VERSION,
                Instant.now(),
                entries.size(),
                revisions.size(),
                settings.size(),
                true,
                payloadSha
        );
        byte[] manifestBytes = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(manifest);

        Path tempZip = normalized.resolveSibling(normalized.getFileName() + ".tmp");
        try {
            try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(tempZip), StandardCharsets.UTF_8)) {
                writeZipEntry(zos, ENTRY_MANIFEST, manifestBytes);
                writeZipEntry(zos, ENTRY_ENTRIES, entriesBytes);
                writeZipEntry(zos, ENTRY_REVISIONS, revisionsBytes);
                writeZipEntry(zos, ENTRY_SETTINGS, settingsBytes);
            }
            try {
                Files.move(tempZip, normalized, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tempZip, normalized, StandardCopyOption.REPLACE_EXISTING);
            }
            return manifest;
        } catch (IOException | RuntimeException e) {
            try { Files.deleteIfExists(tempZip); } catch (Exception ignored) {}
            throw e;
        }
    }

    /**
     * Validates a knowledge base backup ZIP (manifest, schema version, and SHA-256 integrity)
     * and computes a preview of what local data will be overwritten before restoring.
     */
    public KnowledgeBackupPreview inspectBackup(Path backupZip) throws IOException {
        ParsedBackup parsed = readAndVerifyZip(backupZip);
        List<KnowledgeEntry> localEntries = knowledgeRepository.findAllEntries();
        int localRevs = revisionRepository.countAll();
        Set<String> localIds = localEntries.stream().map(KnowledgeEntry::getId).collect(Collectors.toSet());

        List<String> overlapping = new ArrayList<>();
        for (KnowledgeEntry incoming : parsed.entries) {
            if (localIds.contains(incoming.getId())) {
                overlapping.add(incoming.getTitle());
            }
        }
        return new KnowledgeBackupPreview(
                parsed.manifest.formatVersion(),
                parsed.manifest.schemaVersion(),
                parsed.manifest.createdAt(),
                parsed.entries.size(),
                parsed.revisions.size(),
                parsed.settings.size(),
                localEntries.size(),
                localRevs,
                overlapping,
                parsed.manifest.excludesCredentials()
        );
    }

    /**
     * Atomically restores knowledge entries, revision history, re-generated chunks, and non-sensitive settings
     * from a verified backup ZIP. Leaves credentials, servers, AI providers, and upload jobs completely untouched.
     */
    public RestoreResult restoreBackup(Path backupZip) throws IOException {
        ParsedBackup parsed = readAndVerifyZip(backupZip);

        // Build chunks for every restored entry so keyword search works immediately (embeddings rebuilt on demand)
        Map<String, List<KnowledgeChunk>> chunksByEntry = new LinkedHashMap<>();
        for (KnowledgeEntry entry : parsed.entries) {
            chunksByEntry.put(entry.getId(), chunker.chunk(entry.getId(), entry.getContentMarkdown()));
        }

        try (Connection conn = dbManager.openConnection()) {
            conn.setAutoCommit(false);
            try {
                // 1. Replace knowledge_entry & knowledge_chunk cleanly
                knowledgeRepository.replaceAllEntriesAndChunksInTransaction(conn, parsed.entries, chunksByEntry);
                // 2. Replace knowledge_revision cleanly
                revisionRepository.replaceAllInTransaction(conn, parsed.revisions);
                // 3. Upsert ONLY whitelisted non-sensitive settings
                int restoredSettings = 0;
                String upsertSettingSql = """
                        INSERT INTO app_setting (key, value) VALUES (?, ?)
                        ON CONFLICT(key) DO UPDATE SET value = excluded.value
                        """;
                try (PreparedStatement ps = conn.prepareStatement(upsertSettingSql)) {
                    for (Map.Entry<String, String> kv : parsed.settings.entrySet()) {
                        if (isSafeNonSensitiveSettingKey(kv.getKey())) {
                            ps.setString(1, kv.getKey());
                            ps.setString(2, kv.getValue() == null ? "" : kv.getValue());
                            ps.addBatch();
                            restoredSettings++;
                        }
                    }
                    ps.executeBatch();
                }
                conn.commit();
                return new RestoreResult(parsed.entries.size(), parsed.revisions.size(), restoredSettings);
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("恢复知识库备份失败（已自动回滚，原数据未损坏）：" + e.getMessage(), e);
        }
    }

    private record ParsedBackup(
            BackupManifest manifest,
            List<KnowledgeEntry> entries,
            List<KnowledgeRevision> revisions,
            Map<String, String> settings
    ) {}

    private ParsedBackup readAndVerifyZip(Path backupZip) throws IOException {
        if (backupZip == null || !Files.isRegularFile(backupZip)) {
            throw new IOException("备份文件不存在：" + backupZip);
        }
        try (ZipFile zip = new ZipFile(backupZip.toFile(), StandardCharsets.UTF_8)) {
            byte[] manifestBytes = readRequiredZipEntry(zip, ENTRY_MANIFEST);
            byte[] entriesBytes = readRequiredZipEntry(zip, ENTRY_ENTRIES);
            byte[] revisionsBytes = readRequiredZipEntry(zip, ENTRY_REVISIONS);
            byte[] settingsBytes = readRequiredZipEntry(zip, ENTRY_SETTINGS);

            BackupManifest manifest = objectMapper.readValue(manifestBytes, BackupManifest.class);
            if (manifest == null || !BACKUP_FORMAT_VERSION.equals(manifest.formatVersion())) {
                throw new IOException("不支持的知识库备份格式版本：" + (manifest == null ? "null" : manifest.formatVersion()));
            }
            String actualSha = computeCombinedSha256(entriesBytes, revisionsBytes, settingsBytes);
            if (manifest.payloadSha256() == null || !manifest.payloadSha256().equalsIgnoreCase(actualSha)) {
                throw new IOException("知识库备份完整性校验失败（SHA-256 不匹配），拒绝恢复以防损坏本地数据。");
            }

            List<KnowledgeEntry> entries = objectMapper.readValue(entriesBytes, new TypeReference<>() {});
            List<KnowledgeRevision> revisions = objectMapper.readValue(revisionsBytes, new TypeReference<>() {});
            Map<String, String> rawSettings = objectMapper.readValue(settingsBytes, new TypeReference<>() {});
            Map<String, String> safeSettings = new LinkedHashMap<>();
            if (rawSettings != null) {
                rawSettings.forEach((k, v) -> {
                    if (isSafeNonSensitiveSettingKey(k)) {
                        safeSettings.put(k, v);
                    }
                });
            }
            return new ParsedBackup(
                    manifest,
                    entries == null ? List.of() : entries,
                    revisions == null ? List.of() : revisions,
                    safeSettings);
        }
    }

    private Map<String, String> readNonSensitiveSettings() {
        Map<String, String> map = new LinkedHashMap<>();
        try (Connection conn = dbManager.openConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT key, value FROM app_setting ORDER BY key ASC");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String k = rs.getString("key");
                String v = rs.getString("value");
                if (isSafeNonSensitiveSettingKey(k)) {
                    map.put(k, v == null ? "" : v);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取非敏感设置失败: " + e.getMessage(), e);
        }
        return map;
    }

    public static boolean isSafeNonSensitiveSettingKey(String key) {
        if (key == null || key.isBlank()) return false;
        String lower = key.toLowerCase(Locale.ROOT);
        if (lower.contains("secret") || lower.contains("password") || lower.contains("token")
                || lower.contains("passphrase") || lower.contains("api_key") || lower.contains("vault")) {
            return false;
        }
        return NON_SENSITIVE_SETTING_KEYS.contains(key);
    }

    private static void writeZipEntry(ZipOutputStream zos, String name, byte[] data) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(data);
        zos.closeEntry();
    }

    private static byte[] readRequiredZipEntry(ZipFile zip, String name) throws IOException {
        ZipEntry entry = zip.getEntry(name);
        if (entry == null) {
            throw new IOException("知识库备份缺少必需文件：" + name);
        }
        try (var in = zip.getInputStream(entry)) {
            return in.readAllBytes();
        }
    }

    private static String computeCombinedSha256(byte[] a, byte[] b, byte[] c) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(a);
            md.update((byte) '\n');
            md.update(b);
            md.update((byte) '\n');
            md.update(c);
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
