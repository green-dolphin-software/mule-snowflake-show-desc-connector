package com.greendolphin.snowflake;

import java.util.Locale;
import java.util.Set;

/** Accepts exactly one SHOW / DESC / DESCRIBE statement. */
public final class StatementGuard {
    private static final Set<String> ALLOWED = Set.of("SHOW", "DESC", "DESCRIBE");

    private StatementGuard() {
    }

    /** Returns the statement without a trailing semicolon, or throws REJECTED. */
    public static String check(String sql) {
        if (sql == null || sql.isBlank()) {
            throw new MetadataException(MetadataException.Kind.REJECTED, "Statement is empty");
        }
        String s = stripLeadingComments(sql).strip();
        while (s.endsWith(";")) s = s.substring(0, s.length() - 1).stripTrailing();
        if (s.isEmpty()) {
            throw new MetadataException(MetadataException.Kind.REJECTED, "Statement is empty");
        }
        String first = s.split("[\\s(]", 2)[0].toUpperCase(Locale.ROOT);
        if (!ALLOWED.contains(first)) {
            throw new MetadataException(MetadataException.Kind.REJECTED,
                    "Only SHOW, DESC and DESCRIBE statements are allowed (got " + first.substring(0, Math.min(first.length(), 12)) + ")");
        }
        if (hasSemicolonOutsideQuotes(s) || s.contains("--") || s.contains("/*")) {
            throw new MetadataException(MetadataException.Kind.REJECTED, "Use one statement without comments or semicolons");
        }
        return s;
    }

    private static String stripLeadingComments(String s) {
        String t = s.stripLeading();
        while (t.startsWith("--") || t.startsWith("/*")) {
            if (t.startsWith("--")) {
                int nl = t.indexOf('\n');
                t = nl < 0 ? "" : t.substring(nl + 1).stripLeading();
            } else {
                int end = t.indexOf("*/");
                t = end < 0 ? "" : t.substring(end + 2).stripLeading();
            }
        }
        return t;
    }

    private static boolean hasSemicolonOutsideQuotes(String s) {
        char q = 0;
        for (char c : s.toCharArray()) {
            if (q != 0) { if (c == q) q = 0; }
            else if (c == '\'' || c == '"') q = c;
            else if (c == ';') return true;
        }
        return false;
    }
}
