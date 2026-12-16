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
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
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
    /** The driver keeps one HTTP client per proxy address and credentials, so a port is reused together with its secret. */
    private static final Deque<Idle> FREE_PORTS = new ConcurrentLinkedDeque<>();
    private static final SecureRandom RANDOM = new SecureRandom();
    /** Hosts contacted, for tests only. Null in normal use. */
    static volatile List<String> observed;

    private static final Pattern STORAGE = Pattern.compile(
            "([a-z0-9][a-z0-9.-]*\\.)?s3([.-][a-z0-9-]+)*\\.amazonaws\\.com(\\.cn)?"
            + "|[a-z0-9-]+\\.blob\\.core\\.(windows\\.net|chinacloudapi\\.cn|usgovcloudapi\\.net)"
            + "|([a-z0-9][a-z0-9.-]*\\.)?storage\\.googleapis\\.com");
    private static final Pattern REVOCATION = Pattern.compile(
            "(ocsp|crl)[0-9]*\\.[a-z0-9.-]+|([a-z0-9-]+\\.)+(amazontrust\\.com|digicert\\.com)|[ox]\\.ss2\\.us");

    /** A port of a call that did not end well rests first, in case a driver thread of that call still knows it. */
    private record Idle(int port, String secret, long readyAt) {}

    /** The configured server. {@code plain} is true only for a JDBC URL with ssl=off, which only the tests use. */
    record Target(String host, int port, boolean plain) {
        static Target of(String jdbcUrl) {
            URI u = URI.create(jdbcUrl.substring("jdbc:".length()));
            boolean plain = String.valueOf(u.getRawQuery()).contains("ssl=off");
            return new Target(u.getHost().toLowerCase(Locale.ROOT), u.getPort() > 0 ? u.getPort() : plain ? 80 : 443, plain);
        }

        boolean allowsTunnel(String h, int p) {
            if (h.equals(host) && p == port) return true;
            return p == 443 && (STORAGE.matcher(h).matches() || h.equals("ocsp.snowflakecomputing.com") || h.equals("ocsp.snowflakecomputing.cn"));
        }

        boolean allowsPlain(String h, int p) {
            if (plain && h.equals(host) && p == port) return true;
            return p == 80 && REVOCATION.matcher(h).matches();
        }
    }

    private final ServerSocket server;
    private final Target target;
    private final String secret;
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private final List<String> proxyRefusals = new CopyOnWriteArrayList<>();
    private volatile boolean closed;

    static CallGate open(Target target) throws IOException {
        for (Idle idle : FREE_PORTS) {
            if (idle.readyAt() - System.nanoTime() > 0 || !FREE_PORTS.remove(idle)) continue;
            try {
                return new CallGate(target, idle.port(), idle.secret());
            } catch (IOException taken) {
                // somebody else has the port now; try the next one
            }
        }
        byte[] key = new byte[32];
        RANDOM.nextBytes(key);
        String secret = Base64.getUrlEncoder().withoutPadding().encodeToString(key);
        IOException last = null;
        for (int i = 0; i < 50; i++) {
            try {
                return new CallGate(target, 20_000 + RANDOM.nextInt(40_000), secret);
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

    /** Called by the call's own thread when the driver is done with this port, and only then. */
    void release(boolean endedWell) {
        close();
        FREE_PORTS.addLast(new Idle(port(), secret, System.nanoTime() + (endedWell ? 0 : TimeUnit.MINUTES.toNanos(5))));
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
                back.write("HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"gate\"\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                back.flush();
                if (challenges >= 2) return;
                head = readHead(in);
            }
            String[] line = head.split("\r\n", 2)[0].split(" ");
            boolean tunnel = line[0].equalsIgnoreCase("CONNECT");
            URI uri = URI.create(tunnel ? "https://" + line[1] : line[1]);
            if (uri.getHost() == null || uri.getRawUserInfo() != null || !(tunnel || "http".equalsIgnoreCase(uri.getScheme()))) {
                refuse(back);
                return;
            }
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            int port = uri.getPort() > 0 ? uri.getPort() : tunnel ? 443 : 80;
            if (!(tunnel ? target.allowsTunnel(host, port) : target.allowsPlain(host, port))) {
                refuse(back);
                return;
            }
            List<String> seen = observed;
            if (seen != null) seen.add(host);
            UpstreamProxy via = UpstreamProxy.forTarget(host, port);
            upstream = dial(via, host, port);
            if (tunnel) {
                if (via != null) openTunnelThrough(via, upstream, host, port);
                back.write("HTTP/1.1 200 Connection established\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                back.flush();
                // Only TLS goes through a tunnel: the first bytes must be a TLS handshake record.
                byte[] first = in.readNBytes(2);
                if (first.length < 2 || first[0] != 0x16 || first[1] != 0x03) return;
                upstream.getOutputStream().write(first);
            } else {
                // A revocation check. Our own secret is taken out before the request leaves this machine.
                String clean = head.replaceAll("(?im)^Proxy-Authorization:[^\r\n]*\r\n", "");
                if (via != null) clean = clean.replaceFirst("\r\n", "\r\n" + java.util.regex.Matcher.quoteReplacement(via.authorizationHeader()));
                upstream.getOutputStream().write(clean.getBytes(StandardCharsets.ISO_8859_1));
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
        for (String h : head.split("\r\n")) {
            if (h.regionMatches(true, 0, "Content-Length:", 0, 15)) in.skipNBytes(Long.parseLong(h.substring(15).trim()));
        }
    }

    private Socket dial(UpstreamProxy via, String host, int port) throws IOException {
        Socket s = track(new Socket());
        s.connect(via != null ? new InetSocketAddress(via.host(), via.port()) : new InetSocketAddress(host, port), 15_000);
        if (via == null || !via.tls()) return s;
        SSLSocket tls = track((SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(s, via.host(), via.port(), true));
        SSLParameters params = tls.getSSLParameters();
        params.setEndpointIdentificationAlgorithm("HTTPS");
        tls.setSSLParameters(params);
        tls.startHandshake();
        return tls;
    }

    private void openTunnelThrough(UpstreamProxy via, Socket proxy, String host, int port) throws IOException {
        String authority = host + ":" + port;
        proxy.getOutputStream().write(("CONNECT " + authority + " HTTP/1.1\r\nHost: " + authority + "\r\n" + via.authorizationHeader() + "\r\n").getBytes(StandardCharsets.UTF_8));
        proxy.getOutputStream().flush();
        String status = readHead(proxy.getInputStream()).split("\r\n", 2)[0];
        String[] parts = status.split(" ");
        if (parts.length < 2 || !parts[1].equals("200")) {
            if (parts.length >= 2 && parts[1].equals("407")) proxyRefusals.add("407");
            throw new IOException("the proxy did not open the tunnel");
        }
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
