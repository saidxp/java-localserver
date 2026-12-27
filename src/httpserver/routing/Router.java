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
        this.serversByPort = groupByPort(config);

        this.errors = new ErrorPageHandler(config.errorPages());
        this.defaultErrors = new ErrorPageHandler(null);
        this.redirectHandler = new RedirectHandler(errors);
        this.sessionHandler = new SessionHandler(sessions);
        this.cgiHandler = new CgiHandler(errors);
        this.staticHandler = new StaticFileHandler(errors);
        this.uploadHandler = new UploadHandler(errors);
        this.deleteHandler = new DeleteHandler(errors);
    }

    /** Group each virtual server under every port it listens on. */
    private static Map<Integer, List<VirtualServerConfig>> groupByPort(AppConfig config) {
        Map<Integer, List<VirtualServerConfig>> map = new LinkedHashMap<>();
        for (VirtualServerConfig s : config.servers()) {
            for (int port : s.ports()) {
                map.computeIfAbsent(port, k -> new ArrayList<>()).add(s);
            }
        }
        return map;
    }

    /** Handle a request on the given listening port. */
    public HttpResponse handle(int port, HttpRequest req) {
        try {
            VirtualServerConfig server = resolveServer(port);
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
    public VirtualServerConfig resolveServer(int port) {
        List<VirtualServerConfig> candidates = serversByPort.get(port);
        if (candidates == null || candidates.isEmpty()) return null;
        if (candidates.size() == 1) return candidates.get(0);
        for (VirtualServerConfig s : candidates) {
            if (s.isDefault()) return s;
        }
        return candidates.get(0);
    }

    private HttpResponse route(VirtualServerConfig server, HttpRequest req) {
        // < path > \\ {} 
        String path = req.path() == null ? "/" : req.path();

        // Path-traversal guard on the request target itself.
        if (path.contains("..")) {
            return errors.build(HttpStatus.FORBIDDEN, "Forbidden path");
        }

        RouteConfig route = matchRoute(server, path);
        if (route == null) {
            return errors.build(HttpStatus.NOT_FOUND, "No route for " + path);
        }

        Set<HttpMethod> allowed = allowedMethods(route);
        HttpMethod method = req.method();
        if (!isMethodAllowed(method, allowed)) {
            return methodNotAllowed(req, allowed);
        }
        return dispatch(req, server, route, path, method);
    }

    /** Route methods, or GET and HEAD when the route lists none. */
    private static Set<HttpMethod> allowedMethods(RouteConfig route) {
        if (!route.methods().isEmpty()) return route.methods();
        return defaultMethods();
    }

    /**
     * OPTIONS is always accepted. HEAD rides on GET, so a GET route also
     * accepts HEAD.
     */
    private static boolean isMethodAllowed(HttpMethod method, Set<HttpMethod> allowed) {
        if (method == null) return false;
        if (method == HttpMethod.OPTIONS) return true;
        if (allowed.contains(method)) return true;
        return method == HttpMethod.HEAD && allowed.contains(HttpMethod.GET);
    }

    /** Build the 405 response with an Allow header that lists the route methods. */
    private HttpResponse methodNotAllowed(HttpRequest req, Set<HttpMethod> allowed) {
        return errors.build(HttpStatus.METHOD_NOT_ALLOWED,
                "Method " + req.methodName() + " not allowed")
                .toBuilder()
                .header("Allow", String.join(", ", names(allowed)))
                .build();
    }

    /** Call the handler that belongs to this route and method. */
    private HttpResponse dispatch(HttpRequest req, VirtualServerConfig server,
                                  RouteConfig route, String path, HttpMethod method) {
        if (route.isRedirect()) {
            return redirectHandler.handle(req, server, route);
        }
        if (route.session()) {
            return sessionHandler.handle(req, server, route);
        }
        if (route.isCgi() && path.endsWith(route.cgiExtension())) {
            return cgiHandler.handle(req, server, route);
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
            if (matchesPrefix(r.path(), path)
                    && (best == null || r.path().length() > best.path().length())) {
                best = r;
            }
        }
        return best;
    }

    /** True for the "/" catch-all, an exact match, or a path under the route. */
    private static boolean matchesPrefix(String routePath, String path) {
        if (routePath.equals("/")) return true;
        return path.equals(routePath) || path.startsWith(routePath + "/");
    }

    private static Set<HttpMethod> defaultMethods() {
        Set<HttpMethod> set = new LinkedHashSet<>();
        set.add(HttpMethod.GET);
        set.add(HttpMethod.HEAD);
        return set;
    }

    private static List<String> names(Set<HttpMethod> methods) {
        List<String> out = new ArrayList<>();
        for (HttpMethod m : methods) out.add(m.name());
        return out;
    }
}
