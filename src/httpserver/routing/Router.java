package httpserver.routing;

import httpserver.config.AppConfig;
import httpserver.config.RouteConfig;
import httpserver.config.VirtualServerConfig;
import httpserver.handler.CgiHandler;
import httpserver.handler.DeleteHandler;
import httpserver.handler.ErrorPageHandler;
import httpserver.handler.Handler;
import httpserver.handler.MetricsHandler;
import httpserver.handler.RedirectHandler;
import httpserver.handler.SessionHandler;
import httpserver.handler.StaticFileHandler;
import httpserver.handler.UploadHandler;
import httpserver.http.HttpMethod;
import httpserver.http.HttpRequest;
import httpserver.http.HttpResponse;
import httpserver.http.HttpStatus;
import httpserver.server.PendingJob;
import httpserver.server.PendingJobs;
import httpserver.server.ServerMetrics;
import httpserver.session.SessionManager;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Resolves (port, request) to a virtual server, then to the longest-prefix
 * route and its handler. Method checks (405) happen here. Never throws to
 * the event loop.
 */
public final class Router {

    private final Map<Integer, List<VirtualServerConfig>> serversByPort;
    private final ErrorPageHandler errors;
    private final ServerMetrics metrics;
    private final RedirectHandler redirectHandler;
    private final SessionHandler sessionHandler;
    private final MetricsHandler metricsHandler;
    private final CgiHandler cgiHandler;
    private final StaticFileHandler staticHandler;
    private final UploadHandler uploadHandler;
    private final DeleteHandler deleteHandler;

    public Router(AppConfig config, SessionManager sessions) {
        this(config, sessions, new ServerMetrics(), job -> { });
    }

    /** jobs lets CGI routes run as pending jobs on the event loop. */
    public Router(AppConfig config, SessionManager sessions, ServerMetrics metrics, PendingJobs jobs) {
        this.serversByPort = config.serversByPort();
        this.metrics = metrics;
        this.errors = new ErrorPageHandler(config.errorPages());
        this.redirectHandler = new RedirectHandler();
        this.sessionHandler = new SessionHandler(sessions);
        this.metricsHandler = new MetricsHandler(metrics, sessions);
        this.cgiHandler = new CgiHandler(errors, jobs);
        this.staticHandler = new StaticFileHandler(errors);
        this.uploadHandler = new UploadHandler(errors);
        this.deleteHandler = new DeleteHandler(errors);
    }

    /**
     * Handle a request that answers right away (no CGI route). Returns null
     * when a pending job will deliver the response through its callback.
     */
    public HttpResponse handle(int port, HttpRequest req) {
        AtomicReference<HttpResponse> out = new AtomicReference<>();
        dispatch(port, req, out::set);
        return out.get();
    }

    /**
     * Handle a request on the given listening port. Calls onResponse now, or
     * later from the event loop when a CGI job finishes. Returns the pending
     * job, or null when the request is already answered.
     */
    public PendingJob dispatch(int port, HttpRequest req, Consumer<HttpResponse> onResponse) {
        HttpResponse resp;
        try {
            VirtualServerConfig server = resolveServer(port, req.header("host"));
            if (server == null) {
                resp = errors.build(HttpStatus.NOT_FOUND, "No server for port " + port);
            } else if (req.bodyLength() > server.clientMaxBodySize()) {
                resp = errors.build(HttpStatus.PAYLOAD_TOO_LARGE, "Body exceeds limit");
            } else {
                return route(server, req, onResponse);
            }
        } catch (Exception e) {
            // Never let an exception kill the event thread: answer 500.
            resp = errors.build(HttpStatus.INTERNAL_SERVER_ERROR, "Internal error: " + e.getMessage());
        }
        deliver(req, resp, onResponse);
        return null;
    }

    private void deliver(HttpRequest req, HttpResponse resp, Consumer<HttpResponse> onResponse) {
        if (req != null && req.method() == HttpMethod.HEAD
                && resp.forcedContentLength() < 0) {
            resp = Handler.applyHead(HttpMethod.HEAD, resp);
        }
        metrics.record(resp.statusCode());
        onResponse.accept(resp);
    }

    /** Build an error page (used by the connection layer for parse errors). */
    public HttpResponse error(HttpStatus status, String message) {
        return errors.build(status, message);
    }

    /**
     * Pick the virtual server for a port. With one server, return it.
     * Otherwise match the Host header, then prefer the default server on that
     * port, then the first one.
     */
    public VirtualServerConfig resolveServer(int port) {
        return resolveServer(port, null);
    }

    /** Pick the virtual server for a port and Host header. */
    public VirtualServerConfig resolveServer(int port, String hostHeader) {
        List<VirtualServerConfig> candidates = serversByPort.get(port);
        if (candidates == null || candidates.isEmpty()) return null;
        if (candidates.size() == 1) return candidates.get(0);

        String host = normalizeHost(hostHeader);
        if (!host.isEmpty()) {
            for (VirtualServerConfig s : candidates) {
                String configured = normalizeHost(s.host());
                if (!isWildcard(configured) && configured.equals(host)) return s;
            }
        }
        for (VirtualServerConfig s : candidates) {
            if (s.isDefault()) return s;
        }
        return candidates.get(0);
    }

    private static String normalizeHost(String value) {
        if (value == null) return "";
        String host = value.trim().toLowerCase(java.util.Locale.ROOT);
        if (host.startsWith("[")) {
            int end = host.indexOf(']');
            return end > 1 ? host.substring(1, end) : "";
        }
        int firstColon = host.indexOf(':');
        int lastColon = host.lastIndexOf(':');
        if (firstColon >= 0 && firstColon == lastColon) {
            return host.substring(0, firstColon); // strip the port
        }
        return host; // bare IPv6 address
    }

    private static boolean isWildcard(String host) {
        return host.isEmpty() || host.equals("0.0.0.0") || host.equals("::");
    }

    private PendingJob route(VirtualServerConfig server, HttpRequest req,
                             Consumer<HttpResponse> onResponse) {
        String path = req.path() == null ? "/" : req.path();

        // Path-traversal guard on the request target itself.
        if (path.contains("..")) {
            deliver(req, errors.build(HttpStatus.FORBIDDEN, "Forbidden path"), onResponse);
            return null;
        }

        RouteConfig route = matchRoute(server, path);
        if (route == null) {
            deliver(req, errors.build(HttpStatus.NOT_FOUND, "No route for " + path), onResponse);
            return null;
        }

        Set<HttpMethod> allowed = allowedMethods(route);
        HttpMethod method = req.method();
        if (!isMethodAllowed(method, allowed)) {
            deliver(req, methodNotAllowed(req, allowed), onResponse);
            return null;
        }

        if (route.isCgi() && path.endsWith(route.cgiExtension())) {
            return cgiHandler.handle(req, server, route, resp -> deliver(req, resp, onResponse));
        }
        if (route.isCgi()) {
            // A non-CGI file under a CGI route must not be served as source.
            deliver(req, errors.build(HttpStatus.FORBIDDEN, "Forbidden path"), onResponse);
            return null;
        }
        deliver(req, dispatch(req, server, route, method), onResponse);
        return null;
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
                                  RouteConfig route, HttpMethod method) {
        if (route.isRedirect()) {
            return redirectHandler.handle(req, server, route);
        }
        if (route.session()) {
            return sessionHandler.handle(req, server, route);
        }
        if (route.metrics()) {
            return metricsHandler.handle(req, server, route);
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
