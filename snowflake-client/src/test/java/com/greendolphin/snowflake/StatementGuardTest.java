package com.greendolphin.snowflake;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class StatementGuardTest {
    @Test
    void acceptsShowDescDescribeAndStripsTrailingSemicolon() {
        assertEquals("show tables in database MYDB", StatementGuard.check("  show tables in database MYDB ; "));
        assertEquals("desc table t1", StatementGuard.check("desc table t1"));
        assertEquals("DESCRIBE VIEW v", StatementGuard.check("-- note\nDESCRIBE VIEW v"));
        assertEquals("SHOW EXTERNAL TABLES IN DATABASE x", StatementGuard.check("/* c */ SHOW EXTERNAL TABLES IN DATABASE x"));
    }

    @Test
    void rejectsEverythingElse() {
        for (String bad : new String[]{"", "  ", null, "SELECT 1", "DROP TABLE t", "INSERT INTO t VALUES (1)",
                "SHOW TABLES; DROP TABLE t", "SHOW TABLES -- x", "SHOW TABLES /* x */", "CALL p()", "USE ROLE ACCOUNTADMIN"}) {
            MetadataException e = assertThrows(MetadataException.class, () -> StatementGuard.check(bad), String.valueOf(bad));
            assertEquals(MetadataException.Kind.REJECTED, e.kind());
        }
    }

    @Test
    void semicolonInsideQuotesIsFine() {
        assertEquals("SHOW TABLES LIKE 'a;b'", StatementGuard.check("SHOW TABLES LIKE 'a;b'"));
    }

    @Test
    void rejectsStatementsChainedWithThePipeOperator() {
        for (String bad : new String[]{"SHOW TABLES ->> DROP TABLE t", "SHOW TABLES->>DROP TABLE t",
                "DESC TABLE t ->> INSERT INTO x SELECT * FROM $1", "SHOW TABLES LIKE 'a' ->> DELETE FROM t",
                "SHOW TABLES LIKE 'a\\'' ->> DROP TABLE t", "SHOW TABLES LIKE '\\'' ->> DROP TABLE t --'",
                "SHOW TABLES LIKE 'a'' ->> DROP TABLE t", "SHOW TABLES LIKE \"a ->> DROP TABLE t",
                "SHOW TABLES LIKE $$a$$", "SHOW TABLES // x", "SHOW TABLES -\n->> DROP TABLE t"}) {
            MetadataException e = assertThrows(MetadataException.class, () -> StatementGuard.check(bad), bad);
            assertEquals(MetadataException.Kind.REJECTED, e.kind());
        }
    }

    @Test
    void quotedTextMayHoldAnything() {
        for (String ok : new String[]{"SHOW TABLES LIKE 'a->>b'", "SHOW TABLES LIKE 'a--b'", "DESC TABLE \"My ->> Table\"",
                "SHOW TABLES LIKE 'it\\'s'", "SHOW TABLES LIKE 'it''s'", "SHOW GRANTS TO ROLE \"A\"\"B\"",
                "DESC PROCEDURE db.s.p(NUMBER, VARCHAR)", "SHOW TERSE TABLES LIKE 'A%' IN SCHEMA d.s STARTS WITH 'X' LIMIT 5"}) {
            assertEquals(ok, StatementGuard.check(ok));
        }
    }
}
