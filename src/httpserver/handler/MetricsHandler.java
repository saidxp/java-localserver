package httpserver.handler;

import httpserver.config.RouteConfig;
import httpserver.config.VirtualServerConfig;
import httpserver.http.HttpRequest;
import httpserver.http.HttpResponse;
import httpserver.http.HttpStatus;
import httpserver.server.ServerMetrics;
import httpserver.session.SessionManager;

/** Serves live server counters as JSON for the metrics route. */
public final class MetricsHandler implements Handler {

    private final ServerMetrics metrics;
    private final SessionManager sessions;

    public MetricsHandler(ServerMetrics metrics, SessionManager sessions) {
        this.metrics = metrics;
        this.sessions = sessions;
    }

    @Override
    public HttpResponse handle(HttpRequest request, VirtualServerConfig server, RouteConfig route) {
        HttpResponse resp = HttpResponse.builder(HttpStatus.OK)
                .header("Content-Type", "application/json; charset=utf-8")
                .header("Cache-Control", "no-store")
                .body(metrics.toJson(sessions.size()))
                .build();
        return Handler.applyHead(request.method(), resp);
    }
}
