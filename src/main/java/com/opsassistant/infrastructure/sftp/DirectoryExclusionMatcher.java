package com.opsassistant.infrastructure.sftp;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Matches file/directory names or relative POSIX paths against user-configurable exclusion rules
 * (directory names and wildcard globs such as ".git", "node_modules", "__pycache__", "*.log").
 */
public class DirectoryExclusionMatcher {
    public static final List<String> DEFAULT_RULES = List.of(".git", "node_modules", "__pycache__", "*.log");

    private record CompiledRule(String raw, Pattern regex, boolean matchFullRelPath) {}

    private final List<String> rules;
    private final List<CompiledRule> compiled;

    public DirectoryExclusionMatcher(List<String> rules) {
        List<String> cleaned = new ArrayList<>();
        List<CompiledRule> comp = new ArrayList<>();
        if (rules != null) {
            for (String raw : rules) {
                if (raw == null) continue;
                String r = raw.trim().replace('\\', '/');
                while (r.endsWith("/")) {
                    r = r.substring(0, r.length() - 1);
                }
                if (r.isEmpty()) continue;
                cleaned.add(r);
                boolean fullPath = r.contains("/");
                comp.add(new CompiledRule(r, globToRegex(r), fullPath));
            }
        }
        this.rules = List.copyOf(cleaned);
        this.compiled = List.copyOf(comp);
    }

    public static DirectoryExclusionMatcher defaultMatcher() {
        return new DirectoryExclusionMatcher(DEFAULT_RULES);
    }

    public static List<String> parseRulesText(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String token : text.split("[,，;；\\r\\n]+")) {
            String t = token.trim();
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return out;
    }

    public static String formatRulesText(List<String> rules) {
        if (rules == null || rules.isEmpty()) return "";
        return String.join(", ", rules);
    }

    public List<String> getRules() {
        return rules;
    }

    public boolean isExcluded(String fileName, String relativePosixPath) {
        if (compiled.isEmpty()) return false;
        String nameLower = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        String relLower = relativePosixPath == null ? "" : relativePosixPath.replace('\\', '/').toLowerCase(Locale.ROOT);
        for (CompiledRule cr : compiled) {
            if (cr.matchFullRelPath) {
                if (cr.regex.matcher(relLower).matches()) {
                    return true;
                }
            } else {
                if (cr.regex.matcher(nameLower).matches()) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Pattern globToRegex(String glob) {
        String lower = glob.toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder("^");
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            switch (c) {
                case '*' -> sb.append(".*");
                case '?' -> sb.append('.');
                case '.', '(', ')', '+', '|', '^', '$', '@', '%', '[', ']', '{', '}', '\\' -> sb.append('\\').append(c);
                default -> sb.append(c);
            }
        }
        sb.append('$');
        return Pattern.compile(sb.toString());
    }
}
