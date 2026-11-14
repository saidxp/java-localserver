package httpserver.config;

import java.util.List;
import java.util.Map;

/** Immutable application configuration: virtual servers + custom error-page paths. */
public record AppConfig(
        List<VirtualServerConfig> servers,
        Map<Integer, String> errorPages
) {

    /** First server marked default, or the first server if none is marked. */
    public VirtualServerConfig defaultServer() {
        for (VirtualServerConfig s : servers) {
            if (s.isDefault()) return s;
        }
        return servers.isEmpty() ? null : servers.get(0);
    }
}
