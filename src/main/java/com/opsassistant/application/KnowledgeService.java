package com.opsassistant.application;

import com.opsassistant.domain.ai.AiProviderProfile;
import com.opsassistant.domain.knowledge.KnowledgeChunk;
import com.opsassistant.domain.knowledge.KnowledgeDuplicateMatch;
import com.opsassistant.domain.knowledge.KnowledgeEntry;
import com.opsassistant.domain.knowledge.KnowledgeRevision;
import com.opsassistant.domain.knowledge.KnowledgeSource;
import com.opsassistant.domain.knowledge.KnowledgeStatus;
import com.opsassistant.infrastructure.ai.AiClient;
import com.opsassistant.infrastructure.document.DocumentParser;
import com.opsassistant.infrastructure.document.ParsedDocument;
import com.opsassistant.infrastructure.persistence.KnowledgeRepository;
import com.opsassistant.infrastructure.persistence.KnowledgeRevisionRepository;
import com.opsassistant.infrastructure.rag.KnowledgeDiffUtil;
import com.opsassistant.infrastructure.rag.KnowledgeDuplicateDetector;
import com.opsassistant.infrastructure.rag.MarkdownChunker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

public class KnowledgeService {
    private static final Logger log = LoggerFactory.getLogger(KnowledgeService.class);

    public record SaveResult(KnowledgeEntry entry, int chunkCount, boolean embedded, String embeddingWarning) {}
    public record RebuildResult(int totalEntries, int totalChunks, boolean success, String message) {}
    public record ImportItemResult(
            String fileName,
            boolean success,
            KnowledgeEntry entry,
            int chunkCount,
            boolean embedded,
            List<String> warnings,
            String errorMessage
    ) {}
    public record BatchImportResult(int totalFiles, int succeeded, int failed, List<ImportItemResult> items) {}

    private final KnowledgeRepository repository;
    private final KnowledgeRevisionRepository revisionRepository;
    private final AiProviderService aiProviderService;
    private final AiClient aiClient;
    private final MarkdownChunker chunker;
    private final DocumentParser documentParser;

    public KnowledgeService(KnowledgeRepository repository,
                            AiProviderService aiProviderService,
                            AiClient aiClient,
                            MarkdownChunker chunker) {
        this(repository, null, aiProviderService, aiClient, chunker);
    }

    public KnowledgeService(KnowledgeRepository repository,
                            KnowledgeRevisionRepository revisionRepository,
                            AiProviderService aiProviderService,
                            AiClient aiClient,
                            MarkdownChunker chunker) {
        this.repository = repository;
        this.revisionRepository = revisionRepository;
        this.aiProviderService = aiProviderService;
        this.aiClient = aiClient;
        this.chunker = chunker;
        this.documentParser = new DocumentParser();
    }

    public List<KnowledgeEntry> listAll() {
        return repository.findAllEntries();
    }

    public Optional<KnowledgeEntry> findById(String id) {
        return repository.findEntryById(id);
    }

    public List<KnowledgeEntry> search(String keyword, String appName, String serverTag, KnowledgeStatus statusFilter) {
        String kw = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);
        String app = appName == null ? "" : appName.trim().toLowerCase(Locale.ROOT);
        String srv = serverTag == null ? "" : serverTag.trim().toLowerCase(Locale.ROOT);

        return repository.findAllEntries().stream()
                .filter(e -> statusFilter == null || e.getStatus() == statusFilter)
                .filter(e -> app.isEmpty() || (e.getAppName() != null && e.getAppName().toLowerCase(Locale.ROOT).contains(app)))
                .filter(e -> srv.isEmpty() || e.getServerTags().stream().anyMatch(t -> t.toLowerCase(Locale.ROOT).contains(srv)))
                .filter(e -> kw.isEmpty()
                        || containsIgnoreCase(e.getTitle(), kw)
                        || containsIgnoreCase(e.getAppName(), kw)
                        || containsIgnoreCase(e.getApplicableVersion(), kw)
                        || containsIgnoreCase(e.getContentMarkdown(), kw)
                        || e.getServerTags().stream().anyMatch(t -> t.toLowerCase(Locale.ROOT).contains(kw)))
                .toList();
    }

    public SaveResult saveEntry(KnowledgeEntry entry) {
        return saveEntry(entry, null);
    }

    public SaveResult saveEntry(KnowledgeEntry entry, String changeSummary) {
        if (entry.getTitle() == null || entry.getTitle().isBlank()) {
            throw new IllegalArgumentException("手册标题不能为空。");
        }
        if (entry.getAppName() == null || entry.getAppName().isBlank()) {
            throw new IllegalArgumentException("应用名称不能为空。");
        }
        if (entry.getStatus() == KnowledgeStatus.VERIFIED && entry.getLastVerifiedAt() == null) {
            entry.setLastVerifiedAt(Instant.now());
        }
        if (entry.getReviewIntervalDays() != null && entry.getReviewIntervalDays() > 0 && entry.getReviewDueAt() == null) {
            entry.setReviewDueAt(Instant.now().plus(java.time.Duration.ofDays(entry.getReviewIntervalDays())));
        }

        String newSha = KnowledgeDuplicateDetector.computeContentSha256(entry.getContentMarkdown());
        entry.setContentSha256(newSha);

        Optional<KnowledgeEntry> existingOpt = repository.findEntryById(entry.getId());
        int nextVersion;
        if (revisionRepository != null) {
            int maxRecorded = revisionRepository.findMaxVersionNumber(entry.getId());
            if (existingOpt.isPresent()) {
                // Ensure pre-V4 entry gets its baseline v1 snapshot preserved before recording the new edit
                if (maxRecorded == 0) {
                    KnowledgeEntry prev = existingOpt.get();
                    if (prev.getContentSha256() == null || prev.getContentSha256().isBlank()) {
                        prev.setContentSha256(KnowledgeDuplicateDetector.computeContentSha256(prev.getContentMarkdown()));
                    }
                    revisionRepository.createSnapshotFromEntry(prev, Math.max(1, prev.getCurrentVersion()), "初始基线版本");
                    maxRecorded = Math.max(1, prev.getCurrentVersion());
                }
                nextVersion = maxRecorded + 1;
            } else {
                nextVersion = Math.max(1, maxRecorded + 1);
            }
            entry.setCurrentVersion(nextVersion);
        } else {
            nextVersion = existingOpt.map(e -> e.getCurrentVersion() + 1).orElse(1);
            entry.setCurrentVersion(nextVersion);
        }

        List<KnowledgeChunk> chunks = chunker.chunk(entry.getId(), entry.getContentMarkdown());
        boolean embedded = false;
        String warning = "";

        if (!chunks.isEmpty() && entry.getStatus() != KnowledgeStatus.ARCHIVED) {
            Optional<AiProviderProfile> embProviderOpt = aiProviderService.getActiveEmbeddingProvider();
            if (embProviderOpt.isPresent()) {
                AiProviderProfile embProvider = embProviderOpt.get();
                if (embProvider.isEmbeddingEnabled()) {
                    try {
                        embedChunks(chunks, embProvider);
                        embedded = true;
                    } catch (Exception e) {
                        warning = "手册已保存并完成分块，但向量生成失败（" + e.getMessage() + "），将暂用关键词检索。";
                        log.warn("Embedding failed for entry {}: {}", entry.getId(), e.getMessage());
                    }
                } else {
                    warning = "当前向量服务未启用，手册已保存并将使用关键词检索。";
                }
            }
        }

        repository.saveEntryWithChunks(entry, chunks);
        if (revisionRepository != null) {
            String summary = (changeSummary != null && !changeSummary.isBlank())
                    ? changeSummary.trim()
                    : (existingOpt.isEmpty() ? "首次创建" : "更新内容（v" + nextVersion + "）");
            revisionRepository.createSnapshotFromEntry(entry, nextVersion, summary);
        }
        return new SaveResult(entry, chunks.size(), embedded, warning);
    }

    public List<KnowledgeRevision> listRevisions(String entryId) {
        if (revisionRepository == null || entryId == null || entryId.isBlank()) {
            return List.of();
        }
        return revisionRepository.findByEntryId(entryId);
    }

    public String diffRevisions(String entryId, int versionA, int versionB) {
        if (revisionRepository == null) {
            throw new IllegalStateException("版本历史仓库未初始化。");
        }
        KnowledgeRevision revA = revisionRepository.findByEntryIdAndVersion(entryId, versionA)
                .orElseThrow(() -> new IllegalArgumentException("未找到历史版本 v" + versionA));
        KnowledgeRevision revB = revisionRepository.findByEntryIdAndVersion(entryId, versionB)
                .orElseThrow(() -> new IllegalArgumentException("未找到历史版本 v" + versionB));
        return KnowledgeDiffUtil.formatUnifiedText(
                revA.title() + " (v" + revA.versionNumber() + " · " + revA.status().getDisplayName() + ")",
                revA.contentMarkdown(),
                revB.title() + " (v" + revB.versionNumber() + " · " + revB.status().getDisplayName() + ")",
                revB.contentMarkdown()
        );
    }

    public List<KnowledgeDuplicateMatch> detectDuplicates(String title,
                                                          String appName,
                                                          String applicableVersion,
                                                          String contentMarkdown) {
        return KnowledgeDuplicateDetector.findDuplicates(
                title, appName, applicableVersion, contentMarkdown, repository.findAllEntries());
    }

    /**
     * Imports a parsed document applying the user's chosen duplicate resolution action (P3-2).
     */
    public SaveResult importParsedDocumentWithDecision(ParsedDocument parsed,
                                                       String defaultAppName,
                                                       List<String> defaultServerTags,
                                                       KnowledgeStatus initialStatus,
                                                       KnowledgeDuplicateMatch duplicateTarget,
                                                       KnowledgeDuplicateMatch.DuplicateImportAction action) {
        if (action == KnowledgeDuplicateMatch.DuplicateImportAction.SKIP_CANCEL) {
            return null;
        }
        if (duplicateTarget != null && action == KnowledgeDuplicateMatch.DuplicateImportAction.REPLACE_EXISTING_AS_DRAFT) {
            KnowledgeEntry target = repository.findEntryById(duplicateTarget.existingEntry().getId())
                    .orElse(duplicateTarget.existingEntry());
            target.setStatus(KnowledgeStatus.DRAFT);
            target.setContentMarkdown(parsed.contentMarkdown());
            target.setSource(KnowledgeSource.IMPORTED);
            target.setNotes("由导入替换草稿：" + parsed.originalFileName() + "（" + parsed.detectedFormat() + "）");
            return saveEntry(target, "导入替换草稿（" + parsed.originalFileName() + "）");
        }

        KnowledgeEntry entry = new KnowledgeEntry();
        String baseTitle = parsed.suggestedTitle().isBlank() ? parsed.originalFileName() : parsed.suggestedTitle();
        if (duplicateTarget != null && action == KnowledgeDuplicateMatch.DuplicateImportAction.CREATE_NEW_VERSION) {
            entry.setTitle(baseTitle + " (导入新版)");
        } else {
            entry.setTitle(baseTitle);
        }
        String appName = !parsed.suggestedAppName().isBlank()
                ? parsed.suggestedAppName()
                : (defaultAppName != null && !defaultAppName.isBlank() ? defaultAppName.trim() : "通用文档");
        entry.setAppName(appName);
        Set<String> mergedTags = new LinkedHashSet<>();
        if (defaultServerTags != null) {
            defaultServerTags.stream().filter(t -> t != null && !t.isBlank()).forEach(mergedTags::add);
        }
        if (parsed.suggestedServerTags() != null) {
            parsed.suggestedServerTags().stream().filter(t -> t != null && !t.isBlank()).forEach(mergedTags::add);
        }
        entry.setServerTags(new ArrayList<>(mergedTags));
        entry.setApplicableVersion(parsed.suggestedVersion());
        entry.setStatus(initialStatus == null ? KnowledgeStatus.DRAFT : initialStatus);
        entry.setSource(KnowledgeSource.IMPORTED);
        entry.setContentMarkdown(parsed.contentMarkdown());
        entry.setNotes("由本地文件解析导入：" + parsed.originalFileName() + "（" + parsed.detectedFormat() + "）");
        return saveEntry(entry, "文件导入创建（" + parsed.originalFileName() + "）");
    }

    public List<KnowledgeEntry> listDueForReview(Instant now) {
        Instant ref = now == null ? Instant.now() : now;
        return repository.findAllEntries().stream()
                .filter(e -> e.isReviewDue(ref))
                .toList();
    }

    public void archiveEntry(String id) {
        KnowledgeEntry entry = repository.findEntryById(id)
                .orElseThrow(() -> new IllegalArgumentException("未找到指定的知识条目。"));
        entry.setStatus(KnowledgeStatus.ARCHIVED);
        repository.saveEntryWithChunks(entry, repository.findChunksByEntryId(id));
    }

    public void deleteEntry(String id) {
        repository.deleteEntryById(id);
    }

    public ParsedDocument parseDocument(Path file) {
        return documentParser.parse(file);
    }

    public BatchImportResult importDocuments(List<Path> files,
                                             String defaultAppName,
                                             List<String> defaultServerTags,
                                             KnowledgeStatus initialStatus) {
        if (files == null || files.isEmpty()) {
            return new BatchImportResult(0, 0, 0, List.of());
        }
        KnowledgeStatus effectiveStatus = initialStatus == null ? KnowledgeStatus.DRAFT : initialStatus;
        List<ImportItemResult> results = new ArrayList<>();
        int succeeded = 0;
        int failed = 0;

        for (Path file : files) {
            String fileName = file == null ? "(unknown)" : file.getFileName().toString();
            try {
                ParsedDocument parsed = documentParser.parse(file);
                if (parsed.contentMarkdown() == null || parsed.contentMarkdown().isBlank()) {
                    failed++;
                    String err = parsed.warnings().isEmpty()
                            ? "未能从文件中提取到有效文本内容"
                            : String.join("；", parsed.warnings());
                    results.add(new ImportItemResult(fileName, false, null, 0, false, parsed.warnings(), err));
                    continue;
                }

                KnowledgeEntry entry = new KnowledgeEntry();
                entry.setTitle(parsed.suggestedTitle().isBlank() ? fileName : parsed.suggestedTitle());

                String appName = !parsed.suggestedAppName().isBlank()
                        ? parsed.suggestedAppName()
                        : (defaultAppName != null && !defaultAppName.isBlank() ? defaultAppName.trim() : "通用文档");
                entry.setAppName(appName);

                Set<String> mergedTags = new LinkedHashSet<>();
                if (defaultServerTags != null) {
                    defaultServerTags.stream().filter(t -> t != null && !t.isBlank()).forEach(mergedTags::add);
                }
                if (parsed.suggestedServerTags() != null) {
                    parsed.suggestedServerTags().stream().filter(t -> t != null && !t.isBlank()).forEach(mergedTags::add);
                }
                entry.setServerTags(new ArrayList<>(mergedTags));

                entry.setApplicableVersion(parsed.suggestedVersion());
                entry.setStatus(effectiveStatus);
                entry.setSource(KnowledgeSource.IMPORTED);
                entry.setContentMarkdown(parsed.contentMarkdown());
                entry.setNotes("由本地文件解析导入：" + parsed.originalFileName() + "（" + parsed.detectedFormat() + "）");

                SaveResult saved = saveEntry(entry);
                List<String> warnings = new ArrayList<>(parsed.warnings());
                if (saved.embeddingWarning() != null && !saved.embeddingWarning().isBlank()) {
                    warnings.add(saved.embeddingWarning());
                }
                succeeded++;
                results.add(new ImportItemResult(
                        fileName, true, saved.entry(), saved.chunkCount(), saved.embedded(), warnings, ""));
            } catch (Exception e) {
                failed++;
                log.warn("Failed to import knowledge file {}: {}", fileName, e.getMessage());
                results.add(new ImportItemResult(fileName, false, null, 0, false, List.of(), e.getMessage()));
            }
        }
        return new BatchImportResult(files.size(), succeeded, failed, results);
    }

    public boolean isIndexRebuildRequired() {
        Optional<AiProviderProfile> embOpt = aiProviderService.getActiveEmbeddingProvider();
        if (embOpt.isEmpty() || !embOpt.get().isEmbeddingEnabled()) {
            return false;
        }
        AiProviderProfile active = embOpt.get();
        return repository.hasUnindexedOrMismatchedChunks(active.getId(), active.getEmbeddingModel());
    }

    public RebuildResult rebuildAllIndexes() {
        Optional<AiProviderProfile> embOpt = aiProviderService.getActiveEmbeddingProvider();
        if (embOpt.isEmpty() || !embOpt.get().isEmbeddingEnabled()) {
            return new RebuildResult(0, 0, false, "未选择可用的向量服务商，无法重建向量索引。");
        }
        AiProviderProfile embProvider = embOpt.get();
        List<KnowledgeEntry> entries = repository.findAllEntries();
        int processedEntries = 0;
        int totalChunks = 0;

        try {
            for (KnowledgeEntry entry : entries) {
                if (entry.getStatus() == KnowledgeStatus.ARCHIVED) {
                    continue;
                }
                List<KnowledgeChunk> chunks = chunker.chunk(entry.getId(), entry.getContentMarkdown());
                if (!chunks.isEmpty()) {
                    embedChunks(chunks, embProvider);
                }
                repository.replaceChunksForEntry(entry.getId(), chunks);
                processedEntries++;
                totalChunks += chunks.size();
            }
            return new RebuildResult(processedEntries, totalChunks, true,
                    "索引重建完成：共处理 " + processedEntries + " 篇手册，" + totalChunks + " 个分块（模型："
                            + embProvider.getName() + " / " + embProvider.getEmbeddingModel() + "）。");
        } catch (Exception e) {
            return new RebuildResult(processedEntries, totalChunks, false,
                    "索引重建失败：" + e.getMessage());
        }
    }

    public int exportAllToMarkdown(Path targetDir) throws IOException {
        Files.createDirectories(targetDir);
        List<KnowledgeEntry> entries = repository.findAllEntries();
        int count = 0;
        for (KnowledgeEntry entry : entries) {
            String safeName = sanitizeFilename(entry.getAppName() + "_" + entry.getTitle())
                    + "_" + entry.getId().substring(0, 8) + ".md";
            StringBuilder md = new StringBuilder();
            md.append("---\n");
            md.append("id: ").append(entry.getId()).append('\n');
            md.append("title: ").append(entry.getTitle()).append('\n');
            md.append("app: ").append(entry.getAppName()).append('\n');
            md.append("version: ").append(entry.getApplicableVersion() == null ? "" : entry.getApplicableVersion()).append('\n');
            md.append("servers: ").append(String.join(", ", entry.getServerTags())).append('\n');
            md.append("status: ").append(entry.getStatus().name()).append('\n');
            md.append("source: ").append(entry.getSource().name()).append('\n');
            md.append("updated_at: ").append(entry.getUpdatedAt()).append('\n');
            md.append("---\n\n");
            md.append(entry.getContentMarkdown() == null ? "" : entry.getContentMarkdown());
            Files.writeString(targetDir.resolve(safeName), md.toString(), StandardCharsets.UTF_8);
            count++;
        }
        return count;
    }

    private void embedChunks(List<KnowledgeChunk> chunks, AiProviderProfile embProvider) {
        String apiKey = aiProviderService.resolveApiKey(embProvider.getId(), null);
        List<String> texts = new ArrayList<>(chunks.size());
        for (KnowledgeChunk c : chunks) {
            String header = (c.getSectionTitle() == null || c.getSectionTitle().isBlank()) ? "" : c.getSectionTitle() + "\n";
            texts.add(header + c.getContent());
        }
        List<float[]> vectors = aiClient.createEmbeddings(embProvider, apiKey, texts);
        for (int i = 0; i < chunks.size(); i++) {
            float[] vec = vectors.get(i);
            KnowledgeChunk c = chunks.get(i);
            c.setEmbedding(vec);
            c.setEmbeddingProviderId(embProvider.getId());
            c.setEmbeddingModel(embProvider.getEmbeddingModel());
            c.setEmbeddingDim(vec != null ? vec.length : null);
            c.setUpdatedAt(Instant.now());
        }
    }

    private boolean containsIgnoreCase(String text, String needle) {
        return text != null && text.toLowerCase(Locale.ROOT).contains(needle);
    }

    private String sanitizeFilename(String raw) {
        String cleaned = raw.replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
        return cleaned.length() > 60 ? cleaned.substring(0, 60) : cleaned;
    }
}
