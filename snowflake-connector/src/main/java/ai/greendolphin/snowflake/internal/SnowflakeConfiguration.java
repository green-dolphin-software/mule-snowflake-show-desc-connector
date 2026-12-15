package ai.greendolphin.snowflake.internal;

import org.mule.sdk.api.annotation.Operations;
import org.mule.sdk.api.annotation.connectivity.ConnectionProviders;

/** Global configuration: one Snowflake account plus the operations. */
@Operations(SnowflakeOperations.class)
@ConnectionProviders(SnowflakeConnectionProvider.class)
public class SnowflakeConfiguration {
}
