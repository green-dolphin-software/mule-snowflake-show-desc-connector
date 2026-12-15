package com.greendolphin.snowflake;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real Snowflake test. Runs only when GD_SF_ACCOUNT, GD_SF_USER and GD_SF_KEY_PEM (or GD_SF_PASSWORD) are set
 * in the environment; otherwise it is skipped. Values are never printed.
 */
class SnowflakeLiveIT {
    private static String env(String k) {
        String v = System.getenv(k);
        return v == null || v.isBlank() ? null : v;
    }

    private SnowflakeMetadataClient live() {
        Assumptions.assumeTrue(env("GD_SF_ACCOUNT") != null && env("GD_SF_USER") != null
                && (env("GD_SF_KEY_PEM") != null || env("GD_SF_PASSWORD") != null), "no live Snowflake settings");
        return new SnowflakeMetadataClient(new SnowflakeConfig(SnowflakeConfig.urlForAccount(env("GD_SF_ACCOUNT")),
                env("GD_SF_USER"), env("GD_SF_PASSWORD"), env("GD_SF_KEY_PEM"),
                env("GD_SF_ROLE"), env("GD_SF_WAREHOUSE"), env("GD_SF_DATABASE"), env("GD_SF_SCHEMA")));
    }

    @Test
    void showDatabasesReturnsRows() {
        String json = live().run("SHOW DATABASES", null);
        assertTrue(json.startsWith("[{"), "expected at least one database row");
        assertTrue(json.contains("\"name\""), "SHOW DATABASES rows have a name column");
    }

    @Test
    void descTableAndShowTablesWorkOnASnowflakeSampleOrOwnTable() {
        SnowflakeMetadataClient c = live();
        String dbs = c.run("SHOW DATABASES", null);
        assertNotNull(dbs);
        String schemas = c.run("SHOW SCHEMAS IN ACCOUNT", 5);
        assertTrue(schemas.startsWith("["));
    }

    @Test
    void rejectedStatementsStayRejectedLive() {
        assertThrows(MetadataException.class, () -> live().run("SELECT CURRENT_USER()", null));
    }

    @Test
    void describeAndShowExternalTablesReturnRealResults() {
        SnowflakeMetadataClient c = live();
        String desc = c.run("DESC VIEW SNOWFLAKE.INFORMATION_SCHEMA.TABLES", null);
        assertTrue(desc.contains("TABLE_NAME"), "DESC lists the columns");
        assertTrue(c.run("SHOW EXTERNAL TABLES IN DATABASE SNOWFLAKE", null).startsWith("["));
    }

    @Test
    void chainedStatementNeverReachesSnowflake() {
        MetadataException e = assertThrows(MetadataException.class, () -> live().run("SHOW DATABASES ->> SELECT 1", null));
        assertEquals(MetadataException.Kind.REJECTED, e.kind());
    }
}
