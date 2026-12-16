package com.greendolphin.snowflake;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Deque;
import java.util.concurrent.TimeUnit;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * A loopback HTTP proxy that lives for one call. The JDBC driver has no way to abort a request that is blocked on a
 * reply, and it retries by itself, so all of its traffic for the call goes through here: {@link #close()} closes every
 * connection and stops accepting new ones. TLS stays end to end (CONNECT tunnel). If the JVM has a proxy configured,
 * the gate connects through it.
 */
final class CallGate implements Closeable {
    static final String THREAD_PREFIX = "snowflake-show-desc-";
    /** The driver keeps one HTTP client per proxy address, so ports are reused. */
    private static final Deque<Idle> FREE_PORTS = new ConcurrentLinkedDeque<>();

    /** A port of a call that did not end well rests first, in case a driver thread of that call still knows it. */
    private record Idle(int port, long readyAt) {}

    private final ServerSocket server;
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    static CallGate open() throws IOException {
        for (Idle idle : FREE_PORTS) {
            if (idle.readyAt() - System.nanoTime() > 0 || !FREE_PORTS.remove(idle)) continue;
            try {
                return new CallGate(idle.port());
            } catch (IOException taken) {
                // somebody else has the port now; try the next one
            }
        }
        return new CallGate(0);
    }

    private CallGate(int port) throws IOException {
        server = new ServerSocket(port, 50, InetAddress.getByName("127.0.0.1"));
        start("gate", this::acceptLoop);
    }

    int port() {
        return server.getLocalPort();
    }

    /** Called by the call's own thread when the driver is done with this port, and only then. */
    void release(boolean endedWell) {
        close();
        FREE_PORTS.addLast(new Idle(port(), System.nanoTime() + (endedWell ? 0 : TimeUnit.MINUTES.toNanos(5))));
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

    private Socket track(Socket s) throws IOException {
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
            byte[] head = readHead(in);
            String[] line = new String(head, StandardCharsets.ISO_8859_1).split("\r\n", 2)[0].split(" ");
            boolean tunnel = line[0].equalsIgnoreCase("CONNECT");
            URI target = URI.create(tunnel ? "https://" + line[1] : line[1]);
            int port = target.getPort() > 0 ? target.getPort() : "https".equalsIgnoreCase(target.getScheme()) ? 443 : 80;
            InetSocketAddress via = systemProxy(target);
            upstream = track(new Socket());
            upstream.connect(via != null ? via : new InetSocketAddress(target.getHost(), port), 15_000);
            if (tunnel && via == null) {
                client.getOutputStream().write("HTTP/1.1 200 Connection established\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            } else {
                upstream.getOutputStream().write(head);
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

    private static InetSocketAddress systemProxy(URI target) {
        ProxySelector selector = ProxySelector.getDefault();
        String host = target.getHost() == null ? "" : target.getHost().toLowerCase(Locale.ROOT);
        if (selector == null || host.equals("127.0.0.1") || host.equals("localhost")) return null;
        for (Proxy p : selector.select(target)) {
            if (p.type() == Proxy.Type.HTTP && p.address() instanceof InetSocketAddress) {
                InetSocketAddress a = (InetSocketAddress) p.address();
                return new InetSocketAddress(a.getHostString(), a.getPort());
            }
        }
        return null;
    }

    private static byte[] readHead(InputStream in) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int matched = 0;
        while (matched < 4) {
            int c = in.read();
            if (c < 0 || head.size() > 32_768) throw new IOException("no request head");
            head.write(c);
            matched = c == "\r\n\r\n".charAt(matched) ? matched + 1 : c == '\r' ? 1 : 0;
        }
        return head.toByteArray();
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
