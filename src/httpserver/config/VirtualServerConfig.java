package httpserver.config;

import java.util.List;

/**
 * Immutable configuration for one virtual server: host, ports, document root,
 * body-size limit, and routes.
 */
public record VirtualServerConfig(
        String name,
        String host,
        List<Integer> ports,
        boolean isDefault,
        String root,
        String index,
        long clientMaxBodySize,
        List<RouteConfig> routes
) {
}
