package com.opsassistant.infrastructure.rag;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Pure-Java LCS line-by-line diff utility for comparing KnowledgeEntry revisions and upgrade task snapshots.
 */
public final class KnowledgeDiffUtil {
    public enum LineOp { EQUAL, ADDED, REMOVED }

    public record DiffLine(LineOp op, int leftLineNumber, int rightLineNumber, String text) {}

    public record DiffSummary(List<DiffLine> lines, int addedCount, int removedCount, int unchangedCount) {
        public boolean hasChanges() {
            return addedCount > 0 || removedCount > 0;
        }
    }

    private static final int MAX_DP_LINES = 1200;

    private KnowledgeDiffUtil() {}

    public static DiffSummary diffLines(String leftText, String rightText) {
        String[] left = splitLines(leftText);
        String[] right = splitLines(rightText);

        // Trim common prefix and suffix to keep DP matrix tiny and fast even for large manuals
        int prefix = 0;
        while (prefix < left.length && prefix < right.length && left[prefix].equals(right[prefix])) {
            prefix++;
        }
        int suffix = 0;
        while (suffix < (left.length - prefix) && suffix < (right.length - prefix)
                && left[left.length - 1 - suffix].equals(right[right.length - 1 - suffix])) {
            suffix++;
        }

        List<DiffLine> out = new ArrayList<>();
        int added = 0;
        int removed = 0;
        int equal = 0;

        for (int i = 0; i < prefix; i++) {
            out.add(new DiffLine(LineOp.EQUAL, i + 1, i + 1, left[i]));
            equal++;
        }

        int m = left.length - prefix - suffix;
        int n = right.length - prefix - suffix;

        if (m == 0 && n > 0) {
            for (int j = 0; j < n; j++) {
                out.add(new DiffLine(LineOp.ADDED, -1, prefix + j + 1, right[prefix + j]));
                added++;
            }
        } else if (n == 0 && m > 0) {
            for (int i = 0; i < m; i++) {
                out.add(new DiffLine(LineOp.REMOVED, prefix + i + 1, -1, left[prefix + i]));
                removed++;
            }
        } else if (m > 0 && n > 0) {
            if (m <= MAX_DP_LINES && n <= MAX_DP_LINES) {
                int[][] lcs = new int[m + 1][n + 1];
                for (int i = m - 1; i >= 0; i--) {
                    for (int j = n - 1; j >= 0; j--) {
                        if (left[prefix + i].equals(right[prefix + j])) {
                            lcs[i][j] = lcs[i + 1][j + 1] + 1;
                        } else {
                            lcs[i][j] = Math.max(lcs[i + 1][j], lcs[i][j + 1]);
                        }
                    }
                }
                int i = 0;
                int j = 0;
                while (i < m && j < n) {
                    if (left[prefix + i].equals(right[prefix + j])) {
                        out.add(new DiffLine(LineOp.EQUAL, prefix + i + 1, prefix + j + 1, left[prefix + i]));
                        equal++;
                        i++;
                        j++;
                    } else if (lcs[i + 1][j] >= lcs[i][j + 1]) {
                        out.add(new DiffLine(LineOp.REMOVED, prefix + i + 1, -1, left[prefix + i]));
                        removed++;
                        i++;
                    } else {
                        out.add(new DiffLine(LineOp.ADDED, -1, prefix + j + 1, right[prefix + j]));
                        added++;
                        j++;
                    }
                }
                while (i < m) {
                    out.add(new DiffLine(LineOp.REMOVED, prefix + i + 1, -1, left[prefix + i]));
                    removed++;
                    i++;
                }
                while (j < n) {
                    out.add(new DiffLine(LineOp.ADDED, -1, prefix + j + 1, right[prefix + j]));
                    added++;
                    j++;
                }
            } else {
                // Fallback for exceptionally huge documents: block diff
                for (int i = 0; i < m; i++) {
                    out.add(new DiffLine(LineOp.REMOVED, prefix + i + 1, -1, left[prefix + i]));
                    removed++;
                }
                for (int j = 0; j < n; j++) {
                    out.add(new DiffLine(LineOp.ADDED, -1, prefix + j + 1, right[prefix + j]));
                    added++;
                }
            }
        }

        for (int s = suffix - 1; s >= 0; s--) {
            int lIdx = left.length - 1 - s;
            int rIdx = right.length - 1 - s;
            out.add(new DiffLine(LineOp.EQUAL, lIdx + 1, rIdx + 1, left[lIdx]));
            equal++;
        }

        return new DiffSummary(Collections.unmodifiableList(out), added, removed, equal);
    }

    public static String formatUnifiedText(String leftLabel, String leftText, String rightLabel, String rightText) {
        DiffSummary summary = diffLines(leftText, rightText);
        StringBuilder sb = new StringBuilder();
        sb.append("--- ").append(leftLabel == null ? "旧版本" : leftLabel).append('\n');
        sb.append("+++ ").append(rightLabel == null ? "新版本" : rightLabel).append('\n');
        sb.append("统计：新增 ").append(summary.addedCount()).append(" 行，删除 ")
                .append(summary.removedCount()).append(" 行，未变 ").append(summary.unchangedCount()).append(" 行\n\n");
        if (!summary.hasChanges()) {
            sb.append("（两份内容完全一致，无行级差异）\n");
            return sb.toString();
        }
        for (DiffLine line : summary.lines()) {
            char marker = switch (line.op()) {
                case EQUAL -> ' ';
                case ADDED -> '+';
                case REMOVED -> '-';
            };
            String lNo = line.leftLineNumber() > 0 ? String.format("%4d", line.leftLineNumber()) : "    ";
            String rNo = line.rightLineNumber() > 0 ? String.format("%4d", line.rightLineNumber()) : "    ";
            sb.append(lNo).append(' ').append(rNo).append(' ').append(marker).append(' ').append(line.text()).append('\n');
        }
        return sb.toString();
    }

    private static String[] splitLines(String text) {
        if (text == null || text.isEmpty()) {
            return new String[0];
        }
        return text.replace("\r\n", "\n").replace("\r", "\n").split("\n", -1);
    }
}
