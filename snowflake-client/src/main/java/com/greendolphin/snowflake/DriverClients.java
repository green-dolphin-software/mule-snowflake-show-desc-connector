package com.greendolphin.snowflake;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The JDBC driver keeps one HTTP client (with its own thread) per proxy address, for the life of the JVM. Every call here
 * has its own proxy address, so the client of a finished call is closed and forgotten. The driver has no public method
 * for that, so this uses its internal one; the driver version is pinned and a unit test counts the threads.
 */
final class DriverClients {
    /** Ports of calls whose thread is still running. Their clients are left alone. */
    static final Set<Integer> ACTIVE = ConcurrentHashMap.newKeySet();

    private DriverClients() {}

    static synchronized void sweep() {
        try {
            Class<?> util = Class.forName("net.snowflake.client.internal.core.HttpUtil");
            Class<?> keyType = Class.forName("net.snowflake.client.internal.core.HttpClientSettingsKey");
            Method host = keyType.getMethod("getProxyHost");
            Method port = keyType.getMethod("getProxyPort");
            Method user = keyType.getMethod("getProxyUser");
            Method remove = util.getDeclaredMethod("removeHttpClients", keyType);
            remove.setAccessible(true);
            Set<Object> keys = new HashSet<>();
            List<Map<?, ?>> maps = new ArrayList<>();
            for (String name : new String[]{"httpClient", "httpClientWithoutDecompression", "httpClientRoutePlanner", "connectionManagers"}) {
                Field f = util.getDeclaredField(name);
                f.setAccessible(true);
                Map<?, ?> map = (Map<?, ?>) f.get(null);
                maps.add(map);
                keys.addAll(map.keySet());
            }
            for (Object key : keys) {
                if (!"127.0.0.1".equals(host.invoke(key)) || !CallGate.USER.equals(user.invoke(key)) || ACTIVE.contains((Integer) port.invoke(key))) continue;
                remove.invoke(null, key);
                for (Map<?, ?> map : maps) map.remove(key);
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            // A driver that no longer has these internals keeps its clients; the call itself is not affected.
        }
    }
}
