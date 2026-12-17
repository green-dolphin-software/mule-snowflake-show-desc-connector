package com.greendolphin.snowflake;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * A loopback proxy that lives for one call. The JDBC driver has no way to abort a request that is blocked on a reply, and
 * it retries by itself, so its traffic for the call goes through here: {@link #close()} closes every connection and stops
 * accepting new ones.
 *
 * <p>What it will do: listen on 127.0.0.1 only, accept only clients that present the random secret handed to the driver,
 * and forward only TLS to the configured Snowflake host and to result storage, plus the plain-HTTP certificate revocation
 * checks (OCSP, CRL). It never terminates TLS, so the driver checks Snowflake's certificate itself, and it logs nothing.
 */
final class CallGate implements Closeable {
    static final String THREAD_PREFIX = "snowflake-show-desc-";
    static final String USER = "gate";
    private static final SecureRandom RANDOM = new SecureRandom();
    /** Hosts contacted, for tests only. Null in normal use. */
    static volatile List<String> observed;

    private static final Pattern STORAGE = Pattern.compile(
            "([a-z0-9][a-z0-9.-]*\\.)?s3([.-][a-z0-9-]+)*\\.amazonaws\\.com(\\.cn)?"
            + "|[a-z0-9-]+\\.blob\\.core\\.(windows\\.net|chinacloudapi\\.cn|usgovcloudapi\\.net)"
            + "|[a-z0-9-]+\\.[a-z0-9-]+\\.blob\\.storage\\.azure\\.net"
            + "|([a-z0-9][a-z0-9.-]*\\.)?storage\\.googleapis\\.com"
            + "|storage\\.[a-z0-9-]+\\.rep\\.googleapis\\.com");
    private static final Pattern REVOCATION = Pattern.compile(
            "(ocsp|crl)[0-9]*\\.[a-z0-9.-]+|([a-z0-9-]+\\.)+(amazontrust\\.com|digicert\\.com)|[ox]\\.ss2\\.us|[oc]\\.pki\\.goog|oneocsp\\.microsoft\\.com|([a-z0-9-]+\\.)*o\\.lencr\\.org");

    /** The configured server. {@code plain} is true only for a JDBC URL with ssl=off, which only the tests use. */
    record Target(String host, int port, boolean plain) {
        static Target of(String jdbcUrl) {
            // Parsed by hand: java.net.URI gives no host at all for a name with an underscore, and account names may have one.
            String rest = jdbcUrl.substring(jdbcUrl.indexOf("://") + 3);
            boolean plain = rest.contains("ssl=off");
            Authority a = Authority.parse(rest.split("[/?]", 2)[0], plain ? 80 : 443);
            return new Target(a.host(), a.port(), plain);
        }

        /** The driver writes an underscore in the host as a hyphen unless told otherwise, so both spellings are this host. */
        private boolean isHost(String h) {
            return h.equals(host) || h.equals(host.replace('_', '-'));
        }

        boolean allowsTunnel(String h, int p) {
            if (isHost(h) && p == port) return true;
            return p == 443 && (STORAGE.matcher(h).matches() || h.equals("ocsp.snowflakecomputing.com") || h.equals("ocsp.snowflakecomputing.cn"));
        }

        boolean allowsPlain(String h, int p) {
            if (plain && isHost(h) && p == port) return true;
            return p == 80 && REVOCATION.matcher(h).matches();
        }
    }

    /** A host and port as they appear in a request line. Null if it is anything else (user info, spaces, no host). */
    record Authority(String host, int port) {
        static Authority parse(String text, int defaultPort) {
            java.util.regex.Matcher m = Pattern.compile("([A-Za-z0-9._-]+)(?::([0-9]{1,5}))?").matcher(text);
            if (!m.matches()) return null;
            int port = m.group(2) == null ? defaultPort : Integer.parseInt(m.group(2));
            return port < 1 || port > 65535 ? null : new Authority(m.group(1).toLowerCase(Locale.ROOT), port);
        }
    }

    private final ServerSocket server;
    private final Target target;
    private final String secret;
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private final List<String> proxyRefusals = new CopyOnWriteArrayList<>();
    private volatile boolean proxyWantsAnotherLogin;
    /** Set by the first login the company proxy did not accept. From then on this call does not contact the proxy again. */
    private volatile boolean proxyDenied;
    private volatile boolean proxyLoginSent;
    private final Object proxyLogin = new Object();
    private volatile boolean closed;

    static CallGate open(Target target) throws IOException {
        byte[] key = new byte[32];
        RANDOM.nextBytes(key);
        String secret = Base64.getUrlEncoder().withoutPadding().encodeToString(key);
        IOException last = null;
        for (int i = 0; i < 50; i++) {
            try {
                CallGate gate = new CallGate(target, 20_000 + RANDOM.nextInt(40_000), secret);
                DriverClients.ACTIVE.add(gate.port());
                return gate;
            } catch (IOException taken) {
                last = taken;
            }
        }
        throw last;
    }

    private CallGate(Target target, int port, String secret) throws IOException {
        this.target = target;
        this.secret = secret;
        server = new ServerSocket(port, 50, InetAddress.getByName("127.0.0.1"));
        start("gate", this::acceptLoop);
    }

    int port() {
        return server.getLocalPort();
    }

    String secret() {
        return secret;
    }

    InetAddress address() {
        return server.getInetAddress();
    }

    /** True if a company proxy answered 407, so the caller can say what to do about it. */
    boolean companyProxyRefusedLogin() {
        return !proxyRefusals.isEmpty();
    }

    /** True if this call sent the proxy user and password, so an error can say which of the two things happened. */
    boolean companyProxyLoginSent() {
        return proxyLoginSent;
    }

    /** True if a company proxy wants a kind of login that only the driver itself can give (Digest, NTLM, Negotiate). */
    boolean companyProxyWantsAnotherLogin() {
        return proxyWantsAnotherLogin;
    }

    /** Called once, by the call's own thread when the driver is done with this port: also closes the driver's client for it. */
    void release() {
        close();
        DriverClients.ACTIVE.remove(port());
        DriverClients.sweep();
    }

    private void start(String role, Runnable r) {
        Thread t = new Thread(r, THREAD_PREFIX + role);
        t.setDaemon(true);
        t.start();
    }

    private void acceptLoop() {
        while (!closed) {
            try {
                Socket client = track(server.accept());
                start("pipe", () -> serve(client));
            } catch (IOException e) {
                return;
            }
        }
    }

    private <S extends Socket> S track(S s) throws IOException {
        sockets.add(s);
        if (closed) {
            drop(s);
            throw new IOException("call is over");
        }
        return s;
    }

    private void drop(Socket s) {
        sockets.remove(s);
        try {
            s.close();
        } catch (IOException ignored) {
            // already closed
        }
    }

    private void serve(Socket client) {
        Socket upstream = null;
        try {
            InputStream in = client.getInputStream();
            OutputStream back = client.getOutputStream();
            String head = readHead(in);
            for (int challenges = 0; !authorized(head); challenges++) {
                skipBody(head, in);
                challenge(back);
                if (challenges >= 2) return;
                head = readHead(in);
            }
            String[] line = head.split("\r\n", 2)[0].split(" ");
            boolean tunnel = line[0].equalsIgnoreCase("CONNECT");
            String where = tunnel ? line[1] : line[1].regionMatches(true, 0, "http://", 0, 7) ? line[1].substring(7).split("[/?]", 2)[0] : "";
            Authority asked = Authority.parse(where, tunnel ? 443 : 80);
            if (asked == null) {
                refuse(back);
                return;
            }
            String host = asked.host();
            int port = asked.port();
            if (!(tunnel ? target.allowsTunnel(host, port) : target.allowsPlain(host, port))) {
                refuse(back);
                return;
            }
            List<String> seen = observed;
            if (seen != null) seen.add(host);
            UpstreamProxy via = UpstreamProxy.forTarget(host, port);
            if (proxyDenied) return;
            if (!tunnel && via != null) {
                plainThroughProxy(head, in, back, client, via, host, port);
                return;
            }
            upstream = tunnel && via != null ? openTunnelThrough(via, host, port) : dial(via, host, port);
            if (tunnel) {
                back.write("HTTP/1.1 200 Connection established\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                back.flush();
                // Only TLS goes through a tunnel: the first bytes must be a TLS handshake record.
                byte[] first = in.readNBytes(2);
                if (first.length < 2 || first[0] != 0x16 || first[1] != 0x03) return;
                upstream.getOutputStream().write(first);
            } else {
                // A revocation check. Our own secret is taken out before the request leaves this machine.
                Socket up = upstream;
                start("pipe", () -> {
                    copy(up, client);
                    drop(up);
                    drop(client);
                });
                forwardPlain(head, in, back, up, host, port);
                return;
            }
            Socket up = upstream;
            start("pipe", () -> {
                copy(up, client);
                drop(up);
                drop(client);
            });
            copy(client, upstream);
        } catch (IOException | RuntimeException e) {
            // the driver sees a closed connection
        } finally {
            drop(client);
            if (upstream != null) drop(upstream);
        }
    }

    /**
     * Plain HTTP (revocation checks) is forwarded request by request: every request on the connection must carry the secret
     * and go to the host that was checked, and the secret is taken out before the request leaves this machine.
     */
    private void forwardPlain(String head, InputStream in, OutputStream back, Socket upstream, String host, int port) throws IOException {
        OutputStream out = upstream.getOutputStream();
        while (true) {
            // The driver does not send the secret up front on a connection it reuses; it is asked for it like the first time.
            for (int challenges = 0; !authorized(head); challenges++) {
                if (challenges >= 2) return;
                skipBody(head, in);
                challenge(back);
                head = readHead(in);
            }
            String[] line = head.split("\r\n", 2)[0].split(" ");
            Authority asked = line.length > 1 && line[1].regionMatches(true, 0, "http://", 0, 7) ? Authority.parse(line[1].substring(7).split("[/?]", 2)[0], 80) : null;
            if (!new Authority(host, port).equals(asked) || head.matches("(?is).*\r\nTransfer-Encoding:.*")) return;
            String clean = head.replaceAll("(?im)^Proxy-Authorization:[^\r\n]*\r\n", "");
            out.write(clean.getBytes(StandardCharsets.ISO_8859_1));
            for (long left = contentLength(head); left > 0; ) {
                byte[] part = in.readNBytes((int) Math.min(left, 16_384));
                if (part.length == 0) return;
                out.write(part);
                left -= part.length;
            }
            out.flush();
            head = readHead(in);
        }
    }

    private static void challenge(OutputStream back) throws IOException {
        back.write("HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"gate\"\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        back.flush();
    }

    private void refuse(OutputStream back) throws IOException {
        back.write("HTTP/1.1 403 Forbidden\r\nConnection: close\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        back.flush();
    }

    private boolean authorized(String head) {
        String expected = "Basic " + Base64.getEncoder().encodeToString((USER + ":" + secret).getBytes(StandardCharsets.UTF_8));
        for (String h : head.split("\r\n")) {
            if (h.regionMatches(true, 0, "Proxy-Authorization:", 0, 20)) {
                return MessageDigest.isEqual(h.substring(20).trim().getBytes(StandardCharsets.UTF_8), expected.getBytes(StandardCharsets.UTF_8));
            }
        }
        return false;
    }

    private static void skipBody(String head, InputStream in) throws IOException {
        in.skipNBytes(contentLength(head));
    }

    private static long contentLength(String head) {
        for (String h : head.split("\r\n")) {
            if (h.regionMatches(true, 0, "Content-Length:", 0, 15)) return Math.max(0, Long.parseLong(h.substring(15).trim()));
        }
        return 0;
    }

    private Socket dial(UpstreamProxy via, String host, int port) throws IOException {
        // Every address of the name is tried, as the driver does by itself (IPv6 and IPv4, several A records).
        InetAddress[] addresses = InetAddress.getAllByName(via != null ? via.host() : host);
        Socket s = null;
        IOException last = null;
        for (int i = 0; s == null && i < addresses.length; i++) {
            Socket attempt = track(new Socket());
            try {
                attempt.connect(new InetSocketAddress(addresses[i], via != null ? via.port() : port), i == addresses.length - 1 ? 15_000 : 5_000);
                s = attempt;
            } catch (IOException e) {
                drop(attempt);
                last = e;
            }
        }
        if (s == null) throw last;
        if (via == null || !via.tls()) return s;
        SSLSocket tls = track((SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(s, via.host(), via.port(), true));
        SSLParameters params = tls.getSSLParameters();
        params.setEndpointIdentificationAlgorithm("HTTPS");
        tls.setSSLParameters(params);
        tls.startHandshake();
        return tls;
    }

    /**
     * Opens a tunnel through the company proxy. The proxy is first asked without a login, as the driver does, so a password is
     * only sent to a proxy that asks for Basic. It is sent once: after a refusal the call never tries again, because
     * companies lock accounts after a few wrong passwords.
     */
    private Socket openTunnelThrough(UpstreamProxy via, String host, int port) throws IOException {
        Socket proxy = dial(via, host, port);
        String answer = connectThrough(proxy, host, port, "");
        if (status(answer).equals("407")) {
            drop(proxy);
            synchronized (proxyLogin) {
                String login = loginFor(answer, via);
                proxy = dial(via, host, port);
                answer = connectThrough(proxy, host, port, login);
                if (status(answer).equals("407")) throw denied();
            }
        }
        if (status(answer).equals("200")) return proxy;
        drop(proxy);
        throw new IOException("the proxy did not open the tunnel");
    }

    /** One plain-HTTP request (a certificate check) through the company proxy, with the same rule for the password. */
    private void plainThroughProxy(String head, InputStream in, OutputStream back, Socket client, UpstreamProxy via, String host, int port) throws IOException {
        long length = contentLength(head);
        if (length > 1_000_000 || head.matches("(?is).*\r\nTransfer-Encoding:.*")) return;
        byte[] body = in.readNBytes((int) length);
        if (body.length != length) return;
        String clean = head.replaceAll("(?im)^(Proxy-Authorization|Connection|Proxy-Connection):[^\r\n]*\r\n", "")
                .replaceFirst("\r\n", "\r\nConnection: close\r\n");
        Socket proxy = dial(via, host, port);
        String answer = sendPlain(proxy, clean, "", body);
        if (status(answer).equals("407")) {
            drop(proxy);
            synchronized (proxyLogin) {
                String login = loginFor(answer, via);
                proxy = dial(via, host, port);
                answer = sendPlain(proxy, clean, login, body);
                if (status(answer).equals("407")) {
                    drop(proxy);
                    throw denied();
                }
            }
        }
        try {
            back.write(answer.replaceAll("(?im)^(Connection|Proxy-Connection):[^\r\n]*\r\n", "")
                    .replaceFirst("\r\n", "\r\nConnection: close\r\n").getBytes(StandardCharsets.ISO_8859_1));
            back.flush();
            copy(proxy, client);
        } finally {
            drop(proxy);
        }
    }

    private static String sendPlain(Socket proxy, String head, String login, byte[] body) throws IOException {
        OutputStream out = proxy.getOutputStream();
        out.write(head.replaceFirst("\r\n", "\r\n" + java.util.regex.Matcher.quoteReplacement(login)).getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
        proxy.setSoTimeout(30_000);
        String answer = readHead(proxy.getInputStream());
        proxy.setSoTimeout(0);
        return answer;
    }

    /** The login header for a proxy that answered 407. Throws, and ends the call's use of the proxy, if there is none to give. */
    private String loginFor(String answer, UpstreamProxy via) throws IOException {
        if (proxyDenied) throw new IOException("the proxy did not accept the login");
        if (!offers(answer, "Basic")) {
            if (offers(answer, "Digest|NTLM|Negotiate")) {
                proxyWantsAnotherLogin = true;
                proxyDenied = true;
                throw new IOException("the proxy wants another kind of login");
            }
            throw denied();
        }
        String login = via.authorizationHeader();
        if (login.isEmpty()) throw denied();
        proxyLoginSent = true;
        return login;
    }

    /** True if a Proxy-Authenticate line names one of the schemes. Quoted text, such as a realm, does not count. */
    static boolean offers(String answer, String schemes) {
        for (String line : answer.split("\r\n")) {
            if (!line.regionMatches(true, 0, "Proxy-Authenticate:", 0, 19)) continue;
            String value = line.substring(19).replaceAll("\"(?:[^\"\\\\]++|\\\\.)*+\"", "");
            if (value.matches("(?i)(.*,)?\\s*(" + schemes + ")(\\s.*|,.*|$)")) return true;
        }
        return false;
    }

    private IOException denied() {
        proxyDenied = true;
        proxyRefusals.add("407");
        return new IOException("the proxy did not accept the login");
    }

    private static String connectThrough(Socket proxy, String host, int port, String login) throws IOException {
        String authority = host + ":" + port;
        proxy.setSoTimeout(30_000);
        proxy.getOutputStream().write(("CONNECT " + authority + " HTTP/1.1\r\nHost: " + authority + "\r\n" + login + "\r\n").getBytes(StandardCharsets.UTF_8));
        proxy.getOutputStream().flush();
        String answer = readHead(proxy.getInputStream());
        proxy.setSoTimeout(0);
        return answer;
    }

    private static String status(String answer) {
        String[] parts = answer.split("\r\n", 2)[0].split(" ");
        return parts.length < 2 ? "" : parts[1];
    }

    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int matched = 0;
        while (matched < 4) {
            int c = in.read();
            if (c < 0 || head.size() > 32_768) throw new IOException("no head");
            head.write(c);
            matched = c == "\r\n\r\n".charAt(matched) ? matched + 1 : c == '\r' ? 1 : 0;
        }
        return head.toString(StandardCharsets.ISO_8859_1);
    }

    private static void copy(Socket from, Socket to) {
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            byte[] buf = new byte[16_384];
            int n;
            while ((n = in.read(buf)) >= 0) {
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (IOException e) {
            // one side closed
        }
    }

    @Override
    public void close() {
        closed = true;
        try {
            server.close();
        } catch (IOException ignored) {
            // already closed
        }
        for (Socket s : sockets) drop(s);
    }
}
