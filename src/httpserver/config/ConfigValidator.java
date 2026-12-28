package httpserver.config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Validates a mapped AppConfig. Collects EVERY problem with a path such as
 * "servers[1].ports[0]: port 99999 out of range". Returns an empty list when OK.
 */
public final class ConfigValidator {

    private ConfigValidator() { }

    /** Result of partial validation: valid servers/pages plus every error found. */
    public record Partial(AppConfig config, List<String> errors) { }

    public static List<String> validate(AppConfig config) {
        List<String> errors = new ArrayList<>();

        if (config.servers() == null || config.servers().isEmpty()) {
            errors.add("servers: config must contain at least one server");
        }

        Set<String> names = new HashSet<>();
        Set<String> hostPorts = new HashSet<>();
        Map<Integer, Integer> defaultOnPort = new HashMap<>();

        List<VirtualServerConfig> servers = config.servers() == null ? List.of() : config.servers();

        for (int i = 0; i < servers.size(); i++) {
            VirtualServerConfig sc = servers.get(i);
            String p = "servers[" + i + "]";

            errors.addAll(validateServerFields(sc, p));

            // Server name must be unique.
            if (sc.name() != null && !sc.name().isBlank() && !names.add(sc.name())) {
                errors.add(p + ".name: duplicate server name '" + sc.name() + "'");
            }

            // Port collisions and duplicate defaults are checked across servers.
            if (sc.ports() != null) {
                Set<String> seenKeys = new HashSet<>();
                for (int k = 0; k < sc.ports().size(); k++) {
                    int port = sc.ports().get(k);
                    String pp = p + ".ports[" + k + "]";
                    String key = sc.host() + ":" + port;
                    if (port >= 1 && port <= 65535) {
                        boolean newInServer = seenKeys.add(key);
                        boolean newGlobally = hostPorts.add(key);
                        if (!newInServer || !newGlobally) {
                            errors.add(pp + ": duplicate host/port " + key);
                        }
                    }
                    if (sc.isDefault()) {
                        Integer prev = defaultOnPort.get(port);
                        if (prev != null && prev != i) {
                            errors.add(pp + ": more than one default server on port " + port);
                        } else {
                            defaultOnPort.put(port, i);
                        }
                    }
                }
            }
        }

        validateErrorPages(config.errorPages(), errors, null);
        return errors;
    }

    /**
     * Validate servers and error pages one by one. A server with an error is
     * dropped, and the other valid servers are returned so the server can start.
     */
    public static Partial validatePartial(AppConfig config) {
        return validatePartial(config, Set.of());
    }

    /** Same as validatePartial, but skip servers that already failed mapping. */
    public static Partial validatePartial(AppConfig config, Set<Integer> skip) {
        List<String> errors = new ArrayList<>();
        List<VirtualServerConfig> servers = config.servers() == null ? List.of() : config.servers();
        if (servers.isEmpty()) {
            errors.add("servers: config must contain at least one server");
            return new Partial(new AppConfig(List.of(), Map.of()), errors);
        }

        List<VirtualServerConfig> validServers = new ArrayList<>();
        Set<String> names = new HashSet<>();
        Set<String> hostPorts = new HashSet<>();
        Map<Integer, Integer> defaultOnPort = new HashMap<>();

        for (int i = 0; i < servers.size(); i++) {
            if (skip.contains(i)) continue;
            VirtualServerConfig sc = servers.get(i);
            String p = "servers[" + i + "]";

            List<String> fieldErrors = validateServerFields(sc, p);
            if (!fieldErrors.isEmpty()) {
                errors.addAll(fieldErrors);
                continue;
            }

            List<String> conflicts = new ArrayList<>();
            if (names.contains(sc.name())) {
                conflicts.add(p + ".name: duplicate server name '" + sc.name() + "'");
            }
            List<String> keys = new ArrayList<>();
            Set<String> seenKeys = new HashSet<>();
            for (int k = 0; k < sc.ports().size(); k++) {
                int port = sc.ports().get(k);
                String key = sc.host() + ":" + port;
                keys.add(key);
                if (!seenKeys.add(key)) {
                    conflicts.add(p + ".ports[" + k + "]: duplicate host/port " + key);
                } else if (hostPorts.contains(key)) {
                    conflicts.add(p + ".ports[" + k + "]: duplicate host/port " + key);
                }
                if (sc.isDefault()) {
                    Integer prev = defaultOnPort.get(port);
                    if (prev != null && prev != i) {
                        conflicts.add(p + ".ports[" + k + "]: more than one default server on port " + port);
                    }
                }
            }
            if (!conflicts.isEmpty()) {
                errors.addAll(conflicts);
                continue;
            }

            validServers.add(sc);
            names.add(sc.name());
            hostPorts.addAll(keys);
            if (sc.isDefault()) {
                for (int port : sc.ports()) defaultOnPort.put(port, i);
            }
        }

        Map<Integer, String> validPages = new LinkedHashMap<>();
        validateErrorPages(config.errorPages(), errors, validPages);

        AppConfig out = new AppConfig(List.copyOf(validServers), Map.copyOf(validPages));
        return new Partial(out, errors);
    }

    private static List<String> validateServerFields(VirtualServerConfig sc, String p) {
        List<String> errors = new ArrayList<>();

        // Server name must not be empty.
        if (sc.name() == null || sc.name().isBlank()) {
            errors.add(p + ".name: server name must not be empty");
        }

        // Body limit must be positive.
        if (sc.clientMaxBodySize() <= 0) {
            errors.add(p + ".client_max_body_size: must be positive");
        }

        // Ports.
        if (sc.ports() == null || sc.ports().isEmpty()) {
            errors.add(p + ".ports: server '" + sc.name() + "' has no ports");
        } else {
            for (int k = 0; k < sc.ports().size(); k++) {
                int port = sc.ports().get(k);
                String pp = p + ".ports[" + k + "]";
                if (port < 1 || port > 65535) {
                    errors.add(pp + ": port " + port + " out of range");
                }
            }
        }

        // Server root and index must exist.
        if (sc.root() == null || !Files.isDirectory(Path.of(sc.root()))) {
            errors.add(p + ".root: root directory not found: " + sc.root());
        } else if (sc.index() != null && !Files.isRegularFile(Path.of(sc.root(), sc.index()))) {
            errors.add(p + ".index: index file not found: "
                    + Path.of(sc.root(), sc.index()));
        }

        // Routes.
        List<RouteConfig> routes = sc.routes() == null ? List.of() : sc.routes();
        for (int j = 0; j < routes.size(); j++) {
            RouteConfig r = routes.get(j);
            String rp = p + ".locations[" + j + "]";

            if (r.path() == null || !r.path().startsWith("/")) {
                errors.add(rp + ".path: route path must start with '/': " + r.path());
            }
            if (r.root() != null && !Files.isDirectory(Path.of(r.root()))) {
                errors.add(rp + ".root: root directory not found: " + r.root());
            }
            if (r.redirect() != null && r.redirectCode() == null) {
                errors.add(rp + ".redirect_code: redirect_code must be 301 or 302");
            }
            if (r.cgiExtension() != null && !r.cgiExtension().startsWith(".")) {
                errors.add(rp + ".cgi_extension: must start with '.': " + r.cgiExtension());
            }
        }

        return errors;
    }

    private static void validateErrorPages(Map<Integer, String> errorPages, List<String> errors,
                                           Map<Integer, String> validPages) {
        if (errorPages == null) return;
        for (Map.Entry<Integer, String> e : errorPages.entrySet()) {
            String file = e.getValue();
            if (file == null || !Files.isRegularFile(Path.of(file))) {
                errors.add("error_pages." + e.getKey() + ": file not found: " + file);
            } else if (validPages != null) {
                validPages.put(e.getKey(), file);
            }
        }
    }
}
