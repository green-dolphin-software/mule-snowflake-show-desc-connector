package com.greendolphin.snowflake;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Runs one SHOW / DESC / DESCRIBE statement and returns the rows as JSON.
 * By Green Dolphin Software.
 */
public class SnowflakeMetadataClient {
    private static final ObjectMapper JSON = new ObjectMapper();
    public static final int DEFAULT_MAX_ROWS = 10_000;

    /** Limit for one call: login, statement and reading the rows. Tests shorten it. */
    Duration callTimeout = Duration.ofSeconds(60);

    /** Opens connections; replaced in unit tests. */
    interface ConnectionFactory {
        Connection open() throws SQLException;
    }

    private final SnowflakeConfig cfg;
    private final ConnectionFactory factory;

    public SnowflakeMetadataClient(SnowflakeConfig cfg) {
        this.cfg = cfg;
        this.factory = this::connect;
    }

    SnowflakeMetadataClient(ConnectionFactory factory) {
        this.cfg = null;
        this.factory = factory;
    }

    /** @return JSON array of row objects keyed by column name. */
    public String run(String statement, Integer maxRows) {
        String sql = StatementGuard.check(statement);
        int limit = maxRows == null ? DEFAULT_MAX_ROWS : Math.max(1, maxRows);
        // A reply that stops halfway can block the JDBC driver, which also retries by itself, so the caller waits here with a deadline.
        FutureTask<String> call = new FutureTask<>(() -> execute(sql, limit));
        Thread worker = new Thread(call, "snowflake-show-desc-call");
        worker.setDaemon(true);
        worker.start();
        try {
            return call.get(callTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            call.cancel(true);
            throw new MetadataException(MetadataException.Kind.CONNECTIVITY, "Snowflake did not finish answering within " + callTimeout.toSeconds() + " seconds");
        } catch (InterruptedException e) {
            call.cancel(true);
            Thread.currentThread().interrupt();
            throw new MetadataException(MetadataException.Kind.CONNECTIVITY, "Snowflake call was interrupted");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException) throw (RuntimeException) e.getCause();
            if (e.getCause() instanceof Error) throw (Error) e.getCause();
            throw new MetadataException(MetadataException.Kind.SQL, "Snowflake call failed: " + e.getCause().getClass().getSimpleName());
        }
    }

    private String execute(String sql, int limit) {
        try (Connection c = factory.open(); Statement st = c.createStatement()) {
            st.setQueryTimeout((int) Math.max(1, callTimeout.toSeconds()));
            st.setMaxRows(limit);
            boolean hasResultSet = st.execute(sql);
            List<Map<String, Object>> rows = new ArrayList<>();
            if (hasResultSet) {
                try (ResultSet rs = st.getResultSet()) {
                    ResultSetMetaData md = rs.getMetaData();
                    int n = md.getColumnCount();
                    while (rs.next()) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        for (int i = 1; i <= n; i++) row.put(md.getColumnLabel(i), value(rs.getObject(i)));
                        rows.add(row);
                    }
                }
            }
            return JSON.writeValueAsString(rows);
        } catch (SQLException e) {
            throw map(e);
        } catch (JsonProcessingException e) {
            throw new MetadataException(MetadataException.Kind.SQL, "Could not serialize the result", e);
        }
    }

    private static Object value(Object o) {
        if (o == null || o instanceof Number || o instanceof Boolean || o instanceof String) return o;
        return o.toString();
    }

    private Connection connect() throws SQLException {
        Properties p = new Properties();
        p.put("user", cfg.user());
        p.put("application", "GreenDolphinMuleShowDesc");
        // So that the driver also gives up, and does not keep retrying in the background after the caller got its error.
        String seconds = String.valueOf(Math.max(1, callTimeout.toSeconds()));
        p.put("loginTimeout", seconds);
        p.put("networkTimeout", seconds);
        p.put("HTTP_CLIENT_SOCKET_TIMEOUT", String.valueOf(callTimeout.toMillis()));
        p.put("maxHttpRetries", "1");
        if (cfg.privateKeyPem() != null && !cfg.privateKeyPem().isBlank()) {
            p.put("privateKey", parsePrivateKey(cfg.privateKeyPem()));
        } else {
            p.put("password", cfg.password() == null ? "" : cfg.password());
        }
        putIf(p, "role", cfg.role());
        putIf(p, "warehouse", cfg.warehouse());
        putIf(p, "db", cfg.database());
        putIf(p, "schema", cfg.schema());
        return DriverManager.getConnection(cfg.jdbcUrl(), p);
    }

    private static void putIf(Properties p, String k, String v) {
        if (v != null && !v.isBlank()) p.put(k, v);
    }

    static PrivateKey parsePrivateKey(String pem) {
        try {
            String b64 = pem.replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(b64)));
        } catch (Exception e) {
            throw new MetadataException(MetadataException.Kind.AUTH, "Private key is not an unencrypted PKCS8 PEM RSA key");
        }
    }

    private static MetadataException map(SQLException e) {
        String state = e.getSQLState() == null ? "" : e.getSQLState();
        // Messages carry only the Snowflake error code, never the server text.
        String msg = "Snowflake error code " + e.getErrorCode() + " (SQLSTATE " + state + ")";
        if (state.startsWith("08") || e.getErrorCode() == 390100 || e.getErrorCode() == 390144) {
            return new MetadataException(state.startsWith("08") && e.getErrorCode() != 390100
                    ? MetadataException.Kind.CONNECTIVITY : MetadataException.Kind.AUTH, msg, e);
        }
        return new MetadataException(MetadataException.Kind.SQL, msg, e);
    }
}
