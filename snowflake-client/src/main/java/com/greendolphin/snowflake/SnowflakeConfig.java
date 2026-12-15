package com.greendolphin.snowflake;

/** Connection settings. Either {@code privateKeyPem} (PKCS8, unencrypted) or {@code password}. */
public record SnowflakeConfig(String jdbcUrl, String user, String password, String privateKeyPem,
                              String role, String warehouse, String database, String schema) {

    /** @param account account identifier such as ORG-ACCOUNT; builds the standard JDBC URL. */
    public static String urlForAccount(String account) {
        return "jdbc:snowflake://" + account.toLowerCase() + ".snowflakecomputing.com";
    }
}
