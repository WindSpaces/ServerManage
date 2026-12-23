package com.opsassistant.infrastructure.rag;

import com.opsassistant.domain.ai.CitationValidationResult;
import com.opsassistant.domain.ai.CitationValidationStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic, zero-AI code validator for [REF-n] citations inside model Markdown answers.
 * - Strips fenced and inline code blocks before extracting citations so "[REF-x]" inside code blocks
 *   NEVER counts as a valid citation.
 * - Excludes trailing reference-list sections so answers that only list sources at the bottom fail validation.
 * - Classifies each key operational section as GROUNDED_OPERATION, EXPLICIT_GENERAL_ADVICE, or NON_OPERATIONAL;
 *   any substantive operational section lacking valid citations without an explicit general-advice declaration
 *   downgrades the whole answer to INCOMPLETE_CITATIONS.
 */
public final class CitationValidator {
    public enum SectionGroundingType {
        GROUNDED_OPERATION,
        EXPLICIT_GENERAL_ADVICE,
        NON_OPERATIONAL
    }

    private static final Pattern REF_PATTERN = Pattern.compile("\\[REF-(-?\\d+)\\]");
    private static final Pattern HEADING_PATTERN = Pattern.compile("^\\s{0,3}#{1,6}\\s+(.+?)\\s*#*$");
    private static final Pattern FENCE_OPEN_PATTERN = Pattern.compile("^\\s{0,3}(`{3,}|~{3,}).*$");

    private static final List<String> REFERENCE_SECTION_KEYWORDS = List.of(
            "引用来源", "参考来源", "参考文献", "参考资料", "references", "citations", "sources"
    );

    private static final List<String> OPERATIONAL_SECTION_KEYWORDS = List.of(
            "前置检查", "操作步骤", "升级步骤", "验证方式", "验证步骤", "风险", "回滚"
    );

    private static final Set<String> TRIVIAL_EMPTY_PROSE = Set.of(
            "无", "暂无", "略", "不适用", "none", "n/a", "na"
    );

    private CitationValidator() {}

    public static CitationValidationResult validate(String answerMarkdown,
                                                    int providedCitationCount,
                                                    boolean knowledgeGroundedMode) {
        if (!knowledgeGroundedMode) {
            return CitationValidationResult.unchecked();
        }
        String text = answerMarkdown == null ? "" : answerMarkdown;
        List<Section> bodySections = parseBodySectionsExcludingReferences(text);

        Set<Integer> validSet = new TreeSet<>();
        Set<Integer> invalidSet = new TreeSet<>();
        List<String> missingOpSections = new ArrayList<>();
        List<String> explicitGeneralSections = new ArrayList<>();

        for (Section sec : bodySections) {
            String prose = stripInlineCode(sec.bodyWithoutFencedCode);
            boolean sectionHasValidRef = false;
            Matcher m = REF_PATTERN.matcher(prose);
            while (m.find()) {
                int refNum = parseRefNumberSafe(m.group(1));
                if (refNum >= 1 && refNum <= providedCitationCount) {
                    validSet.add(refNum);
                    sectionHasValidRef = true;
                } else {
                    invalidSet.add(refNum);
                }
            }

            if (isOperationalSection(sec.title)) {
                boolean substantive = hasSubstantiveContent(prose, sec.hadFencedCode);
                SectionGroundingType grounding = classifyOperationalSection(substantive, prose, sectionHasValidRef);
                if (grounding == SectionGroundingType.EXPLICIT_GENERAL_ADVICE) {
                    explicitGeneralSections.add(sec.title);
                } else if (grounding == SectionGroundingType.GROUNDED_OPERATION && !sectionHasValidRef) {
                    missingOpSections.add(sec.title);
                }
            }
        }

        List<Integer> validList = new ArrayList<>(validSet);
        List<Integer> invalidList = new ArrayList<>(invalidSet);
        List<String> warnings = new ArrayList<>();

        if (!invalidList.isEmpty()) {
            warnings.add("引用校验失败，存在不存在或越界的引用编号：" + formatRefs(invalidList)
                    + "（本次有效范围 [REF-1] ~ [REF-" + providedCitationCount + "]），不可标记为已验证知识，仅允许保存为草稿。");
            if (!missingOpSections.isEmpty()) {
                warnings.add("以下关键操作章节缺少有效引用：" + String.join("、", missingOpSections) + "。");
            }
            return new CitationValidationResult(
                    CitationValidationStatus.INVALID_REFERENCE,
                    validList,
                    invalidList,
                    missingOpSections,
                    explicitGeneralSections,
                    warnings);
        }

        if (validList.isEmpty()) {
            warnings.add("正文未提供知识库引用（未检测到有效 [REF-n]），不可标记为已验证知识，仅允许保存为草稿。");
            return new CitationValidationResult(
                    CitationValidationStatus.NO_CITATIONS,
                    validList,
                    invalidList,
                    missingOpSections,
                    explicitGeneralSections,
                    warnings);
        }

        if (!missingOpSections.isEmpty()) {
            warnings.add("引用不完整，以下关键操作章节缺少有效来源引用：" + String.join("、", missingOpSections)
                    + "。不可标记为已验证依据，仅允许保存为草稿。");
            if (!explicitGeneralSections.isEmpty()) {
                warnings.add("提示：以下章节明确标注为通用建议（未经本机知识库验证）："
                        + String.join("、", explicitGeneralSections) + "。");
            }
            return new CitationValidationResult(
                    CitationValidationStatus.INCOMPLETE_CITATIONS,
                    validList,
                    invalidList,
                    missingOpSections,
                    explicitGeneralSections,
                    warnings);
        }

        if (!explicitGeneralSections.isEmpty()) {
            warnings.add("提醒：以下章节明确标注为通用建议（未经本机知识库验证），执行前请人工核对："
                    + String.join("、", explicitGeneralSections) + "。");
        }

        return new CitationValidationResult(
                CitationValidationStatus.VALID,
                validList,
                invalidList,
                missingOpSections,
                explicitGeneralSections,
                warnings);
    }

    public static SectionGroundingType classifyOperationalSection(boolean substantive,
                                                                  String proseWithoutCode,
                                                                  boolean hasValidRef) {
        if (!substantive) {
            return SectionGroundingType.NON_OPERATIONAL;
        }
        if (hasValidRef) {
            return SectionGroundingType.GROUNDED_OPERATION;
        }
        if (isExplicitGeneralAdvice(proseWithoutCode)) {
            return SectionGroundingType.EXPLICIT_GENERAL_ADVICE;
        }
        return SectionGroundingType.GROUNDED_OPERATION;
    }

    static boolean isExplicitGeneralAdvice(String prose) {
        if (prose == null || prose.isBlank()) {
            return false;
        }
        boolean mentionsGeneral = prose.contains("通用建议") || prose.contains("一般建议") || prose.contains("通用回滚建议");
        boolean mentionsUnverified = prose.contains("未经本机知识库验证")
                || prose.contains("未经知识库验证")
                || prose.contains("未在本机知识库")
                || prose.contains("非本机知识库")
                || prose.contains("不来自本机知识库");
        return mentionsGeneral && mentionsUnverified;
    }

    private record Section(String title, String bodyWithoutFencedCode, boolean hadFencedCode) {}

    private static List<Section> parseBodySectionsExcludingReferences(String markdown) {
        List<Section> sections = new ArrayList<>();
        String currentTitle = "";
        boolean inReferenceSection = false;
        StringBuilder currentBody = new StringBuilder();
        boolean currentHadFencedCode = false;

        boolean inFence = false;
        char fenceChar = 0;
        int fenceLen = 0;

        String[] lines = markdown.split("\\R", -1);
        for (String line : lines) {
            if (inFence) {
                if (isClosingFence(line, fenceChar, fenceLen)) {
                    inFence = false;
                }
                continue;
            }

            Matcher fenceMatcher = FENCE_OPEN_PATTERN.matcher(line);
            if (fenceMatcher.matches()) {
                String marker = fenceMatcher.group(1);
                inFence = true;
                fenceChar = marker.charAt(0);
                fenceLen = marker.length();
                if (!inReferenceSection) {
                    currentHadFencedCode = true;
                }
                continue;
            }

            Matcher headingMatcher = HEADING_PATTERN.matcher(line);
            if (headingMatcher.matches()) {
                if (!inReferenceSection && (!currentTitle.isEmpty() || !currentBody.isEmpty() || currentHadFencedCode)) {
                    sections.add(new Section(currentTitle, currentBody.toString(), currentHadFencedCode));
                }
                currentTitle = headingMatcher.group(1).trim();
                inReferenceSection = isReferenceSummarySection(currentTitle);
                currentBody = new StringBuilder();
                currentHadFencedCode = false;
                continue;
            }

            if (!inReferenceSection) {
                currentBody.append(line).append('\n');
            }
        }

        if (!inReferenceSection && (!currentTitle.isEmpty() || !currentBody.isEmpty() || currentHadFencedCode)) {
            sections.add(new Section(currentTitle, currentBody.toString(), currentHadFencedCode));
        }
        return sections;
    }

    private static boolean isClosingFence(String line, char fenceChar, int minLen) {
        String trimmed = line.trim();
        if (trimmed.length() < minLen) return false;
        for (int i = 0; i < trimmed.length(); i++) {
            if (trimmed.charAt(i) != fenceChar) {
                return false;
            }
        }
        return true;
    }

    /**
     * Strips Markdown inline code spans (`...`, ``...``, etc.) without regex backtracking.
     */
    static String stripInlineCode(String text) {
        if (text == null || text.indexOf('`') < 0) {
            return text == null ? "" : text;
        }
        StringBuilder out = new StringBuilder(text.length());
        int n = text.length();
        int i = 0;
        while (i < n) {
            if (text.charAt(i) == '`') {
                int tickCount = 0;
                while (i + tickCount < n && text.charAt(i + tickCount) == '`') {
                    tickCount++;
                }
                int closePos = findClosingTicks(text, i + tickCount, tickCount);
                if (closePos >= 0) {
                    out.append(' ');
                    i = closePos + tickCount;
                    continue;
                }
                out.append(text, i, i + tickCount);
                i += tickCount;
            } else {
                out.append(text.charAt(i));
                i++;
            }
        }
        return out.toString();
    }

    private static int findClosingTicks(String text, int start, int targetCount) {
        int n = text.length();
        int i = start;
        while (i < n) {
            if (text.charAt(i) == '`') {
                int count = 0;
                while (i + count < n && text.charAt(i + count) == '`') {
                    count++;
                }
                if (count == targetCount) {
                    return i;
                }
                i += count;
            } else {
                i++;
            }
        }
        return -1;
    }

    private static boolean isReferenceSummarySection(String headingTitle) {
        if (headingTitle == null || headingTitle.isBlank()) return false;
        String lower = headingTitle.toLowerCase(Locale.ROOT);
        for (String kw : REFERENCE_SECTION_KEYWORDS) {
            if (lower.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isOperationalSection(String headingTitle) {
        if (headingTitle == null || headingTitle.isBlank()) return false;
        for (String kw : OPERATIONAL_SECTION_KEYWORDS) {
            if (headingTitle.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasSubstantiveContent(String prose, boolean hadFencedCode) {
        if (hadFencedCode) {
            return true;
        }
        if (prose == null) return false;
        String stripped = prose.replaceAll("[\\s\\-*•>|_#`。，、,.；;:：()（）\\[\\]]+", "");
        if (stripped.isEmpty()) {
            return false;
        }
        if (TRIVIAL_EMPTY_PROSE.contains(stripped.toLowerCase(Locale.ROOT))) {
            return false;
        }
        return stripped.length() >= 4;
    }

    private static int parseRefNumberSafe(String digits) {
        try {
            return Integer.parseInt(digits);
        } catch (NumberFormatException e) {
            return Integer.MAX_VALUE;
        }
    }

    private static String formatRefs(List<Integer> nums) {
        return nums.stream().map(n -> "[REF-" + n + "]").reduce((a, b) -> a + "、" + b).orElse("");
    }
}
