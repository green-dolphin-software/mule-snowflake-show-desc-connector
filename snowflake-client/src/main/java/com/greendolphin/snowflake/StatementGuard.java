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
        if (!isSinglePlainStatement(s)) {
            throw new MetadataException(MetadataException.Kind.REJECTED,
                    "Use one plain statement: no comments, semicolons, pipes (->>), $$ or unclosed quotes");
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

    /**
     * Allow-list scan. Outside quotes only the characters a SHOW or DESC needs are accepted, so operators that
     * chain statements (";" and the "->>" pipe) or start a comment cannot get through. A backslash escapes the
     * next character inside single quotes, as in Snowflake; a quote that never closes is rejected.
     */
    private static boolean isSinglePlainStatement(String s) {
        char quote = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (quote != 0) {
                if (c == '\\' && quote == '\'') i++;
                else if (c == quote) quote = 0;
                continue;
            }
            if (c == '\'' || c == '"') {
                quote = c;
                continue;
            }
            if (!Character.isLetterOrDigit(c) && !Character.isWhitespace(c) && "_$.,()=@%~/:-*".indexOf(c) < 0) return false;
            if (i > 0) {
                String pair = s.substring(i - 1, i + 1);
                if (pair.equals("--") || pair.equals("//") || pair.equals("/*") || pair.equals("$$")) return false;
            }
        }
        return quote == 0;
    }
}
