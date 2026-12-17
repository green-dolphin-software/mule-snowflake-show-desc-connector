package com.greendolphin.snowflake;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;

import static org.junit.jupiter.api.Assertions.*;

/** What the loopback gate will and will not do, and which company proxy it uses. No external network. */
class CallGateTest {
    private CallGate gate;
    private ServerSocket upstream;
    private final AtomicInteger connections = new AtomicInteger();
    private final ByteArrayOutputStream received = new ByteArrayOutputStream();

    @AfterEach
    void stop() throws IOException {
        if (gate != null) gate.close();
        if (upstream != null) upstream.close();
    }

    /** A plain TCP server standing in for the configured Snowflake host; records what reaches it. */
    private void plainUpstream() throws IOException {
        upstream = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(() -> {
            while (!upstream.isClosed()) {
                try (Socket s = upstream.accept()) {
                    connections.incrementAndGet();
                    s.setSoTimeout(3000);
                    InputStream in = s.getInputStream();
                    int c;
                    while ((c = in.read()) >= 0) {
                        synchronized (received) {
                            received.write(c);
                        }
                    }
                } catch (IOException e) {
                    // closed or idle
                }
            }
        });
        t.setDaemon(true);
        t.start();
        gate = CallGate.open(new CallGate.Target("127.0.0.1", upstream.getLocalPort(), false));
    }

    private String auth(String secret) {
        return "Proxy-Authorization: Basic " + Base64.getEncoder().encodeToString(("gate:" + secret).getBytes(StandardCharsets.UTF_8)) + "\r\n";
    }

    private static String head(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        int c;
        while (!b.toString().endsWith("\r\n\r\n") && (c = in.read()) >= 0) b.append((char) c);
        return b.toString();
    }

    private String ask(String requestLine, String extraHeaders) throws IOException {
        try (Socket s = new Socket("127.0.0.1", gate.port())) {
            s.setSoTimeout(5000);
            s.getOutputStream().write((requestLine + "\r\n" + extraHeaders + "\r\n").getBytes(StandardCharsets.US_ASCII));
            return head(s.getInputStream()).split("\r\n", 2)[0];
        }
    }

    @Test
    void listensOnLoopbackOnly() throws Exception {
        plainUpstream();
        assertTrue(gate.address().isLoopbackAddress());
        assertEquals("127.0.0.1", gate.address().getHostAddress());
        for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (!nic.isUp() || nic.isLoopback()) continue;
            for (InetAddress a : Collections.list(nic.getInetAddresses())) {
                if (!(a instanceof java.net.Inet4Address)) continue;
                try (Socket s = new Socket()) {
                    assertThrows(IOException.class, () -> s.connect(new InetSocketAddress(a, gate.port()), 700), a.toString());
                }
            }
        }
    }

    @Test
    void anotherProgramWithoutTheSecretGetsNothing() throws Exception {
        plainUpstream();
        String connect = "CONNECT 127.0.0.1:" + upstream.getLocalPort() + " HTTP/1.1";
        assertTrue(ask(connect, "").contains(" 407 "));
        assertTrue(ask(connect, auth("wrong")).contains(" 407 "));
        assertTrue(ask(connect, auth("")).contains(" 407 "));
        assertTrue(ask("GET http://ocsp.digicert.com/ HTTP/1.1", "").contains(" 407 "));
        Thread.sleep(300);
        assertEquals(0, connections.get());
    }

    @Test
    void withTheSecretOtherHostsAndPortsAreStillRefused() throws Exception {
        plainUpstream();
        String ok = auth(gate.secret());
        for (String target : new String[]{"example.com:443", "github.com:443", "169.254.169.254:80", "169.254.169.254:443", "localhost:22", "127.0.0.1:22", "10.0.0.5:443", "evil.snowflakecomputing.com.example.com:443", "s3.amazonaws.com:22"}) {
            assertTrue(ask("CONNECT " + target + " HTTP/1.1", ok).contains(" 403 "), target);
        }
        for (String url : new String[]{"http://example.com/", "http://169.254.169.254/latest/meta-data/", "http://127.0.0.1:" + upstream.getLocalPort() + "/", "http://ocsp.digicert.com:8080/", "ftp://ocsp.digicert.com/"}) {
            assertTrue(ask("GET " + url + " HTTP/1.1", ok).contains(" 403 "), url);
        }
        Thread.sleep(300);
        assertEquals(0, connections.get());
    }

    @Test
    void anAccountWithAnUnderscoreIsAllowedInBothSpellings() {
        CallGate.Target t = CallGate.Target.of(SnowflakeConfig.urlForAccount("MY_ORG-acct1"));
        assertTrue(t.allowsTunnel("my_org-acct1.snowflakecomputing.com", 443));
        assertTrue(t.allowsTunnel("my-org-acct1.snowflakecomputing.com", 443));
        assertFalse(t.allowsTunnel("my-org-acct2.snowflakecomputing.com", 443));
    }

    @Test
    void onlyOneRequestGoesThroughAPlainConnection() throws Exception {
        upstream = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(() -> {
            try (Socket s = upstream.accept()) {
                s.setSoTimeout(1500);
                InputStream in = s.getInputStream();
                String h = head(in);
                synchronized (received) {
                    received.writeBytes(h.getBytes(StandardCharsets.US_ASCII));
                }
                s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok".getBytes(StandardCharsets.US_ASCII));
                s.getOutputStream().flush();
                int c;
                while ((c = in.read()) >= 0) {
                    synchronized (received) {
                        received.write(c);
                    }
                }
            } catch (IOException e) {
                // idle
            }
        });
        t.setDaemon(true);
        t.start();
        gate = CallGate.open(new CallGate.Target("127.0.0.1", upstream.getLocalPort(), true));
        String base = "http://127.0.0.1:" + upstream.getLocalPort();
        try (Socket s = new Socket("127.0.0.1", gate.port())) {
            s.setSoTimeout(5000);
            s.getOutputStream().write(("GET " + base + "/first HTTP/1.1\r\n" + auth(gate.secret()) + "\r\nGET http://example.com/second HTTP/1.1\r\n" + auth(gate.secret()) + "\r\n").getBytes(StandardCharsets.US_ASCII));
            try {
                s.getInputStream().readAllBytes();
            } catch (IOException resetIsFine) {
                // closed by the gate
            }
        }
        t.join(4000);
        synchronized (received) {
            String got = received.toString(StandardCharsets.US_ASCII);
            assertTrue(got.contains("/first"), got);
            assertFalse(got.contains("/second"), got);
            assertFalse(got.contains(gate.secret()) || got.contains("Proxy-Authorization"), "the gate's secret left the machine");
        }
    }

    @Test
    void theAllowList() {
        CallGate.Target t = CallGate.Target.of("jdbc:snowflake://myorg-acct.snowflakecomputing.com");
        assertEquals(new CallGate.Target("myorg-acct.snowflakecomputing.com", 443, false), t);
        for (String h : new String[]{"myorg-acct.snowflakecomputing.com", "ocsp.snowflakecomputing.com", "sfc-va3-ds1-customer-stage.s3.us-west-2.amazonaws.com", "s3.eu-central-1.amazonaws.com", "s3.amazonaws.com", "sfcabc.blob.core.windows.net", "storage.googleapis.com", "bucket.storage.googleapis.com", "storage.europe-west3.rep.googleapis.com", "acct.z12.blob.storage.azure.net"}) assertTrue(t.allowsTunnel(h, 443), h);
        for (String h : new String[]{"other-acct.snowflakecomputing.com", "amazonaws.com", "ec2.amazonaws.com", "s3.amazonaws.com.evil.example", "evils3.amazonaws.com", "googleapis.com", "compute.googleapis.com", "core.windows.net", "example.com"}) assertFalse(t.allowsTunnel(h, 443), h);
        assertFalse(t.allowsTunnel("myorg-acct.snowflakecomputing.com", 80));
        assertFalse(t.allowsPlain("myorg-acct.snowflakecomputing.com", 80));
        assertFalse(t.allowsPlain("myorg-acct.snowflakecomputing.com", 443));
        for (String h : new String[]{"ocsp.digicert.com", "ocsp.snowflakecomputing.com", "crl3.digicert.com", "ocsp.r2m01.amazontrust.com", "o.ss2.us", "o.pki.goog", "c.pki.goog", "oneocsp.microsoft.com", "r11.o.lencr.org"}) assertTrue(t.allowsPlain(h, 80), h);
        for (String h : new String[]{"example.com", "storage.googleapis.com", "amazontrust.com.evil.example", "o.pki.goog.evil.example", "evilo.lencr.org"}) assertFalse(t.allowsPlain(h, 80), h);
    }

    @Test
    void bytesThatAreNotTlsNeverReachTheServer() throws Exception {
        plainUpstream();
        try (Socket s = new Socket("127.0.0.1", gate.port())) {
            s.setSoTimeout(5000);
            s.getOutputStream().write(("CONNECT 127.0.0.1:" + upstream.getLocalPort() + " HTTP/1.1\r\n" + auth(gate.secret()) + "\r\n").getBytes(StandardCharsets.US_ASCII));
            assertTrue(head(s.getInputStream()).startsWith("HTTP/1.1 200"));
            s.getOutputStream().write("POST /login HTTP/1.1\r\n\r\n{\"PASSWORD\":\"in-the-clear\"}".getBytes(StandardCharsets.US_ASCII));
            try {
                assertEquals(-1, s.getInputStream().read());
            } catch (IOException resetIsFineToo) {
                // closed by the gate
            }
        }
        Thread.sleep(500);
        synchronized (received) {
            assertEquals(0, received.size());
        }
    }

    @Test
    void afterTheCallThePortIsClosed() throws Exception {
        plainUpstream();
        int port = gate.port();
        gate.close();
        try (Socket s = new Socket()) {
            assertThrows(IOException.class, () -> s.connect(new InetSocketAddress("127.0.0.1", port), 3000));
        }
    }

    @Test
    void tlsIsEndToEndAndNothingIsLogged(@TempDir Path dir) throws Exception {
        Path store = dir.resolve("t.p12");
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        Process p = new ProcessBuilder(keytool, "-genkeypair", "-alias", "s", "-keyalg", "RSA", "-keysize", "2048", "-dname", "CN=localhost", "-ext", "san=ip:127.0.0.1",
                "-validity", "1", "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass", "changeit").redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        assertEquals(0, p.waitFor());
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(store)) {
            ks.load(in, "changeit".toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, "changeit".toCharArray());
        SSLContext serverCtx = SSLContext.getInstance("TLS");
        serverCtx.init(kmf.getKeyManagers(), null, null);
        SSLServerSocket tlsServer = (SSLServerSocket) serverCtx.getServerSocketFactory().createServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        upstream = tlsServer;
        Thread t = new Thread(() -> {
            while (!tlsServer.isClosed()) {
                try (Socket s = tlsServer.accept()) {
                    s.setSoTimeout(5000);
                    byte[] got = s.getInputStream().readNBytes(16);
                    s.getOutputStream().write(got);
                    s.getOutputStream().flush();
                } catch (IOException e) {
                    // a client that refused the certificate
                }
            }
        });
        t.setDaemon(true);
        t.start();
        gate = CallGate.open(new CallGate.Target("127.0.0.1", tlsServer.getLocalPort(), false));

        ByteArrayOutputStream printed = new ByteArrayOutputStream();
        StringBuilder logged = new StringBuilder();
        Handler handler = new Handler() {
            @Override public void publish(LogRecord r) { logged.append(r.getMessage()); }
            @Override public void flush() {}
            @Override public void close() {}
        };
        PrintStream out = System.out, err = System.err;
        Logger.getLogger("").addHandler(handler);
        System.setOut(new PrintStream(printed, true));
        System.setErr(new PrintStream(printed, true));
        try {
            // A client with the normal trust store refuses this self-signed certificate through the gate, as it would without it.
            try (SSLSocket untrusting = tlsThroughGate(SSLContext.getDefault(), tlsServer.getLocalPort())) {
                assertThrows(SSLException.class, untrusting::startHandshake);
            }
            // A client that trusts it completes the handshake and sees the server's own certificate, unchanged.
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ks);
            SSLContext trusting = SSLContext.getInstance("TLS");
            trusting.init(null, tmf.getTrustManagers(), null);
            try (SSLSocket s = tlsThroughGate(trusting, tlsServer.getLocalPort())) {
                s.startHandshake();
                Certificate seen = s.getSession().getPeerCertificates()[0];
                assertArrayEquals(ks.getCertificate("s").getEncoded(), seen.getEncoded());
                s.getOutputStream().write("secret-statement".getBytes(StandardCharsets.US_ASCII));
                s.getOutputStream().flush();
                assertEquals("secret-statement", new String(s.getInputStream().readNBytes(16), StandardCharsets.US_ASCII));
            }
        } finally {
            System.setOut(out);
            System.setErr(err);
            Logger.getLogger("").removeHandler(handler);
        }
        String everything = printed + logged.toString();
        assertFalse(everything.contains("secret-statement"), everything);
        assertFalse(everything.contains(gate.secret()), "the gate's secret was logged");
    }

    private SSLSocket tlsThroughGate(SSLContext ctx, int port) throws IOException {
        Socket s = new Socket("127.0.0.1", gate.port());
        s.setSoTimeout(5000);
        s.getOutputStream().write(("CONNECT 127.0.0.1:" + port + " HTTP/1.1\r\n" + auth(gate.secret()) + "\r\n").getBytes(StandardCharsets.US_ASCII));
        assertTrue(head(s.getInputStream()).startsWith("HTTP/1.1 200"));
        return (SSLSocket) ctx.getSocketFactory().createSocket(s, "127.0.0.1", port, true);
    }

    // What a company proxy sees of the password.

    /** Runs {@code calls} tunnels of one call through a fake company proxy and returns the logins it was sent. */
    private List<String> loginsSeen(String challenge, String accepted, int calls) throws Exception {
        return loginsSeen(challenge, accepted, calls, "CONNECT acct.snowflakecomputing.com:443 HTTP/1.1");
    }

    private List<String> loginsSeen(String challenge, String accepted, int calls, String requestLine) throws Exception {
        List<String> logins = new java.util.concurrent.CopyOnWriteArrayList<>();
        upstream = new ServerSocket(0, 100, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(() -> {
            while (!upstream.isClosed()) {
                try (Socket s = upstream.accept()) {
                    s.setSoTimeout(3000);
                    String h = head(s.getInputStream());
                    String login = h.lines().filter(l -> l.startsWith("Proxy-Authorization:")).findFirst().orElse(null);
                    if (login != null) logins.add(login);
                    boolean ok = login != null && login.equals("Proxy-Authorization: " + accepted);
                    s.getOutputStream().write((ok ? "HTTP/1.1 200 OK\r\n\r\n" : "HTTP/1.1 407 No\r\n" + (challenge == null ? "" : "Proxy-Authenticate: " + challenge + "\r\n") + "Content-Length: 0\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    s.getOutputStream().flush();
                } catch (IOException e) {
                    // closed
                }
            }
        });
        t.setDaemon(true);
        t.start();
        Map<String, String> set = Map.of("http.useProxy", "true", "http.proxyHost", "127.0.0.1", "http.proxyPort", String.valueOf(upstream.getLocalPort()), "http.proxyUser", "bob", "http.proxyPassword", "pw", "http.nonProxyHosts", "");
        Map<String, String> before = new java.util.HashMap<>();
        set.forEach((k, v) -> before.put(k, System.setProperty(k, v)));
        try {
            gate = CallGate.open(new CallGate.Target("acct.snowflakecomputing.com", 443, false));
            for (int i = 0; i < calls; i++) {
                try (Socket s = new Socket("127.0.0.1", gate.port())) {
                    s.setSoTimeout(5000);
                    s.getOutputStream().write((requestLine + "\r\n" + auth(gate.secret()) + "\r\n").getBytes(StandardCharsets.US_ASCII));
                    String answer = head(s.getInputStream());
                    if (i == 0) tunnelOpened = answer.startsWith("HTTP/1.1 200");
                } catch (IOException closedByTheGate) {
                    // a refused tunnel
                }
            }
        } finally {
            before.forEach((k, v) -> {
                if (v == null) System.clearProperty(k);
                else System.setProperty(k, v);
            });
        }
        return logins;
    }

    private boolean tunnelOpened;

    // The fake proxies below would accept the password, so a password that is sent by mistake shows up.

    @Test
    void basicInsideAQuotedRealmIsNotAnOffer() throws Exception {
        assertEquals(List.of(), loginsSeen("Digest realm=\"Basic users\", nonce=\"n\"", "Basic Ym9iOnB3", 4));
        assertTrue(gate.companyProxyWantsAnotherLogin());
    }

    @Test
    void noPasswordForABearerProxy() throws Exception {
        assertEquals(List.of(), loginsSeen("Bearer realm=\"x\"", "Basic Ym9iOnB3", 4));
        assertTrue(gate.companyProxyRefusedLogin());
        assertFalse(gate.companyProxyLoginSent());
    }

    @Test
    void noPasswordForAKerberosProxy() throws Exception {
        assertEquals(List.of(), loginsSeen("Kerberos", "Basic Ym9iOnB3", 4));
        assertTrue(gate.companyProxyRefusedLogin());
    }

    @Test
    void noPasswordForA407WithoutAnOffer() throws Exception {
        assertEquals(List.of(), loginsSeen(null, "Basic Ym9iOnB3", 4));
        assertTrue(gate.companyProxyRefusedLogin());
    }

    @Test
    void aVeryLongQuotedRealmDoesNotOverflowTheStack() {
        String realm = "a".repeat(20000) + "\\\"b".repeat(5000);
        assertFalse(CallGate.offers("HTTP/1.1 407 No\r\nProxy-Authenticate: Digest realm=\"" + realm + "\"\r\n\r\n", "Basic"));
        assertTrue(CallGate.offers("HTTP/1.1 407 No\r\nProxy-Authenticate: Basic realm=\"" + realm + "\"\r\n\r\n", "Basic"));
    }

    @Test
    void whichHeadersOfferBasic() {
        for (String v : new String[]{"Basic", "basic realm=\"x\"", "Negotiate, Basic realm=x", "Digest realm=\"a\", nonce=\"n\", Basic realm=\"b\"", "NTLM,Basic"}) {
            assertTrue(CallGate.offers("HTTP/1.1 407 No\r\nProxy-Authenticate: " + v + "\r\n\r\n", "Basic"), v);
        }
        assertTrue(CallGate.offers("HTTP/1.1 407 No\r\nProxy-Authenticate: NTLM\r\nProxy-Authenticate: Basic realm=\"x\"\r\n\r\n", "Basic"));
        for (String v : new String[]{"Digest realm=\"a, Basic b\"", "Digest realm=\"say \\\"hi\\\", Basic\"", "BasicPlus", "Bearer realm=\"Basic\"", ""}) {
            assertFalse(CallGate.offers("HTTP/1.1 407 No\r\nProxy-Authenticate: " + v + "\r\n\r\n", "Basic"), v);
        }
    }

    private static final String CERT_CHECK = "GET http://ocsp.digicert.com/ HTTP/1.1";

    @Test
    void certificateChecksDoNotRepeatAWrongProxyPassword() throws Exception {
        assertEquals(1, loginsSeen("Basic realm=\"corp\"", "Basic something-else", 16, CERT_CHECK).size());
        assertTrue(gate.companyProxyRefusedLogin());
    }

    @Test
    void certificateChecksGoThroughWithTheRightProxyPassword() throws Exception {
        assertEquals(1, loginsSeen("Basic realm=\"corp\"", "Basic Ym9iOnB3", 1, CERT_CHECK).size());
        assertTrue(tunnelOpened);
    }

    @Test
    void certificateChecksDoNotSendBasicToADigestOnlyProxy() throws Exception {
        assertEquals(List.of(), loginsSeen("Digest realm=\"corp\", nonce=\"n\"", "never", 16, CERT_CHECK));
    }

    @Test
    void aWrongProxyPasswordIsTriedOnce() throws Exception {
        assertEquals(1, loginsSeen("Basic realm=\"corp\"", "Basic something-else", 16).size());
        assertTrue(gate.companyProxyRefusedLogin());
    }

    @Test
    void theRightProxyPasswordOpensTheTunnel() throws Exception {
        assertEquals(1, loginsSeen("Basic realm=\"corp\"", "Basic Ym9iOnB3", 1).size());
        assertTrue(tunnelOpened);
        assertFalse(gate.companyProxyRefusedLogin());
    }

    @Test
    void thePasswordIsNotSentAsBasicToADigestOnlyProxy() throws Exception {
        assertEquals(List.of(), loginsSeen("Digest realm=\"corp\", nonce=\"n\"", "never", 16));
        assertTrue(gate.companyProxyWantsAnotherLogin());
    }

    // Which company proxy is used: the same settings the driver reads by itself in 0.1.2.

    private static UpstreamProxy resolve(Map<String, String> props, Map<String, String> env, ProxySelector selector) {
        return UpstreamProxy.resolve("acct.snowflakecomputing.com", 443, props::get, env::get, selector);
    }

    @Test
    void useProxyWithoutAndWithPassword() {
        UpstreamProxy open = resolve(Map.of("http.useProxy", "true", "http.proxyHost", "p.corp", "http.proxyPort", "3128"), Map.of(), null);
        assertEquals("p.corp", open.host());
        assertEquals(3128, open.port());
        assertEquals("", open.authorizationHeader());
        UpstreamProxy locked = resolve(Map.of("http.useProxy", "true", "http.proxyHost", "p.corp", "http.proxyPort", "3128", "http.proxyUser", "bob", "http.proxyPassword", "pw"), Map.of(), null);
        assertEquals("Proxy-Authorization: Basic Ym9iOnB3\r\n", locked.authorizationHeader());
        assertFalse(locked.toString().contains("pw"));
    }

    @Test
    void useProxyHttpsSettingsAndProtocol() {
        UpstreamProxy onlyHttps = resolve(Map.of("http.useProxy", "true", "https.proxyHost", "s.corp", "https.proxyPort", "8443"), Map.of(), null);
        assertTrue(onlyHttps.tls());
        assertEquals("s.corp", onlyHttps.host());
        UpstreamProxy both = resolve(Map.of("http.useProxy", "true", "http.proxyHost", "p.corp", "http.proxyPort", "3128", "https.proxyHost", "s.corp", "https.proxyPort", "8443"), Map.of(), null);
        assertFalse(both.tls());
        assertEquals("p.corp", both.host());
        UpstreamProxy forced = resolve(Map.of("http.useProxy", "true", "http.proxyProtocol", "https", "http.proxyHost", "p.corp", "http.proxyPort", "3128", "https.proxyHost", "s.corp", "https.proxyPort", "8443"), Map.of(), null);
        assertTrue(forced.tls());
    }

    @Test
    void nonProxyHostsAndNoProxyGoDirect() {
        Map<String, String> base = Map.of("http.useProxy", "true", "http.proxyHost", "p.corp", "http.proxyPort", "3128", "http.nonProxyHosts", "localhost|*.snowflakecomputing.com");
        assertNull(resolve(base, Map.of(), null));
        assertNull(resolve(Map.of("http.useProxy", "true", "http.proxyHost", "p.corp", "http.proxyPort", "3128"), Map.of("NO_PROXY", "intranet|*.SnowflakeComputing.com"), null));
        // As in the driver: a comma does not separate patterns and a leading dot is not a wildcard, so these still use the proxy.
        assertNotNull(resolve(Map.of("http.useProxy", "true", "http.proxyHost", "p.corp", "http.proxyPort", "3128"), Map.of("NO_PROXY", "intranet,.snowflakecomputing.com"), null));
        assertNotNull(resolve(Map.of("http.useProxy", "true", "http.proxyHost", "p.corp", "http.proxyPort", "3128", "http.nonProxyHosts", "*.example.com"), Map.of(), null));
    }

    @Test
    void withoutUseProxyTheJvmSelectionDecides() {
        ProxySelector corp = new ProxySelector() {
            @Override public List<Proxy> select(URI uri) { return List.of(new Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("jvm.corp", 8080))); }
            @Override public void connectFailed(URI uri, SocketAddress sa, IOException e) {}
        };
        UpstreamProxy p = resolve(Map.of("https.proxyUser", "ann", "https.proxyPassword", "pw"), Map.of(), corp);
        assertEquals("jvm.corp", p.host());
        assertTrue(p.authorizationHeader().startsWith("Proxy-Authorization: Basic "));
        assertNull(resolve(Map.of(), Map.of(), null));
    }
}
