package httpserver.server;

import httpserver.config.AppConfig;
import httpserver.config.VirtualServerConfig;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Binds one listening channel per unique port, grouping all virtual servers
 * that share that port. All channels run on the shared EventLoop.
 */
public final class ListenerGroup {

    private final List<Listener> listeners = new ArrayList<>();

    public ListenerGroup(EventLoop loop, AppConfig config) throws IOException {
        Map<Integer, List<VirtualServerConfig>> byPort = new LinkedHashMap<>();
        for (VirtualServerConfig sc : config.servers()) {
            for (int port : sc.ports()) {
                byPort.computeIfAbsent(port, k -> new ArrayList<>()).add(sc);
            }
        }

        try {
            for (Map.Entry<Integer, List<VirtualServerConfig>> e : byPort.entrySet()) {
                int port = e.getKey();
                List<VirtualServerConfig> group = List.copyOf(e.getValue());
                VirtualServerConfig primary = group.get(0);

                InetSocketAddress addr = new InetSocketAddress(primary.host(), port);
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
}
