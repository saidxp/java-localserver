package httpserver.handler;

import httpserver.config.RouteConfig;
import httpserver.config.VirtualServerConfig;
import httpserver.http.HttpMethod;
import httpserver.http.HttpRequest;
import httpserver.http.HttpResponse;

/** One request handler. Produces a response from a request and its route. */
public interface Handler {

    HttpResponse handle(HttpRequest request, VirtualServerConfig server, RouteConfig route) throws Exception;

    /** For HEAD: keep the GET body's length in Content-Length, but send no body. */
    static HttpResponse applyHead(HttpMethod method, HttpResponse resp) {
        if (method == HttpMethod.HEAD) {
            int len = resp.bodyBytes().length;
            return resp.toBuilder()
                    .body(new byte[0])
                    .forcedContentLength(len)
                    .build();
        }
        return resp;
    }
}
