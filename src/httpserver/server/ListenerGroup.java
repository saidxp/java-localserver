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
