package ai.greendolphin.snowflake.internal;

import com.greendolphin.snowflake.SnowflakeMetadataClient;

/** One configured metadata client. */
public final class SnowflakeConnection {
    private final SnowflakeMetadataClient client;

    public SnowflakeConnection(SnowflakeMetadataClient client) {
        this.client = client;
    }

    public SnowflakeMetadataClient client() {
        return client;
    }
}
