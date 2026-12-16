package com.greendolphin.snowflake;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** The real JDBC driver against a local server that sends headers and then stops in the body. Nothing talks to Snowflake. */
class StallTest {
    private static final String LOGIN_OK = "{\"success\":true,\"data\":{\"token\":\"t\",\"masterToken\":\"m\",\"validityInSeconds\":3600,"
            + "\"masterValidityInSeconds\":14400,\"parameters\":[{\"name\":\"AUTOCOMMIT\",\"value\":true}],\"sessionId\":1,\"sessionInfo\":{}}}";

    @Test
    void aLoginReplyThatStallsTimesOut() throws Exception {
        check("login-request");
    }

    @Test
    void aQueryReplyThatStallsTimesOut() throws Exception {
        check("query-request");
    }

    private void check(String stallOn) throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger stalledRequests = new AtomicInteger();
        ExecutorService pool = Executors.newCachedThreadPool();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(pool);
        server.createContext("/", ex -> {
            ex.getRequestBody().readAllBytes();
            boolean stall = ex.getRequestURI().getPath().contains(stallOn);
            byte[] ok = (ex.getRequestURI().getPath().contains("login-request") ? LOGIN_OK : "{\"success\":true}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, stall ? 1000 : ok.length);
            if (stall) {
                stalledRequests.incrementAndGet();
                ex.getResponseBody().write('{');
                ex.getResponseBody().flush();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            } else {
                ex.getResponseBody().write(ok);
            }
            ex.close();
        });
        server.start();
        try {
            SnowflakeMetadataClient c = new SnowflakeMetadataClient(new SnowflakeConfig(
                    "jdbc:snowflake://127.0.0.1:" + server.getAddress().getPort() + "/?ssl=off&account=test", "u", "p", null, null, null, null, null));
            c.callTimeout = Duration.ofSeconds(5);
            MetadataException e = assertTimeoutPreemptively(Duration.ofSeconds(30), () ->
                    assertThrows(MetadataException.class, () -> c.run("SHOW TABLES", null)));
            assertEquals(MetadataException.Kind.CONNECTIVITY, e.kind());
            assertTrue(stalledRequests.get() > 0, "the driver never reached the stalled reply");
        } finally {
            release.countDown();
            server.stop(0);
            pool.shutdownNow();
        }
    }
}
