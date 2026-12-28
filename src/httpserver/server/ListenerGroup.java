package httpserver.server;

import httpserver.config.AppConfig;
import httpserver.config.VirtualServerConfig;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Binds one listening channel per unique port, grouping all virtual servers
 * that share that port. All channels run on the shared EventLoop.
 */
public final class ListenerGroup {

    private final List<Listener> listeners = new ArrayList<>();

    public ListenerGroup(EventLoop loop, AppConfig config) throws IOException {
        try {
            for (Map.Entry<Integer, List<VirtualServerConfig>> e : config.serversByPort().entrySet()) {
                int port = e.getKey();
                List<VirtualServerConfig> group = List.copyOf(e.getValue());
                VirtualServerConfig primary = group.get(0);

                InetSocketAddress addr = new InetSocketAddress(bindHostFor(group), port);
                Listener listener = loop.listen(addr, port, group);
                listeners.add(listener);

                System.out.println("  server '" + primary.name() + "' listening on "
                        + primary.host() + ":" + port + (primary.isDefault() ? " (default)" : ""));
            }
        } catch (IOException e) {
            close();
            throw e;
        }
    }

    public void close() {
        for (Listener l : listeners) l.close();
    }

    /** Bind all shared ports on the wildcard address; hostnames are for matching. */
    private static String bindHostFor(List<VirtualServerConfig> group) {
        if (group.size() > 1) return "0.0.0.0";
        String host = group.get(0).host();
        if (host == null || host.isBlank()) return "0.0.0.0";
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        boolean isIp = host.matches("\\d{1,3}(\\.\\d{1,3}){3}") || host.contains(":");
        if (host.equals("localhost") || isIp) return host;
        return "0.0.0.0";
    }
}
