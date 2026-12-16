package com.greendolphin.snowflake;

/** Connection settings. Either {@code privateKeyPem} (PKCS8, unencrypted) or {@code password}. */
public record SnowflakeConfig(String jdbcUrl, String user, String password, String privateKeyPem,
                              String role, String warehouse, String database, String schema) {

    /** @param account account identifier such as ORG-ACCOUNT; builds the standard JDBC URL. */
    public static String urlForAccount(String account) {
        // The account becomes part of the URL: a slash, ? or & could change the host or add driver settings.
        if (account == null || !account.matches("[A-Za-z0-9_-]+(\\.[A-Za-z0-9_-]+)*")) {
            throw new MetadataException(MetadataException.Kind.REJECTED, "The account identifier may only contain letters, digits, dot, hyphen and underscore, for example MYORG-MYACCOUNT");
        }
        return "jdbc:snowflake://" + account.toLowerCase(java.util.Locale.ROOT) + ".snowflakecomputing.com";
    }
}
