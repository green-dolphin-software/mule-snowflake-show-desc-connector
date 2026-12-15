package ai.greendolphin.snowflake.internal;

import org.mule.sdk.api.error.ErrorTypeDefinition;

import java.util.Optional;

/** SNOWFLAKE-META:REJECTED, AUTH, SQL, CONNECTIVITY. */
public enum SnowflakeError implements ErrorTypeDefinition<SnowflakeError> {
    REJECTED, AUTH, SQL, CONNECTIVITY;

    @Override
    public Optional<ErrorTypeDefinition<? extends Enum<?>>> getParent() {
        return Optional.empty();
    }
}
