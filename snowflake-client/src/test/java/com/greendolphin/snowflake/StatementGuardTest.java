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
}
