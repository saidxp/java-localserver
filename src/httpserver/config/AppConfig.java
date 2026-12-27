package httpserver.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Immutable application configuration: virtual servers + custom error-page paths. */
public record AppConfig(
        List<VirtualServerConfig> servers,
        Map<Integer, String> errorPages
) {

    /** Group each virtual server under every port it listens on. */
    public Map<Integer, List<VirtualServerConfig>> serversByPort() {
        Map<Integer, List<VirtualServerConfig>> map = new LinkedHashMap<>();
        for (VirtualServerConfig s : servers) {
            for (int port : s.ports()) {
                map.computeIfAbsent(port, k -> new ArrayList<>()).add(s);
            }
        }
        return map;
    }
}
