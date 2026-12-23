package com.opsassistant.infrastructure.rag;

import com.opsassistant.domain.knowledge.KnowledgeDuplicateMatch;
import com.opsassistant.domain.knowledge.KnowledgeEntry;
import com.opsassistant.domain.knowledge.KnowledgeStatus;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Detects duplicate or near-duplicate KnowledgeEntry records prior to document import (P3-2).
 */
public final class KnowledgeDuplicateDetector {
    private static final double SIMILARITY_THRESHOLD = 0.70;

    private KnowledgeDuplicateDetector() {}

    public static String computeContentSha256(String contentMarkdown) {
        String normalized = normalizeContent(contentMarkdown);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(normalized.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static List<KnowledgeDuplicateMatch> findDuplicates(String candidateTitle,
                                                             String candidateAppName,
                                                             String candidateVersion,
                                                             String candidateMarkdown,
                                                             List<KnowledgeEntry> existingEntries) {
        if (existingEntries == null || existingEntries.isEmpty()) {
            return List.of();
        }
        String normTitle = normalizeKey(candidateTitle);
        String normApp = normalizeKey(candidateAppName);
        String normVer = normalizeKey(candidateVersion);
        String candHash = computeContentSha256(candidateMarkdown);
        Set<String> candShingles = buildBigrams(normalizeContent(candidateMarkdown));

        List<KnowledgeDuplicateMatch> matches = new ArrayList<>();
        for (KnowledgeEntry existing : existingEntries) {
            if (existing == null || existing.getStatus() == KnowledgeStatus.ARCHIVED) {
                continue;
            }
            String exHash = (existing.getContentSha256() != null && !existing.getContentSha256().isBlank())
                    ? existing.getContentSha256()
                    : computeContentSha256(existing.getContentMarkdown());

            if (!candHash.isEmpty() && candHash.equals(exHash) && !normalizeContent(candidateMarkdown).isEmpty()) {
                matches.add(new KnowledgeDuplicateMatch(
                        existing,
                        KnowledgeDuplicateMatch.MatchType.IDENTICAL_CONTENT_HASH,
                        1.0,
                        "正文内容与现有手册 [" + existing.getTitle() + "] 完全一致（SHA-256 相同）"));
                continue;
            }

            if (!normTitle.isEmpty() && normTitle.equals(normalizeKey(existing.getTitle()))) {
                matches.add(new KnowledgeDuplicateMatch(
                        existing,
                        KnowledgeDuplicateMatch.MatchType.EXACT_TITLE,
                        0.98,
                        "标题与现有手册 [" + existing.getTitle() + "] 完全相同"));
                continue;
            }

            if (!normApp.isEmpty() && !normVer.isEmpty()
                    && normApp.equals(normalizeKey(existing.getAppName()))
                    && normVer.equals(normalizeKey(existing.getApplicableVersion()))) {
                matches.add(new KnowledgeDuplicateMatch(
                        existing,
                        KnowledgeDuplicateMatch.MatchType.SAME_APP_AND_VERSION,
                        0.95,
                        "应用名（" + existing.getAppName() + "）与适用版本（" + existing.getApplicableVersion() + "）相同"));
                continue;
            }

            if (!candShingles.isEmpty()) {
                Set<String> exShingles = buildBigrams(normalizeContent(existing.getContentMarkdown()));
                double sim = jaccard(candShingles, exShingles);
                if (sim >= SIMILARITY_THRESHOLD) {
                    int pct = (int) Math.round(sim * 100);
                    matches.add(new KnowledgeDuplicateMatch(
                            existing,
                            KnowledgeDuplicateMatch.MatchType.SIMILAR_CONTENT,
                            sim,
                            "正文与现有手册 [" + existing.getTitle() + "] 高度相似（相似度 " + pct + "%）"));
                }
            }
        }

        matches.sort(Comparator.comparingDouble(KnowledgeDuplicateMatch::similarityScore).reversed());
        return matches;
    }

    private static String normalizeKey(String raw) {
        return raw == null ? "" : raw.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private static String normalizeContent(String raw) {
        if (raw == null) return "";
        return raw.replace("\r\n", "\n").replace("\r", "\n")
                .replaceAll("\\s+", " ")
                .trim()
                .toLowerCase(Locale.ROOT);
    }

    private static Set<String> buildBigrams(String normalized) {
        Set<String> set = new HashSet<>();
        if (normalized == null || normalized.length() < 2) {
            if (normalized != null && !normalized.isEmpty()) set.add(normalized);
            return set;
        }
        String compact = normalized.replace(" ", "");
        if (compact.length() < 2) {
            set.add(compact);
            return set;
        }
        for (int i = 0; i < compact.length() - 1; i++) {
            set.add(compact.substring(i, i + 2));
        }
        return set;
    }

    private static double jaccard(Set<String> a, Set<String> b) {
        if (a.isEmpty() || b.isEmpty()) return 0.0;
        Set<String> smaller = a.size() <= b.size() ? a : b;
        Set<String> larger = a.size() <= b.size() ? b : a;
        int intersection = 0;
        for (String s : smaller) {
            if (larger.contains(s)) intersection++;
        }
        int union = a.size() + b.size() - intersection;
        return union == 0 ? 0.0 : (double) intersection / (double) union;
    }
}
