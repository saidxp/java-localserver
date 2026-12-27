package httpserver.handler;

import httpserver.config.RouteConfig;
import httpserver.config.VirtualServerConfig;
import httpserver.http.HttpRequest;
import httpserver.http.HttpResponse;
import httpserver.http.HttpStatus;
import httpserver.session.Cookie;
import httpserver.session.Session;
import httpserver.session.SessionManager;
import httpserver.util.Html;

import java.util.Map;

/** Dynamic session demo route: sets a cookie and counts visits. */
public final class SessionHandler implements Handler {

    private final SessionManager sessions;

    public SessionHandler(SessionManager sessions) {
        this.sessions = sessions;
    }

    @Override
    public HttpResponse handle(HttpRequest request, VirtualServerConfig server, RouteConfig route) {
        Map<String, String> cookies = Cookie.parseRequest(request.header("cookie"));
        SessionManager.Resolved resolved = sessions.resolve(cookies);
        Session s = resolved.session;
        int visits = s.increment("visits");

        HttpResponse.Builder b = HttpResponse.builder(HttpStatus.OK)
                .header("Content-Type", "text/html; charset=utf-8");
        if (resolved.isNew) {
            b.header("Set-Cookie", Cookie.serialize(Session.COOKIE_NAME, s.id(),
                    route.path().equals("/") ? "/" : route.path(), 3600, true));
        }
        b.body("<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>Session</title></head><body>"
                + "<h1>Session demo</h1><p>Your session id: <code>" + Html.escape(s.id()) + "</code></p>"
                + "<p>You have visited this page <b>" + visits + "</b> time(s).</p>"
                + "</body></html>");
        return Handler.applyHead(request.method(), b.build());
    }
}
