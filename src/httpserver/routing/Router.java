package httpserver.routing;

import httpserver.config.AppConfig;
import httpserver.config.RouteConfig;
import httpserver.config.VirtualServerConfig;
import httpserver.handler.CgiHandler;
import httpserver.handler.DeleteHandler;
import httpserver.handler.ErrorPageHandler;
import httpserver.handler.RedirectHandler;
import httpserver.handler.SessionHandler;
import httpserver.handler.StaticFileHandler;
import httpserver.handler.UploadHandler;
import httpserver.http.HttpMethod;
import httpserver.http.HttpRequest;
import httpserver.http.HttpResponse;
import httpserver.http.HttpStatus;
import httpserver.session.SessionManager;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Resolves (port, request) to a virtual server, then to the longest-prefix
 * route and its handler. Method checks (405) happen here. Never throws to
 * the event loop.
 */
public final class Router {

    private final AppConfig config;
    private final Map<Integer, List<VirtualServerConfig>> serversByPort;
    private final ErrorPageHandler errors;
    private final ErrorPageHandler defaultErrors;
    private final RedirectHandler redirectHandler;
    private final SessionHandler sessionHandler;
    private final CgiHandler cgiHandler;
    private final StaticFileHandler staticHandler;
    private final UploadHandler uploadHandler;
    private final DeleteHandler deleteHandler;

    public Router(AppConfig config, SessionManager sessions) {
        this.config = config;
        Map<Integer, List<VirtualServerConfig>> map = new LinkedHashMap<>();
        for (VirtualServerConfig s : config.servers()) {
            for (int port : s.ports()) {
                map.computeIfAbsent(port, k -> new ArrayList<>()).add(s);
            }
        }
        this.serversByPort = map;

        this.errors = new ErrorPageHandler(config.errorPages());
        this.defaultErrors = new ErrorPageHandler(null);
        this.redirectHandler = new RedirectHandler(errors);
        this.sessionHandler = new SessionHandler(sessions);
        this.cgiHandler = new CgiHandler(errors);
        this.staticHandler = new StaticFileHandler(errors);
        this.uploadHandler = new UploadHandler(errors);
        this.deleteHandler = new DeleteHandler(errors);
    }

    /** Handle a request on the given listening port. */
    public HttpResponse handle(int port, HttpRequest req) {
        try {
            VirtualServerConfig server = resolveServer(port, req);
            if (server == null) {
                return errors.build(HttpStatus.NOT_FOUND, "No server for port " + port);
            }
            return route(server, req);
        } catch (Exception e) {
            // Never let an exception kill the event thread: answer 500.
            return errors.build(HttpStatus.INTERNAL_SERVER_ERROR, "Internal error: " + e.getMessage());
        }
    }

    /** Build a default error page (used by the connection layer for parse errors). */
    public HttpResponse error(HttpStatus status, String message) {
        return defaultErrors.build(status, message);
    }

    /**
     * Pick the virtual server for a port. With one server, return it.
     * Otherwise prefer the default server on that port, then the first one.
     * (The configuration does not model per-host server names.)
     */
    public VirtualServerConfig resolveServer(int port, HttpRequest req) {
        List<VirtualServerConfig> candidates = serversByPort.get(port);
        if (candidates == null || candidates.isEmpty()) return null;
        if (candidates.size() == 1) return candidates.get(0);
        for (VirtualServerConfig s : candidates) {
            if (s.isDefault()) return s;
        }
        return candidates.get(0);
    }

    private HttpResponse route(VirtualServerConfig server, HttpRequest req) {
        String path = req.path() == null ? "/" : req.path();

        // Path-traversal guard on the request target itself.
        if (path.contains("..")) {
            return errors.build(HttpStatus.FORBIDDEN, "Forbidden path");
        }

        RouteConfig route = matchRoute(server, path);
        if (route == null) {
            return errors.build(HttpStatus.NOT_FOUND, "No route for " + path);
        }

        // Method acceptance (HEAD rides on GET). Empty config => GET/HEAD only.
        Set<HttpMethod> allowed = route.methods().isEmpty()
                ? ordered(HttpMethod.GET, HttpMethod.HEAD)
                : route.methods();
        HttpMethod method = req.method();
        HttpMethod forCheck = method == HttpMethod.HEAD ? HttpMethod.GET : method;
        boolean methodOk = (forCheck != null && allowed.contains(forCheck))
                || method == HttpMethod.OPTIONS
                || method == HttpMethod.HEAD;
        if (route.methods().isEmpty() && method == HttpMethod.HEAD) {
            methodOk = allowed.contains(HttpMethod.GET);
        }
        if (!methodOk) {
            HttpResponse r = errors.build(HttpStatus.METHOD_NOT_ALLOWED,
                    "Method " + req.methodName() + " not allowed");
            return r.toBuilder()
                    .header("Allow", String.join(", ", names(allowed)))
                    .build();
        }

        if (route.isRedirect()) {
            return redirectHandler.handle(req, server, route);
        }
        if (route.session()) {
            return sessionHandler.handle(req, server, route);
        }
        if (route.isCgi() && path.endsWith(route.cgiExtension())) {
            return cgiHandler.handle(req, server, route);
        }

        if (method == null) {
            return errors.build(HttpStatus.NOT_IMPLEMENTED, "Unsupported method");
        }
        switch (method) {
            case GET:
            case HEAD:
                return staticHandler.handle(req, server, route);
            case POST:
                if (route.upload()) {
                    return uploadHandler.handle(req, server, route);
                }
                return errors.build(HttpStatus.METHOD_NOT_ALLOWED, "POST not handled here");
            case DELETE:
                return deleteHandler.handle(req, server, route);
            default:
                return errors.build(HttpStatus.NOT_IMPLEMENTED, "Unsupported method");
        }
    }

    /** Longest prefix match, boundary-safe (nginx-style). */
    public static RouteConfig matchRoute(VirtualServerConfig server, String path) {
        RouteConfig best = null;
        for (RouteConfig r : server.routes()) {
            boolean matches;
            if (r.path().equals("/")) {
                matches = true; // catch-all root route
            } else {
                matches = path.equals(r.path())
                        || path.startsWith(r.path() + "/");
            }
            if (matches && (best == null || r.path().length() > best.path().length())) {
                best = r;
            }
        }
        return best;
    }

    private static Set<HttpMethod> ordered(HttpMethod... methods) {
        Set<HttpMethod> set = new LinkedHashSet<>();
        for (HttpMethod m : methods) set.add(m);
        return set;
    }

    private static List<String> names(Set<HttpMethod> methods) {
        List<String> out = new ArrayList<>();
        for (HttpMethod m : methods) out.add(m.name());
        return out;
    }
}
