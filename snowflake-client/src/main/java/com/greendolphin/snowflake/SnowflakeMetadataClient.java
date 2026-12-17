package com.greendolphin.snowflake;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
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
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Runs one SHOW / DESC / DESCRIBE statement and returns the rows as JSON.
 * By Green Dolphin Software.
 */
public class SnowflakeMetadataClient {
    private static final ObjectMapper JSON = new ObjectMapper();
    public static final int DEFAULT_MAX_ROWS = 10_000;

    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(60);
    public static final Duration MAX_TIMEOUT = Duration.ofMinutes(30);

    /**
     * Most calls that can have a thread at the same time, counting calls that hit their limit and are still shutting
     * down. A slot is freed only when the call's thread has ended, so stalled calls cannot pile up.
     */
    static final int MAX_CALLS = 16;
    static final Semaphore SLOTS = new Semaphore(MAX_CALLS, true);
    private String refusal;

    /** A client for a connection whose settings were refused: every call fails with that reason and nothing is sent. */
    public static SnowflakeMetadataClient refusing(String reason) {
        SnowflakeMetadataClient c = new SnowflakeMetadataClient((ConnectionFactory) () -> {
            throw new SQLException(reason);
        });
        c.refusal = reason;
        return c;
    }

    /** Limit for one call: login (including a warehouse start), statement, reading the rows and the driver's retries. */
    private final Duration callTimeout;

    /** Opens connections; replaced in unit tests. */
    interface ConnectionFactory {
        Connection open() throws SQLException;
    }

    private final SnowflakeConfig cfg;
    private final ConnectionFactory factory;

    public SnowflakeMetadataClient(SnowflakeConfig cfg) {
        this(cfg, DEFAULT_TIMEOUT);
    }

    public SnowflakeMetadataClient(SnowflakeConfig cfg, Duration callTimeout) {
        if (callTimeout == null || (!callTimeout.isZero() && callTimeout.compareTo(Duration.ofSeconds(1)) < 0) || callTimeout.compareTo(MAX_TIMEOUT) > 0) {
            throw new MetadataException(MetadataException.Kind.REJECTED, "timeoutSeconds must be between 1 and " + MAX_TIMEOUT.toSeconds() + ", or 0 to connect without the time limit");
        }
        this.cfg = cfg;
        this.factory = null;
        this.callTimeout = callTimeout;
    }

    SnowflakeMetadataClient(ConnectionFactory factory) {
        this.cfg = null;
        this.factory = factory;
        this.callTimeout = DEFAULT_TIMEOUT;
    }

    /** @return JSON array of row objects keyed by column name. */
    public String run(String statement, Integer maxRows) {
        if (refusal != null) throw new MetadataException(MetadataException.Kind.REJECTED, refusal);
        String sql = StatementGuard.check(statement);
        int limit = maxRows == null ? DEFAULT_MAX_ROWS : Math.max(1, maxRows);
        // No limit: exactly as in 0.1.2. The caller's own thread, the driver's own connection and proxy handling, nothing added.
        if (factory == null && callTimeout.isZero()) return execute(() -> connect(null, false), sql, limit);
        long deadline = System.nanoTime() + callTimeout.toNanos();
        try {
            if (!SLOTS.tryAcquire(callTimeout.toNanos(), TimeUnit.NANOSECONDS)) {
                throw new MetadataException(MetadataException.Kind.CONNECTIVITY, "The time limit of " + callTimeout.toSeconds() + " seconds was reached while waiting: "
                        + MAX_CALLS + " Snowflake calls are already running or shutting down. Nothing was sent");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MetadataException(MetadataException.Kind.CONNECTIVITY, "Snowflake call was interrupted");
        }
        CallGate gate;
        try {
            gate = factory == null ? CallGate.open(CallGate.Target.of(cfg.jdbcUrl())) : null;
        } catch (IOException e) {
            SLOTS.release();
            throw new MetadataException(MetadataException.Kind.CONNECTIVITY, "Could not open a local port for the Snowflake call");
        }
        ConnectionFactory opener = gate == null ? factory : () -> connect(gate, true);
        FutureTask<String> call = new FutureTask<>(() -> {
            try {
                return execute(opener, sql, limit);
            } catch (MetadataException e) {
                if (gate == null || !gate.companyProxyWantsAnotherLogin() || Thread.currentThread().isInterrupted()) throw e;
                // The company proxy wants Digest, NTLM or similar, which only the driver can do. Nothing has reached
                // Snowflake yet, so connect as in 0.1.2. The caller still gets an answer by the time limit.
                return execute(() -> connect(null, true), sql, limit);
            }
        });
        // The slot is released by the thread itself, also when the task was cancelled before it began.
        Thread worker = new Thread(() -> {
            try {
                call.run();
            } finally {
                if (gate != null) gate.release();
                SLOTS.release();
            }
        }, CallGate.THREAD_PREFIX + "call");
        worker.setDaemon(true);
        try {
            worker.start();
        } catch (RuntimeException | Error e) {
            if (gate != null) gate.release();
            SLOTS.release();
            throw e;
        }
        try {
            while (true) {
                long left = deadline - System.nanoTime();
                try {
                    return call.get(Math.min(left, TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS);
                } catch (TimeoutException e) {
                    if (gate != null && gate.companyProxyRefusedLogin()) {
                        stop(call, gate);
                        throw proxyLoginRefused(gate);
                    }
                    if (deadline - System.nanoTime() <= 0) throw e;
                }
            }
        } catch (TimeoutException e) {
            stop(call, gate);
            throw new MetadataException(MetadataException.Kind.CONNECTIVITY, "Snowflake did not finish answering within " + callTimeout.toSeconds() + " seconds (the time limit was reached). If the statement needs longer, raise timeoutSeconds on the connection, up to " + MAX_TIMEOUT.toSeconds());
        } catch (InterruptedException e) {
            stop(call, gate);
            Thread.currentThread().interrupt();
            throw new MetadataException(MetadataException.Kind.CONNECTIVITY, "Snowflake call was interrupted");
        } catch (ExecutionException e) {
            if (gate != null && gate.companyProxyRefusedLogin()) throw proxyLoginRefused(gate);
            if (e.getCause() instanceof RuntimeException) throw (RuntimeException) e.getCause();
            if (e.getCause() instanceof Error) throw (Error) e.getCause();
            throw new MetadataException(MetadataException.Kind.SQL, "Snowflake call failed: " + e.getCause().getClass().getSimpleName());
        }
    }

    private static MetadataException proxyLoginRefused(CallGate gate) {
        String what = gate.companyProxyLoginSent()
                ? "Your HTTP proxy did not accept the proxy user and password. They were tried once, not repeated. Check them."
                : "Your HTTP proxy asked for a login and none was sent: either no proxy user and password are set, or the proxy does not offer Basic.";
        return new MetadataException(MetadataException.Kind.CONNECTIVITY, what + " If the proxy needs something special, timeoutSeconds 0 on the connection connects as in 0.1.2");
    }

    /** Cuts the driver off first, so that nothing it does while unwinding (a retry, for example) can reach Snowflake. */
    private static void stop(FutureTask<String> call, CallGate gate) {
        if (gate != null) gate.close();
        call.cancel(true);
    }

    private String execute(ConnectionFactory opener, String sql, int limit) {
        try (Connection c = opener.open(); Statement st = c.createStatement()) {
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

    private Connection connect(CallGate gate, boolean withLimit) throws SQLException {
        Properties p = new Properties();
        // Only key and password sign-in are offered, so the driver has no use for its AWS / Azure / Google metadata probes.
        // They would go through a company proxy, each with the proxy password. With the limit off, nothing is changed.
        if (withLimit) p.put("disablePlatformDetection", "true");
        p.put("user", cfg.user());
        p.put("application", "GreenDolphinMuleShowDesc");
        if (gate != null) {
            p.put("useProxy", "true");
            p.put("proxyProtocol", "http");
            p.put("proxyHost", "127.0.0.1");
            p.put("proxyPort", String.valueOf(gate.port()));
            p.put("proxyUser", CallGate.USER);
            p.put("proxyPassword", gate.secret());
            String seconds = String.valueOf(Math.max(1, callTimeout.toSeconds()));
            p.put("loginTimeout", seconds);
            p.put("networkTimeout", seconds);
            // Few retries, so that the call's thread unwinds within seconds once the gate is closed.
            p.put("maxHttpRetries", "3");
            p.put("HTTP_CLIENT_SOCKET_TIMEOUT", String.valueOf(callTimeout.toMillis() + 10_000));
        }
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
        // 200015: the driver could not get an HTTP answer at all.
        if (e.getErrorCode() == 200015) return new MetadataException(MetadataException.Kind.CONNECTIVITY, msg, e);
        if (state.startsWith("08") || e.getErrorCode() == 390100 || e.getErrorCode() == 390144) {
            return new MetadataException(state.startsWith("08") && e.getErrorCode() != 390100
                    ? MetadataException.Kind.CONNECTIVITY : MetadataException.Kind.AUTH, msg, e);
        }
        return new MetadataException(MetadataException.Kind.SQL, msg, e);
    }
}
