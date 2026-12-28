package com.xnfu.mc_dev_bridge.logging;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Best-effort filtering of common credentials in plain text, JSON, URLs and launch arguments. */
public final class LogRedactor {
    private static final String KEY = "(?:(?:access|refresh|client|auth|bearer|id|session)?[-_]?token"
            + "|password|passwd|pwd|(?:client[-_]?)?secret|api[-_]?key|session[-_]?id)";
    private static final String ASSIGN = "[\"']?\\h*+[:=]\\h*+";
    private static final Pattern PREFIX = Pattern.compile(
            "(?i)(?<![a-z0-9_])(?:"
                    + KEY + ASSIGN
                    + "|authorization" + ASSIGN + "(?:(?:bearer|basic)\\h++)?"
                    + "|--" + KEY + "(?:\\h++|,\\h*+)"
                    + "|bearer\\h++)");
    private static final String MASK = "[REDACTED]";

    private LogRedactor() {}

    /** Preserves null and imposes no length limit. Never emit raw values to report a match. */
    public static String redact(String text) {
        if (text == null || !mayContainCredential(text)) return text;
        Matcher matcher = PREFIX.matcher(text);
        StringBuilder result = null;
        int copied = 0;
        while (matcher.find(copied)) {
            int start = matcher.end();
            if (start == text.length()) break;
            char quote = text.charAt(start);
            int end;
            if (quote == '"' || quote == '\'') {
                end = quotedEnd(text, ++start, quote);
            } else if (text.startsWith(MASK, start)) {
                end = start + MASK.length();
            } else {
                end = start;
                while (end < text.length() && !Character.isWhitespace(text.charAt(end))
                        && ",;&\"')]}<>".indexOf(text.charAt(end)) < 0) end++;
            }
            if (result == null) result = new StringBuilder(text.length());
            result.append(text, copied, start).append(MASK);
            copied = end;
        }
        return result == null ? text : result.append(text, copied, text.length()).toString();
    }

    private static int quotedEnd(String text, int start, char quote) {
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == quote) return i;
            if (c == '\\') i++;
        }
        return text.length();
    }

    // Avoid allocating a Matcher for ordinary events, including namespaced resource locations.
    private static boolean mayContainCredential(String text) {
        for (int i = 0; i < text.length(); i++) {
            boolean found = switch (text.charAt(i)) {
                case 't', 'T' -> text.regionMatches(true, i, "token", 0, 5);
                case 'p', 'P' -> text.regionMatches(true, i, "pass", 0, 4)
                        || text.regionMatches(true, i, "pwd", 0, 3);
                case 's', 'S' -> text.regionMatches(true, i, "sec", 0, 3)
                        || text.regionMatches(true, i, "session", 0, 7);
                case 'a', 'A' -> text.regionMatches(true, i, "auth", 0, 4)
                        || text.regionMatches(true, i, "api", 0, 3);
                case 'b', 'B' -> text.regionMatches(true, i, "bearer", 0, 6);
                default -> false;
            };
            if (found) return true;
        }
        return false;
    }
}
