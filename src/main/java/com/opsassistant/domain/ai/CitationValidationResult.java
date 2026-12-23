package com.opsassistant.domain.ai;

import java.util.List;

public record CitationValidationResult(
        CitationValidationStatus status,
        List<Integer> validReferenceNumbers,
        List<Integer> invalidReferenceNumbers,
        List<String> missingReferenceSections,
        List<String> explicitGeneralAdviceSections,
        List<String> warnings
) {
    public CitationValidationResult(CitationValidationStatus status,
                                    List<Integer> validReferenceNumbers,
                                    List<Integer> invalidReferenceNumbers,
                                    List<String> missingReferenceSections,
                                    List<String> warnings) {
        this(status, validReferenceNumbers, invalidReferenceNumbers, missingReferenceSections, List.of(), warnings);
    }

    public CitationValidationResult {
        status = status == null ? CitationValidationStatus.UNCHECKED : status;
        validReferenceNumbers = validReferenceNumbers == null ? List.of() : List.copyOf(validReferenceNumbers);
        invalidReferenceNumbers = invalidReferenceNumbers == null ? List.of() : List.copyOf(invalidReferenceNumbers);
        missingReferenceSections = missingReferenceSections == null ? List.of() : List.copyOf(missingReferenceSections);
        explicitGeneralAdviceSections = explicitGeneralAdviceSections == null ? List.of() : List.copyOf(explicitGeneralAdviceSections);
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
    }

    public static CitationValidationResult unchecked() {
        return new CitationValidationResult(
                CitationValidationStatus.UNCHECKED,
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of()
        );
    }

    public boolean isValid() {
        return status == CitationValidationStatus.VALID;
    }

    public String toMetadataNote() {
        return switch (status) {
            case VALID -> {
                String base = "[AI引用校验：通过，有效引用 " + formatRefs(validReferenceNumbers) + "]";
                if (!explicitGeneralAdviceSections.isEmpty()) {
                    base += "（以下章节为显式通用建议，未经本机知识库验证："
                            + String.join("、", explicitGeneralAdviceSections) + "）";
                }
                yield base;
            }
            case INCOMPLETE_CITATIONS -> "[AI引用校验：引用不完整，以下关键操作章节缺少来源："
                    + String.join("、", missingReferenceSections) + "，仅允许保存为草稿]";
            case NO_CITATIONS -> "[AI引用校验：未按知识库格式提供正文引用，仅允许保存为草稿]";
            case INVALID_REFERENCE -> "[AI引用校验：失败，存在不存在的引用编号 " + formatRefs(invalidReferenceNumbers) + "，仅允许保存为草稿]";
            case UNCHECKED -> "[AI来源：未基于本机已验证知识库，仅允许保存为草稿]";
        };
    }

    private static String formatRefs(List<Integer> nums) {
        if (nums == null || nums.isEmpty()) return "无";
        return nums.stream().map(n -> "[REF-" + n + "]").reduce((a, b) -> a + ", " + b).orElse("无");
    }
}
