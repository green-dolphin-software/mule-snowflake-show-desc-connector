package com.greendolphin.snowflake;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The real JDBC driver against a local server that stops answering, drips, or answers slowly. Nothing talks to Snowflake.
 * Every failing case also checks that no connection and no thread of the call is left and that nothing was sent again.
 */
class StallTest {
    private static final String LOGIN_OK = "{\"success\":true,\"data\":{\"token\":\"t\",\"masterToken\":\"m\",\"validityInSeconds\":3600,"
            + "\"masterValidityInSeconds\":14400,\"parameters\":[{\"name\":\"AUTOCOMMIT\",\"value\":true}],\"sessionId\":1,\"sessionInfo\":{}}}";

    enum Mode { STALL_LOGIN, STALL_QUERY, STALL_ROWS, DRIP, SLOW_OK, OK, SQL_ERROR }

    private volatile Mode mode;
    private ServerSocket server;
    private final Set<Socket> open = ConcurrentHashMap.newKeySet();
    private final List<String> paths = new CopyOnWriteArrayList<>();

    @BeforeEach
    void start() throws IOException {
        server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(() -> {
            while (!server.isClosed()) {
                try {
                    Socket s = server.accept();
                    open.add(s);
                    Thread h = new Thread(() -> serve(s));
                    h.setDaemon(true);
                    h.start();
                } catch (IOException e) {
                    return;
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    @AfterEach
    void stop() throws IOException {
        server.close();
        for (Socket s : open) s.close();
    }

    @Test
    void aLoginReplyThatStallsTimesOut() throws Exception {
        failsCleanly(Mode.STALL_LOGIN, "login-request");
    }

    @Test
    void aQueryReplyThatStallsTimesOutAndIsNotSentAgain() throws Exception {
        failsCleanly(Mode.STALL_QUERY, "query-request");
    }

    @Test
    void aStallBetweenRowsTimesOut() throws Exception {
        failsCleanly(Mode.STALL_ROWS, "/chunk");
    }

    @Test
    void aReplyThatDripsSlowlyTimesOut() throws Exception {
        failsCleanly(Mode.DRIP, "query-request");
    }

    @Test
    void aSlowQueryInsideTheLimitSucceeds() throws Exception {
        mode = Mode.SLOW_OK;
        String out = client(Duration.ofSeconds(40)).run("SHOW TABLES", null);
        assertEquals("[{\"name\":\"a\"},{\"name\":\"b\"}]", out);
        assertNothingLeft();
    }

    @Test
    void aLimitOfZeroConnectsLikeVersion012() throws Exception {
        mode = Mode.SLOW_OK;
        assertEquals("[{\"name\":\"a\"},{\"name\":\"b\"}]", client(Duration.ZERO).run("SHOW TABLES", null));
        String query = paths.stream().filter(p -> p.contains("query-request")).findFirst().orElseThrow();
        assertTrue(query.startsWith("/"), "the request should arrive directly, not in proxy form: " + query);
    }

    @Test
    void theLimitHasAMaximumAndTheErrorSaysHowToRaiseIt() {
        assertThrows(MetadataException.class, () -> client(Duration.ofSeconds(1801)));
        assertThrows(MetadataException.class, () -> client(Duration.ofSeconds(-1)));
        client(Duration.ofSeconds(1800));
        mode = Mode.STALL_QUERY;
        MetadataException e = assertThrows(MetadataException.class, () -> client(Duration.ofSeconds(4)).run("SHOW TABLES", null));
        assertTrue(e.getMessage().contains("time limit was reached") && e.getMessage().contains("raise timeoutSeconds"), e.getMessage());
    }

    @Test
    void manyStalledCallsInARowDoNotPileUp() throws Exception {
        assertNothingLeft();
        mode = Mode.STALL_QUERY;
        SnowflakeMetadataClient c = client(Duration.ofSeconds(3));
        int most = 0;
        for (int i = 0; i < 40; i++) {
            MetadataException e = assertThrows(MetadataException.class, () -> c.run("SHOW TABLES", null));
            assertEquals(MetadataException.Kind.CONNECTIVITY, e.kind(), e.getMessage());
            int alive = (int) Thread.getAllStackTraces().keySet().stream()
                    .filter(t -> t.isAlive() && t.getName().equals("snowflake-show-desc-call")).count();
            most = Math.max(most, alive);
        }
        System.out.println("most call threads alive during 40 stalled calls: " + most);
        assertTrue(most <= SnowflakeMetadataClient.MAX_CALLS, "call threads alive: " + most);
        assertTrue(count("query-request") <= 40, "a query was sent again: " + count("query-request"));
        assertNothingLeft();
        assertEquals(SnowflakeMetadataClient.MAX_CALLS, SnowflakeMetadataClient.SLOTS.availablePermits());
    }

    @Test
    void whenEverySlotIsTakenACallFailsAtTheLimitAndSendsNothing() throws Exception {
        assertNothingLeft();
        mode = Mode.SLOW_OK;
        SnowflakeMetadataClient.SLOTS.acquire(SnowflakeMetadataClient.MAX_CALLS);
        try {
            MetadataException e = assertThrows(MetadataException.class, () -> client(Duration.ofSeconds(2)).run("SHOW TABLES", null));
            assertEquals(MetadataException.Kind.CONNECTIVITY, e.kind());
            assertTrue(e.getMessage().contains("Nothing was sent"), e.getMessage());
            assertTrue(paths.isEmpty(), paths.toString());
        } finally {
            SnowflakeMetadataClient.SLOTS.release(SnowflakeMetadataClient.MAX_CALLS);
        }
    }

    @Test
    void callsInARowAreNotSlowedDownByTheCallBefore() throws Exception {
        mode = Mode.OK;
        SnowflakeMetadataClient c = client(Duration.ofSeconds(30));
        c.run("SHOW TABLES", null);
        long[] ms = new long[8];
        for (int i = 0; i < ms.length; i++) {
            long t0 = System.nanoTime();
            assertEquals("[{\"name\":\"a\"},{\"name\":\"b\"}]", c.run("SHOW TABLES", null));
            ms[i] = (System.nanoTime() - t0) / 1_000_000;
        }
        System.out.println("calls in a row, ms: " + java.util.Arrays.toString(ms));
        java.util.Arrays.sort(ms);
        assertTrue(ms[ms.length / 2] < 700, "median call took " + ms[ms.length / 2] + " ms");
    }

    @Test
    void failedCallsLeaveNoDriverThreadsBehind() throws Exception {
        mode = Mode.SQL_ERROR;
        SnowflakeMetadataClient c = client(Duration.ofSeconds(20));
        for (int i = 0; i < 300; i++) {
            MetadataException e = assertThrows(MetadataException.class, () -> c.run("DESC TABLE missing", null));
            assertEquals(MetadataException.Kind.SQL, e.kind(), e.getMessage());
        }
        assertEvictorsGone("300 failed DESC calls");
    }

    @Test
    void timedOutCallsLeaveNoDriverThreadsBehind() throws Exception {
        mode = Mode.STALL_QUERY;
        SnowflakeMetadataClient c = client(Duration.ofSeconds(2));
        for (int i = 0; i < 12; i++) assertThrows(MetadataException.class, () -> c.run("SHOW TABLES", null));
        assertNothingLeft();
        assertEvictorsGone("12 timed out calls");
    }

    private void assertEvictorsGone(String after) throws InterruptedException {
        long end = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        long n;
        do {
            n = Thread.getAllStackTraces().keySet().stream().filter(t -> t.isAlive() && t.getName().contains("Connection evictor")).count();
            if (n <= 2) break;
            Thread.sleep(300);
        } while (System.nanoTime() < end);
        System.out.println("driver evictor threads after " + after + ": " + n);
        assertTrue(n <= 2, "driver evictor threads left after " + after + ": " + n);
    }

    @Test
    void aServerThatIsNotThereIsConnectivity() throws Exception {
        int dead;
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            dead = s.getLocalPort();
        }
        SnowflakeMetadataClient c = new SnowflakeMetadataClient(new SnowflakeConfig("jdbc:snowflake://127.0.0.1:" + dead + "/?ssl=off&account=test",
                "u", "p", null, null, null, null, null), Duration.ofSeconds(25));
        MetadataException e = assertThrows(MetadataException.class, () -> c.run("SHOW TABLES", null));
        assertEquals(MetadataException.Kind.CONNECTIVITY, e.kind(), e.getMessage());
    }

    @Test
    void anAccountThatCouldChangeTheUrlIsRefused() {
        for (String bad : new String[]{null, "", " ", "evil.example/", "evil.example/?x=", "a?b", "a&useProxy=false", "a#b", "user@evil.example", "evil.example:8080", "a b", "a\nb", "a%2fb", "evil.com\\x", "a/b", "a//b", "@", "#", "?", "acct:443", "acct@evil.com", "acct#.evil.com", "acct?.evil.com", "evil.com/acct", "evil.com\t", " acct", "acct ", "acct.", ".acct", "a..b", "\u00e9vil", "acct\u3002evil\u3002com", "acct\u0000"}) {
            MetadataException e = assertThrows(MetadataException.class, () -> SnowflakeConfig.urlForAccount(bad), String.valueOf(bad));
            assertEquals(MetadataException.Kind.REJECTED, e.kind());
        }
        for (String good : new String[]{"MYORG-MYACCOUNT", "xy12345.eu-central-1", "xy12345.us-east-2.aws", "my_org-acct1"}) {
            assertEquals("jdbc:snowflake://" + good.toLowerCase() + ".snowflakecomputing.com", SnowflakeConfig.urlForAccount(good));
        }
        // Another domain given as the account stays a subdomain of snowflakecomputing.com.
        for (String domain : new String[]{"evil.com", "evil.example.org", "snowflakecomputing.com.evil.net", "localhost", "169.254.169.254"}) {
            assertEquals("jdbc:snowflake://" + domain + ".snowflakecomputing.com", SnowflakeConfig.urlForAccount(domain));
            assertFalse(CallGate.Target.of(SnowflakeConfig.urlForAccount(domain)).allowsTunnel(domain, 443), domain);
        }
        MetadataException e = assertThrows(MetadataException.class, () -> SnowflakeMetadataClient.refusing("bad account").run("SHOW TABLES", null));
        assertEquals(MetadataException.Kind.REJECTED, e.kind());
    }

    @Test
    void roleWarehouseDatabaseAndSchemaCannotAddParameters() throws Exception {
        mode = Mode.STALL_LOGIN;
        String odd = "x&injected=1/?y=#z";
        SnowflakeMetadataClient c = new SnowflakeMetadataClient(new SnowflakeConfig("jdbc:snowflake://127.0.0.1:" + server.getLocalPort() + "/?ssl=off&account=test",
                "u", "p", null, odd, odd, odd, odd), Duration.ofSeconds(4));
        assertThrows(MetadataException.class, () -> c.run("SHOW TABLES", null));
        String login = paths.stream().filter(p -> p.contains("login-request")).findFirst().orElseThrow();
        java.util.Map<String, String> query = new java.util.HashMap<>();
        for (String kv : java.net.URI.create(login).getRawQuery().split("&")) {
            String[] parts = kv.split("=", 2);
            query.put(parts[0], java.net.URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
        }
        assertFalse(query.containsKey("injected"), login);
        assertEquals(odd, query.get("roleName"), login);
        assertEquals(odd, query.get("warehouse"), login);
        assertEquals(odd, query.get("databaseName"), login);
        assertEquals(odd, query.get("schemaName"), login);
    }

    private SnowflakeMetadataClient client(Duration limit) {
        return new SnowflakeMetadataClient(new SnowflakeConfig("jdbc:snowflake://127.0.0.1:" + server.getLocalPort() + "/?ssl=off&account=test",
                "u", "p", null, null, null, null, null), limit);
    }

    private void failsCleanly(Mode m, String stalledPath) throws Exception {
        mode = m;
        SnowflakeMetadataClient c = client(Duration.ofSeconds(8));
        long t0 = System.nanoTime();
        MetadataException e = assertTimeoutPreemptively(Duration.ofSeconds(40), () ->
                assertThrows(MetadataException.class, () -> c.run("SHOW TABLES", null)));
        long seconds = (System.nanoTime() - t0) / 1_000_000_000L;
        assertEquals(MetadataException.Kind.CONNECTIVITY, e.kind(), e.getMessage());
        assertTrue(e.getMessage().contains("within 8 seconds"), e.getMessage());
        assertTrue(seconds >= 7 && seconds < 14, "ended after " + seconds + " s");
        assertEquals(1, count(stalledPath), "requests to the stalled endpoint: " + paths);
        assertNothingLeft();
        int after = paths.size();
        Thread.sleep(5000);
        assertEquals(after, paths.size(), "requests arrived after the limit: " + paths);
    }

    private long count(String part) {
        return paths.stream().filter(p -> p.contains(part)).count();
    }

    private void assertNothingLeft() throws InterruptedException {
        long end = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        List<String> threads;
        do {
            threads = Thread.getAllStackTraces().keySet().stream().filter(Thread::isAlive)
                    .map(Thread::getName).filter(n -> n.startsWith("snowflake-show-desc-")).toList();
            if (threads.isEmpty() && open.isEmpty()) return;
            Thread.sleep(200);
        } while (System.nanoTime() < end);
        fail("left behind: threads " + threads + ", open connections " + open.size());
    }

    private void serve(Socket s) {
        try (s) {
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            while (true) {
                ByteArrayOutputStream head = new ByteArrayOutputStream();
                int matched = 0;
                while (matched < 4) {
                    int c = in.read();
                    if (c < 0) return;
                    head.write(c);
                    matched = c == "\r\n\r\n".charAt(matched) ? matched + 1 : c == '\r' ? 1 : 0;
                }
                String h = head.toString(StandardCharsets.ISO_8859_1);
                for (String line : h.split("\r\n")) {
                    if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) in.readNBytes(Integer.parseInt(line.substring(15).trim()));
                }
                String path = h.split(" ")[1];
                paths.add(path);
                boolean login = path.contains("login-request"), query = path.contains("query-request"), chunk = path.contains("/chunk");
                if ((mode == Mode.STALL_LOGIN && login) || (mode == Mode.STALL_QUERY && query) || chunk) {
                    reply(out, 1000, "{");
                    while (in.read() >= 0) { /* wait for the client to close */ }
                    return;
                }
                if (mode == Mode.DRIP && query) {
                    reply(out, 100000, "{");
                    while (true) {
                        Thread.sleep(300);
                        out.write(' ');
                        out.flush();
                    }
                }
                String body = login ? LOGIN_OK : "{\"success\":true}";
                if (query && mode == Mode.SQL_ERROR) {
                    body = "{\"success\":false,\"code\":\"002003\",\"message\":\"no\",\"data\":{\"sqlState\":\"42S02\",\"errorCode\":\"002003\",\"queryId\":\"q\"}}";
                } else if (query) {
                    if (mode == Mode.SLOW_OK) Thread.sleep(12_000);
                    String chunks = mode == Mode.STALL_ROWS
                            ? ",\"total\":4,\"qrmk\":\"k\",\"chunkHeaders\":{},\"chunks\":[{\"url\":\"http://127.0.0.1:" + server.getLocalPort() + "/chunk\",\"rowCount\":2,\"uncompressedSize\":20}]"
                            : ",\"total\":2";
                    body = "{\"success\":true,\"data\":{\"queryId\":\"q1\",\"rowtype\":[{\"name\":\"name\",\"type\":\"text\",\"nullable\":true,\"length\":10,\"byteLength\":40}],"
                            + "\"rowset\":[[\"a\"],[\"b\"]],\"returned\":2,\"parameters\":[{\"name\":\"CLIENT_PREFETCH_THREADS\",\"value\":1},{\"name\":\"CLIENT_MEMORY_LIMIT\",\"value\":1536},{\"name\":\"CLIENT_RESULT_CHUNK_SIZE\",\"value\":160}],\"queryResultFormat\":\"json\",\"statementTypeId\":4096" + chunks + "}}";
                }
                reply(out, body.getBytes(StandardCharsets.UTF_8).length, body);
            }
        } catch (IOException | InterruptedException e) {
            // the client closed the connection
        } finally {
            open.remove(s);
        }
    }

    private void reply(OutputStream out, int length, String start) throws IOException {
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + length + "\r\n\r\n" + start).getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
}
