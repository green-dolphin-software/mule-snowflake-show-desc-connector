package com.greendolphin.snowflake;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.*;

/** Unit tests on an in-memory H2 database (it understands SHOW TABLES); no Snowflake involved. */
class SnowflakeMetadataClientTest {

    private SnowflakeMetadataClient client(String name) {
        return new SnowflakeMetadataClient(() -> {
            Connection c = DriverManager.getConnection("jdbc:h2:mem:" + name + ";DB_CLOSE_DELAY=-1");
            try (Statement s = c.createStatement()) {
                s.execute("CREATE TABLE IF NOT EXISTS ORDERS (ID INT, NOTE VARCHAR(20))");
            }
            return c;
        });
    }

    @Test
    void showReturnsRowsAsJsonObjects() {
        String json = client("t1").run("SHOW TABLES", null);
        assertTrue(json.startsWith("["), json);
        assertTrue(json.contains("ORDERS"), json);
        assertTrue(json.contains("\"TABLE_NAME\""), json);
    }

    @Test
    void maxRowsIsApplied() {
        SnowflakeMetadataClient c = client("t2");
        String json = c.run("SHOW COLUMNS FROM ORDERS", 1);
        assertEquals(1, json.split("\\},\\{").length, json);
    }

    @Test
    void nonMetadataStatementNeverReachesTheDatabase() {
        SnowflakeMetadataClient c = new SnowflakeMetadataClient(() -> {
            throw new AssertionError("must not connect");
        });
        assertThrows(MetadataException.class, () -> c.run("DROP TABLE ORDERS", null));
    }

    @Test
    void sqlErrorMessageHasNoServerText() {
        SnowflakeMetadataClient c = new SnowflakeMetadataClient(() -> DriverManager.getConnection("jdbc:h2:mem:t4"));
        MetadataException e = assertThrows(MetadataException.class, () -> c.run("SHOW TABLES IN NOPE_SCHEMA_XYZ.FOO.BAR", null));
        assertTrue(e.getMessage().startsWith("Snowflake error code"), e.getMessage());
        assertFalse(e.getMessage().toLowerCase().contains("nope_schema"));
    }

    @Test
    void badKeyIsAnAuthErrorWithoutEchoingTheKey() {
        MetadataException e = assertThrows(MetadataException.class,
                () -> SnowflakeMetadataClient.parsePrivateKey("-----BEGIN PRIVATE KEY-----\nTEST-NOT-A-KEY\n-----END PRIVATE KEY-----"));
        assertEquals(MetadataException.Kind.AUTH, e.kind());
        assertFalse(e.getMessage().contains("TEST-NOT-A-KEY"));
    }
}
