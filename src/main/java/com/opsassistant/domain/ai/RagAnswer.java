package com.opsassistant.domain.ai;

import com.opsassistant.domain.knowledge.KnowledgeStatus;

import java.util.List;
import java.util.Set;

public record RagAnswer(
        String question,
        String answerMarkdown,
        RagSearchMode searchMode,
        boolean verifiedKnowledgeUsed,
        boolean generalAdviceOnly,
        String noticeBanner,
        List<Citation> citations,
        String chatProviderName,
        String chatModelName,
        String embeddingProviderName,
        String embeddingModelName,
        Set<KnowledgeStatus> usedStatuses,
        CitationValidationResult citationValidation,
        List<String> citationWarnings,
        List<Citation> hiddenDraftCandidates,
        List<Citation> hiddenOutdatedCandidates
) {
    public RagAnswer {
        citations = citations == null ? List.of() : List.copyOf(citations);
        usedStatuses = usedStatuses == null ? Set.of() : Set.copyOf(usedStatuses);
        citationValidation = citationValidation == null ? CitationValidationResult.unchecked() : citationValidation;
        citationWarnings = citationWarnings == null ? List.of() : List.copyOf(citationWarnings);
        hiddenDraftCandidates = hiddenDraftCandidates == null ? List.of() : List.copyOf(hiddenDraftCandidates);
        hiddenOutdatedCandidates = hiddenOutdatedCandidates == null ? List.of() : List.copyOf(hiddenOutdatedCandidates);
    }

    public boolean includesDraftKnowledge() {
        return usedStatuses.contains(KnowledgeStatus.DRAFT);
    }

    public boolean includesOutdatedKnowledge() {
        return usedStatuses.contains(KnowledgeStatus.OUTDATED);
    }

    public boolean hasCitationFailure() {
        return citationValidation.status() == CitationValidationStatus.INVALID_REFERENCE
                || citationValidation.status() == CitationValidationStatus.NO_CITATIONS
                || citationValidation.status() == CitationValidationStatus.INCOMPLETE_CITATIONS;
    }

    public boolean canSaveAsVerified() {
        return verifiedKnowledgeUsed && citationValidation.isValid() && !includesOutdatedKnowledge();
    }
}
