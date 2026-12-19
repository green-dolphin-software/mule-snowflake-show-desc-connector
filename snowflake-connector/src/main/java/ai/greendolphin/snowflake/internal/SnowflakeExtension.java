package ai.greendolphin.snowflake.internal;

import org.mule.sdk.api.annotation.Configurations;
import org.mule.sdk.api.annotation.Extension;
import org.mule.sdk.api.annotation.JavaVersionSupport;
import org.mule.sdk.api.annotation.dsl.xml.Xml;
import org.mule.sdk.api.annotation.error.ErrorTypes;
import org.mule.sdk.api.meta.JavaVersion;

/** Run Snowflake SHOW / DESCRIBE statements from Mule 4, by Green Dolphin Software. */
@JavaVersionSupport({JavaVersion.JAVA_17})
@Xml(prefix = "snowflake-meta")
@Extension(name = "Green Dolphin SHOW-DESC helper for Snowflake")
@Configurations(SnowflakeConfiguration.class)
@ErrorTypes(SnowflakeError.class)
public class SnowflakeExtension {
}
