package com.opsassistant.domain.ai;

import com.opsassistant.domain.knowledge.KnowledgeStatus;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Single conversation turn carried across multi-turn follow-up queries (P3-3).
 */
public record ConversationTurn(
        String question,
        String answerMarkdown,
        List<String> citationLabels,
        Set<KnowledgeStatus> usedStatuses,
        boolean verifiedKnowledgeUsed,
        Instant createdAt
) {
    private static final Pattern FENCED_CODE_PATTERN = Pattern.compile("(?s)(`{3,}|~{3,})[^\\n]*\\n.*?\\1");

    public ConversationTurn {
        question = question == null ? "" : question.trim();
        answerMarkdown = answerMarkdown == null ? "" : answerMarkdown;
        citationLabels = citationLabels == null ? List.of() : List.copyOf(citationLabels);
        usedStatuses = usedStatuses == null ? Set.of() : Set.copyOf(usedStatuses);
        createdAt = createdAt == null ? Instant.now() : createdAt;
    }

    public static ConversationTurn fromAnswer(RagAnswer answer) {
        List<String> labels = new ArrayList<>();
        for (int i = 0; i < answer.citations().size(); i++) {
            Citation c = answer.citations().get(i);
            labels.add("[REF-" + (i + 1) + "] " + c.entryTitle() + " (" + c.entryStatus().getDisplayName() + ")");
        }
        return new ConversationTurn(
                answer.question(),
                answer.answerMarkdown(),
                labels,
                answer.usedStatuses(),
                answer.verifiedKnowledgeUsed(),
                Instant.now()
        );
    }

    /**
     * Extracts all fenced command/code blocks verbatim so context pruning NEVER truncates critical commands.
     */
    public List<String> extractPreservedCodeBlocks() {
        List<String> blocks = new ArrayList<>();
        Matcher m = FENCED_CODE_PATTERN.matcher(answerMarkdown);
        while (m.find()) {
            String block = m.group().trim();
            if (!block.isEmpty()) {
                blocks.add(block);
            }
        }
        return blocks;
    }

    /**
     * Extracts prose summary outside fenced code blocks up to maxChars.
     */
    public String extractProseSummary(int maxChars) {
        String withoutCode = FENCED_CODE_PATTERN.matcher(answerMarkdown).replaceAll(" ").replaceAll("\\s+", " ").trim();
        if (withoutCode.length() <= maxChars) {
            return withoutCode;
        }
        return withoutCode.substring(0, Math.max(0, maxChars)) + "...";
    }
}
