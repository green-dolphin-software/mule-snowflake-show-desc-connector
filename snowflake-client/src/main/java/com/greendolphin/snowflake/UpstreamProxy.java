package com.greendolphin.snowflake;

import java.net.Authenticator;
import java.net.InetSocketAddress;
import java.net.PasswordAuthentication;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * The company proxy to use for a target, if any. Reads the same settings, in the same order, as the Snowflake JDBC driver
 * does when it connects by itself: with {@code http.useProxy=true} the {@code http.*} or {@code https.*} proxy properties,
 * otherwise the JVM's standard proxy selection.
 */
record UpstreamProxy(String host, int port, String user, String password, boolean tls) {

    String authorizationHeader() {
        if (user == null || user.isEmpty() || password == null || password.isEmpty()) return "";
        return "Proxy-Authorization: Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8)) + "\r\n";
    }

    @Override
    public String toString() {
        return "UpstreamProxy";
    }

    static UpstreamProxy forTarget(String targetHost, int targetPort) {
        return resolve(targetHost, targetPort, System::getProperty, System::getenv, ProxySelector.getDefault());
    }

    static UpstreamProxy resolve(String targetHost, int targetPort, UnaryOperator<String> prop, UnaryOperator<String> env, ProxySelector selector) {
        if (Boolean.parseBoolean(prop.apply("http.useProxy"))) {
            boolean http = set(prop.apply("http.proxyHost")) && set(prop.apply("http.proxyPort"));
            boolean https = set(prop.apply("https.proxyHost")) && set(prop.apply("https.proxyPort"));
            String protocol = set(prop.apply("http.proxyProtocol")) ? prop.apply("http.proxyProtocol") : https && !http ? "https" : "http";
            String p = protocol.equals("https") && https ? "https" : protocol.equals("http") && http ? "http" : null;
            if (p != null) {
                if (bypassed(targetHost, prop.apply("http.nonProxyHosts")) || bypassed(targetHost, env.apply("NO_PROXY"))) return null;
                return new UpstreamProxy(prop.apply(p + ".proxyHost"), Integer.parseInt(prop.apply(p + ".proxyPort").trim()),
                        prop.apply(p + ".proxyUser"), prop.apply(p + ".proxyPassword"), p.equals("https"));
            }
        }
        if (selector == null || targetHost.equals("127.0.0.1") || targetHost.equals("localhost")) return null;
        for (Proxy proxy : selector.select(URI.create((targetPort == 80 ? "http://" : "https://") + targetHost + ":" + targetPort))) {
            if (proxy.type() != Proxy.Type.HTTP || !(proxy.address() instanceof InetSocketAddress)) continue;
            InetSocketAddress a = (InetSocketAddress) proxy.address();
            String scheme = targetPort == 80 ? "http" : "https";
            String user = prop.apply(scheme + ".proxyUser"), password = prop.apply(scheme + ".proxyPassword");
            if (!set(user)) {
                PasswordAuthentication auth = Authenticator.requestPasswordAuthentication(a.getHostString(), null, a.getPort(), "http", "", "basic", null, Authenticator.RequestorType.PROXY);
                if (auth != null) {
                    user = auth.getUserName();
                    password = new String(auth.getPassword());
                }
            }
            return new UpstreamProxy(a.getHostString(), a.getPort(), user, password, false);
        }
        return null;
    }

    private static boolean set(String v) {
        return v != null && !v.isEmpty();
    }

    static boolean bypassed(String host, String patterns) {
        if (!set(patterns)) return false;
        String h = host.toLowerCase(Locale.ROOT);
        for (String raw : patterns.toLowerCase(Locale.ROOT).split("[|,]")) {
            String p = raw.trim();
            if (p.isEmpty()) continue;
            if (p.startsWith(".")) p = "*" + p;
            StringBuilder regex = new StringBuilder();
            for (String part : p.split("\\*", -1)) regex.append(regex.length() == 0 ? "" : ".*").append(part.isEmpty() ? "" : Pattern.quote(part));
            if (p.startsWith("*")) regex.insert(0, ".*");
            if (h.matches(regex.toString())) return true;
        }
        return false;
    }
}
