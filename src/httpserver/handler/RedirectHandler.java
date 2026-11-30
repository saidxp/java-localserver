package httpserver.handler;

import httpserver.config.RouteConfig;
import httpserver.config.VirtualServerConfig;
import httpserver.http.HttpMethod;
import httpserver.http.HttpRequest;
import httpserver.http.HttpResponse;
import httpserver.util.Html;

/** Serves redirect routes (301/302 + Location). */
public final class RedirectHandler implements Handler {

    private final ErrorPageHandler errors;

    public RedirectHandler(ErrorPageHandler errors) {
        this.errors = errors;
    }

    @Override
    public HttpResponse handle(HttpRequest request, VirtualServerConfig server, RouteConfig route) {
        HttpResponse.Builder b = HttpResponse.builder(route.redirectCode())
                .header("Location", route.redirect())
                .header("Content-Type", "text/html; charset=utf-8");
        if (request.method() == HttpMethod.HEAD) {
            return b.forcedContentLength(0).build();
        }
        String target = Html.escape(route.redirect());
        b.body("<html><body>Redirecting to <a href=\"" + target + "\">"
                + target + "</a></body></html>");
        return b.build();
    }
}
