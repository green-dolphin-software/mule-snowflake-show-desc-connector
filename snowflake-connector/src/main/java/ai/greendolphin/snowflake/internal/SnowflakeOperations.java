package ai.greendolphin.snowflake.internal;

import com.greendolphin.snowflake.MetadataException;
import org.mule.sdk.api.annotation.error.Throws;
import org.mule.sdk.api.annotation.param.Connection;
import org.mule.sdk.api.annotation.param.MediaType;
import org.mule.sdk.api.annotation.param.Optional;
import org.mule.sdk.api.annotation.param.display.DisplayName;
import org.mule.sdk.api.exception.ModuleException;

import java.util.function.Supplier;

/** Read-only metadata operations; each returns the rows as a JSON array. */
public class SnowflakeOperations {

    @DisplayName("Show")
    @Throws(SnowflakeErrors.class)
    @MediaType(MediaType.APPLICATION_JSON)
    public String show(@Connection SnowflakeConnection c, String objects, @Optional Integer maxRows) {
        return call(() -> c.client().run("SHOW " + objects, maxRows));
    }

    @DisplayName("Describe")
    @Throws(SnowflakeErrors.class)
    @MediaType(MediaType.APPLICATION_JSON)
    public String describe(@Connection SnowflakeConnection c, String objectType, String name, @Optional Integer maxRows) {
        return call(() -> c.client().run("DESC " + objectType + " " + name, maxRows));
    }

    @DisplayName("Run metadata statement")
    @Throws(SnowflakeErrors.class)
    @MediaType(MediaType.APPLICATION_JSON)
    public String runMetadataStatement(@Connection SnowflakeConnection c, String statement, @Optional Integer maxRows) {
        return call(() -> c.client().run(statement, maxRows));
    }

    private static String call(Supplier<String> op) {
        try {
            return op.get();
        } catch (MetadataException e) {
            SnowflakeError type;
            switch (e.kind()) {
                case REJECTED: type = SnowflakeError.REJECTED; break;
                case AUTH: type = SnowflakeError.AUTH; break;
                case SQL: type = SnowflakeError.SQL; break;
                default: type = SnowflakeError.CONNECTIVITY;
            }
            throw new ModuleException(e.getMessage(), type, e);
        }
    }
}
