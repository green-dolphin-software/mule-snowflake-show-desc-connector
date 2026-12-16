package ai.greendolphin.snowflake.internal;

import com.greendolphin.snowflake.MetadataException;
import com.greendolphin.snowflake.SnowflakeConfig;
import com.greendolphin.snowflake.SnowflakeMetadataClient;
import org.mule.sdk.api.annotation.Alias;
import org.mule.sdk.api.annotation.param.Optional;
import org.mule.sdk.api.annotation.param.Parameter;
import org.mule.sdk.api.annotation.param.display.DisplayName;
import org.mule.sdk.api.annotation.param.display.Summary;
import org.mule.sdk.api.annotation.semantics.security.Password;
import org.mule.sdk.api.connectivity.CachedConnectionProvider;
import org.mule.sdk.api.connectivity.ConnectionValidationResult;

/** Key-pair or password connection to one Snowflake account. By Green Dolphin Software. */
@Alias("account")
@DisplayName("Snowflake account")
public class SnowflakeConnectionProvider implements CachedConnectionProvider<SnowflakeConnection> {

    @Parameter
    @DisplayName("Account identifier (ORG-ACCOUNT)")
    private String account;

    @Parameter
    private String user;

    @Parameter
    @Optional
    @Password
    private String password;

    @Parameter
    @Optional
    @Password
    @DisplayName("Private key (PKCS8 PEM)")
    private String privateKeyPem;

    @Parameter @Optional private String role;
    @Parameter @Optional private String warehouse;
    @Parameter @Optional private String database;
    @Parameter @Optional private String schema;

    @Parameter
    @Optional(defaultValue = "60")
    @DisplayName("Time limit (seconds)")
    @Summary("Limit for one operation, including sign-in and a warehouse that has to start. Raise it for a slow SHOW on a large account, up to 1800. 0 connects without a limit, as in 0.1.2.")
    private int timeoutSeconds;

    @Override
    public SnowflakeConnection connect() {
        try {
            return new SnowflakeConnection(new SnowflakeMetadataClient(new SnowflakeConfig(
                    SnowflakeConfig.urlForAccount(account), user, password, privateKeyPem, role, warehouse, database, schema), java.time.Duration.ofSeconds(timeoutSeconds)));
        } catch (MetadataException e) {
            return new SnowflakeConnection(SnowflakeMetadataClient.refusing(e.getMessage()));
        }
    }

    @Override
    public void disconnect(SnowflakeConnection connection) {
        // a JDBC connection is opened and closed per call
    }

    @Override
    public ConnectionValidationResult validate(SnowflakeConnection connection) {
        try {
            connection.client().run("SHOW PARAMETERS LIKE 'TIMEZONE' IN SESSION", 1);
            return ConnectionValidationResult.success();
        } catch (MetadataException e) {
            return ConnectionValidationResult.failure("Snowflake login failed (" + e.kind() + ")", e);
        }
    }
}
