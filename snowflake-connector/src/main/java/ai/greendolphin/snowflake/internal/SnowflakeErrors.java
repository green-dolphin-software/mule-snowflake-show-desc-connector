package ai.greendolphin.snowflake.internal;

import org.mule.sdk.api.annotation.error.ErrorTypeProvider;
import org.mule.sdk.api.error.ErrorTypeDefinition;

import java.util.HashSet;
import java.util.Set;

/** Errors every operation can raise. */
public class SnowflakeErrors implements ErrorTypeProvider {
    @Override
    public Set<ErrorTypeDefinition> getErrorTypes() {
        Set<ErrorTypeDefinition> s = new HashSet<>();
        for (SnowflakeError e : SnowflakeError.values()) s.add(e);
        return s;
    }
}
