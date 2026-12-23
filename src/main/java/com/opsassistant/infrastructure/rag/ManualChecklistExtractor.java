package com.opsassistant.infrastructure.rag;

import com.opsassistant.domain.upgrade.UpgradeChecklistItem;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic, zero-AI parser that extracts pre-checks, manual steps + copyable plaintext commands,
 * post-upgrade verification items, and rollback notes from a Markdown manual snapshot.
 */
public final class ManualChecklistExtractor {
    public record ExtractedPlan(List<UpgradeChecklistItem> items, String rollbackNotes) {}

    private static final Pattern HEADING_PATTERN = Pattern.compile("^\\s{0,3}#{1,6}\\s+(.+?)\\s*#*$");
    private static final Pattern LIST_ITEM_PATTERN = Pattern.compile("^\\s*(?:\\d+[.)]|[-*+]|-\\s*\\[[ xX]\\])\\s+(.+)$");
    private static final Pattern FENCE_OPEN = Pattern.compile("^\\s{0,3}(`{3,}|~{3,}).*$");

    private ManualChecklistExtractor() {}

    public static ExtractedPlan extract(String markdown) {
        if (markdown == null || markdown.isBlank()) {
            return new ExtractedPlan(defaultFallbackItems(), "");
        }

        List<UpgradeChecklistItem> items = new ArrayList<>();
        StringBuilder rollback = new StringBuilder();

        UpgradeChecklistItem.Category currentCategory = null;
        boolean inRollback = false;
        boolean inFence = false;
        char fenceChar = 0;
        int fenceLen = 0;
        StringBuilder codeBuf = new StringBuilder();

        String[] lines = markdown.split("\\R", -1);
        for (String line : lines) {
            if (inFence) {
                if (isClosingFence(line, fenceChar, fenceLen)) {
                    inFence = false;
                    String cmd = codeBuf.toString().trim();
                    codeBuf.setLength(0);
                    if (!cmd.isEmpty()) {
                        if (inRollback) {
                            rollback.append("```\n").append(cmd).append("\n```\n");
                        } else if (currentCategory != null) {
                            attachCommand(items, currentCategory, cmd);
                        }
                    }
                } else {
                    codeBuf.append(line).append('\n');
                }
                continue;
            }

            Matcher fenceMatcher = FENCE_OPEN.matcher(line);
            if (fenceMatcher.matches()) {
                String marker = fenceMatcher.group(1);
                inFence = true;
                fenceChar = marker.charAt(0);
                fenceLen = marker.length();
                codeBuf.setLength(0);
                continue;
            }

            Matcher headingMatcher = HEADING_PATTERN.matcher(line);
            if (headingMatcher.matches()) {
                String h = headingMatcher.group(1).trim();
                if (h.contains("回滚") || h.toLowerCase().contains("rollback")) {
                    inRollback = true;
                    currentCategory = null;
                } else if (h.contains("前置") || h.contains("准备") || h.contains("检查前")) {
                    inRollback = false;
                    currentCategory = UpgradeChecklistItem.Category.PRE_CHECK;
                } else if (h.contains("验证") || h.contains("验收") || h.contains("健康检查")) {
                    inRollback = false;
                    currentCategory = UpgradeChecklistItem.Category.VERIFY;
                } else if (h.contains("步骤") || h.contains("操作") || h.contains("升级") || h.contains("部署")) {
                    inRollback = false;
                    currentCategory = UpgradeChecklistItem.Category.STEP;
                } else {
                    inRollback = false;
                    currentCategory = null;
                }
                continue;
            }

            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;

            if (inRollback) {
                rollback.append(line).append('\n');
                continue;
            }

            if (currentCategory != null) {
                Matcher li = LIST_ITEM_PATTERN.matcher(line);
                if (li.matches()) {
                    String itemText = li.group(1).trim();
                    items.add(new UpgradeChecklistItem(
                            UUID.randomUUID().toString(), currentCategory, itemText, "", false, ""));
                } else if (!trimmed.startsWith(">") && !trimmed.startsWith("|")) {
                    items.add(new UpgradeChecklistItem(
                            UUID.randomUUID().toString(), currentCategory, trimmed, "", false, ""));
                }
            }
        }

        if (items.isEmpty()) {
            items.addAll(defaultFallbackItems());
        }
        return new ExtractedPlan(items, rollback.toString().trim());
    }

    private static void attachCommand(List<UpgradeChecklistItem> items,
                                      UpgradeChecklistItem.Category category,
                                      String cmd) {
        if (!items.isEmpty()) {
            UpgradeChecklistItem last = items.get(items.size() - 1);
            if (last.category() == category && last.command().isBlank()) {
                items.set(items.size() - 1, new UpgradeChecklistItem(
                        last.id(), last.category(), last.title(), cmd, last.checked(), last.actualResult()));
                return;
            }
        }
        String defaultTitle = switch (category) {
            case PRE_CHECK -> "执行前置检查命令（人工核对）";
            case STEP -> "手动执行升级命令";
            case VERIFY -> "执行升级后验证命令";
        };
        items.add(new UpgradeChecklistItem(
                UUID.randomUUID().toString(), category, defaultTitle, cmd, false, ""));
    }

    private static List<UpgradeChecklistItem> defaultFallbackItems() {
        return List.of(
                new UpgradeChecklistItem(UUID.randomUUID().toString(),
                        UpgradeChecklistItem.Category.PRE_CHECK, "核对目标服务器空间、备份旧包并确认维护窗口", "", false, ""),
                new UpgradeChecklistItem(UUID.randomUUID().toString(),
                        UpgradeChecklistItem.Category.STEP, "按手册快照上传新版本包并手动重启服务", "", false, ""),
                new UpgradeChecklistItem(UUID.randomUUID().toString(),
                        UpgradeChecklistItem.Category.VERIFY, "人工检查进程状态、日志与业务健康接口", "", false, "")
        );
    }

    private static boolean isClosingFence(String line, char fenceChar, int minLen) {
        String trimmed = line.trim();
        if (trimmed.length() < minLen) return false;
        for (int i = 0; i < trimmed.length(); i++) {
            if (trimmed.charAt(i) != fenceChar) return false;
        }
        return true;
    }
}
