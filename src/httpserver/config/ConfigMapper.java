package httpserver.config;

import httpserver.http.HttpMethod;
import httpserver.http.HttpStatus;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Maps the raw JSON tree to typed records. All defaults live here.
 * Structural problems are collected in the result so ConfigValidator /
 * ConfigLoader can report every error at once.
 */
public final class ConfigMapper {

    public record Result(AppConfig config, List<String> errors) { }

    private ConfigMapper() { }

    public static Result map(Object root) {
        List<String> errors = new ArrayList<>();

        if (!(root instanceof Map)) {
            errors.add("config.json root must be an object");
            return new Result(new AppConfig(List.of(), Map.of()), errors);
        }
        Map<?, ?> obj = (Map<?, ?>) root;

        List<VirtualServerConfig> servers = new ArrayList<>();
        Object serversNode = obj.get("servers");
        if (!(serversNode instanceof List) || ((List<?>) serversNode).isEmpty()) {
            errors.add("servers: config must contain a non-empty 'servers' array");
        } else {
            int idx = 0;
            for (Object s : (List<?>) serversNode) {
                VirtualServerConfig sc = parseServer(s, "servers[" + idx + "]", errors);
                if (sc == null) {
                    // Keep the index aligned so ConfigLoader can drop this server.
                    sc = new VirtualServerConfig("", "", List.of(), false,
                            "", "index.html", 0L, List.of());
                }
                servers.add(sc);
                idx++;
            }
        }

        Map<Integer, String> errorPages = new LinkedHashMap<>();
        Object ep = obj.get("error_pages");
        if (ep instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) ep).entrySet()) {
                String key = String.valueOf(e.getKey());
                try {
                    int code = Integer.parseInt(key);
                    errorPages.put(code, String.valueOf(e.getValue()));
                } catch (NumberFormatException ex) {
                    errors.add("error_pages." + key + ": status code must be a number");
                }
            }
        }

        return new Result(new AppConfig(List.copyOf(servers), Map.copyOf(errorPages)), errors);
    }

    private static VirtualServerConfig parseServer(Object node, String path, List<String> errors) {
        if (!(node instanceof Map)) {
            errors.add(path + ": server must be an object");
            return null;
        }
        Map<?, ?> m = (Map<?, ?>) node;

        String name = str(m.get("name"), "server");
        String host = str(m.get("host"), "0.0.0.0");
        boolean isDefault = Boolean.TRUE.equals(m.get("default"));
        String root = str(m.get("root"), "www");
        String index = str(m.get("index"), "index.html");
        long maxBody = longOf(m.get("client_max_body_size"), 1_048_576L);

        List<Integer> ports = new ArrayList<>();
        Object portsNode = m.get("ports");
        if (portsNode instanceof List) {
            int k = 0;
            for (Object p : (List<?>) portsNode) {
                if (p instanceof Number) {
                    ports.add(((Number) p).intValue());
                } else {
                    errors.add(path + ".ports[" + k + "]: port must be a number");
                }
                k++;
            }
        } else if (portsNode instanceof Number) {
            ports.add(((Number) portsNode).intValue());
        } else {
            errors.add(path + ".ports: server '" + name + "' needs a 'ports' array");
        }

        List<RouteConfig> routes = new ArrayList<>();
        Object locsNode = m.get("locations");
        if (locsNode instanceof List) {
            int j = 0;
            for (Object l : (List<?>) locsNode) {
                RouteConfig rc = parseRoute(l, path + ".locations[" + j + "]", errors);
                if (rc != null) routes.add(rc);
                j++;
            }
        }

        return new VirtualServerConfig(name, host, List.copyOf(ports), isDefault,
                root, index, maxBody, List.copyOf(routes));
    }

    private static RouteConfig parseRoute(Object node, String path, List<String> errors) {
        if (!(node instanceof Map)) {
            errors.add(path + ": location must be an object");
            return null;
        }
        Map<?, ?> m = (Map<?, ?>) node;

        String routePath = str(m.get("path"), "/");

        Set<HttpMethod> methods = new LinkedHashSet<>();
        Object mn = m.get("methods");
        if (mn instanceof List) {
            int k = 0;
            for (Object o : (List<?>) mn) {
                String raw = String.valueOf(o).toUpperCase(Locale.ROOT);
                HttpMethod parsed = HttpMethod.fromString(raw);
                if (parsed == null) {
                    errors.add(path + ".methods[" + k + "]: unknown method '" + raw + "'");
                } else {
                    methods.add(parsed);
                }
                k++;
            }
        }

        String root = m.get("root") == null ? null : String.valueOf(m.get("root"));
        String index = m.get("index") == null ? null : String.valueOf(m.get("index"));
        boolean listing = Boolean.TRUE.equals(m.get("directory_listing"));
        String dirResp = m.get("directory_response") == null ? null : String.valueOf(m.get("directory_response"));
        String cgiExt = m.get("cgi_extension") == null ? null : String.valueOf(m.get("cgi_extension"));
        boolean upload = Boolean.TRUE.equals(m.get("upload"));
        boolean session = Boolean.TRUE.equals(m.get("session"));
        boolean metrics = Boolean.TRUE.equals(m.get("metrics"));
        String redirect = m.get("redirect") == null ? null : String.valueOf(m.get("redirect"));
        int redirectCode = (int) longOf(m.get("redirect_code"), 301L);

        HttpStatus redirectStatus;
        if (redirectCode == HttpStatus.MOVED_PERMANENTLY.code()) {
            redirectStatus = HttpStatus.MOVED_PERMANENTLY;
        } else if (redirectCode == HttpStatus.FOUND.code()) {
            redirectStatus = HttpStatus.FOUND;
        } else {
            redirectStatus = null;
        }

        return new RouteConfig(routePath, Collections.unmodifiableSet(new LinkedHashSet<>(methods)),
                root, index, listing, dirResp, cgiExt, upload, session, redirect, redirectStatus, metrics);
    }

    private static String str(Object o, String def) {
        return o == null ? def : String.valueOf(o);
    }

    private static long longOf(Object o, long def) {
        if (o instanceof Number) return ((Number) o).longValue();
        if (o == null) return def;
        try {
            return Long.parseLong(String.valueOf(o));
        } catch (NumberFormatException e) {
            return def;
        }
    }
}
