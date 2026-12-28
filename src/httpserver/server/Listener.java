package httpserver.server;

import httpserver.config.VirtualServerConfig;

import java.io.IOException;
import java.nio.channels.ServerSocketChannel;
import java.util.List;

/** One listening socket for one port, plus the virtual servers that use it. */
public final class Listener {

    private final ServerSocketChannel channel;
    private final int port;
    private final List<VirtualServerConfig> servers;

    Listener(ServerSocketChannel channel, int port, List<VirtualServerConfig> servers) {
        this.channel = channel;
        this.port = port;
        this.servers = servers;
    }

    public int port() { return port; }

    /** Default server on this port, or the first one when none is marked default. */
    public VirtualServerConfig primaryServer() {
        for (VirtualServerConfig s : servers) {
            if (s.isDefault()) return s;
        }
        return servers.get(0);
    }

    /** Largest body limit among servers on this port. */
    public long maxBodySize() {
        long max = 0;
        for (VirtualServerConfig s : servers) {
            max = Math.max(max, s.clientMaxBodySize());
        }
        return max;
    }

    public void close() {
        try {
            channel.close();
        } catch (IOException ignored) { }
    }
}
