package httpserver.routing;

import httpserver.config.AppConfig;
import httpserver.config.RouteConfig;
import httpserver.config.VirtualServerConfig;
import httpserver.http.HttpMethod;
import httpserver.http.HttpRequest;
import httpserver.http.HttpResponse;
import httpserver.session.SessionManager;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Unit tests for Router: longest prefix, default server fallback, 405. */
public class RouterTest {

    private static int passed = 0;
    private static int failed = 0;

    private static void check(String name, boolean ok, String detail) {
        if (ok) {
            passed++;
            System.out.println("  PASS  " + name);
        } else {
            failed++;
            System.out.println("  FAIL  " + name + "  " + detail);
        }
    }

    private static Set<HttpMethod> methods(HttpMethod... ms) {
        return new LinkedHashSet<>(List.of(ms));
    }

    private static RouteConfig route(String path, Set<HttpMethod> methods) {
        return new RouteConfig(path, methods, "www", "index.html", false, null, null,
                false, false, null, null);
    }

    private static HttpRequest request(String method, String target) {
        return new HttpRequest.Builder()
                .method(method)
                .target(target)
                .version("HTTP/1.1")
                .addHeader("Host", "x")
                .build();
    }

    public static void main(String[] args) {
        VirtualServerConfig main = new VirtualServerConfig("main", "0.0.0.0",
                List.of(8080), true, "www", "index.html", 1_048_576L, List.of(
                route("/", methods(HttpMethod.GET, HttpMethod.HEAD)),
                route("/files", methods(HttpMethod.GET, HttpMethod.HEAD)),
                route("/files/private", methods(HttpMethod.GET, HttpMethod.HEAD))));

        VirtualServerConfig other = new VirtualServerConfig("other", "0.0.0.0",
                List.of(8080), false, "www", "index.html", 1_048_576L, List.of(
                route("/", methods(HttpMethod.GET, HttpMethod.HEAD))));

        AppConfig config = new AppConfig(List.of(main, other), Map.of());
        Router router = new Router(config, new SessionManager());

        // 1) Longest prefix match, boundary safe.
        check("longest prefix /files for /files/a.txt",
                "/files".equals(Router.matchRoute(main, "/files/a.txt").path()),
                Router.matchRoute(main, "/files/a.txt").path());
        check("longest prefix /files/private for /files/private/x",
                "/files/private".equals(Router.matchRoute(main, "/files/private/x").path()),
                Router.matchRoute(main, "/files/private/x").path());
        check("root route for unknown path",
                "/".equals(Router.matchRoute(main, "/zzz").path()),
                Router.matchRoute(main, "/zzz").path());

        // 2) Virtual server selection: default on that port wins; single server wins.
        check("default server on shared port selected",
                "main".equals(router.resolveServer(8080, request("GET", "/")).name()),
                router.resolveServer(8080, request("GET", "/")).name());
        AppConfig single = new AppConfig(List.of(
                new VirtualServerConfig("solo", "0.0.0.0", List.of(9090), false,
                        "www", "index.html", 1_048_576L,
                        List.of(route("/", methods(HttpMethod.GET, HttpMethod.HEAD))))),
                Map.of());
        Router singleRouter = new Router(single, new SessionManager());
        check("only server on port selected",
                "solo".equals(singleRouter.resolveServer(9090, request("GET", "/")).name()),
                String.valueOf(singleRouter.resolveServer(9090, request("GET", "/"))));

        // 3) 405 for a method not allowed on the route, with Allow header.
        HttpResponse resp = router.handle(8080, request("POST", "/"));
        check("POST on GET-only route -> 405", resp.statusCode() == 405, "" + resp.statusCode());
        check("405 has Allow header",
                "GET, HEAD".equals(resp.header("Allow")), String.valueOf(resp.header("Allow")));

        // 4) HEAD is accepted on a GET route (may reach static handler; no file errors needed).
        HttpResponse head = router.handle(8080, request("HEAD", "/does-not-exist.html"));
        check("HEAD accepted (not 405)", head.statusCode() != 405, "" + head.statusCode());

        System.out.println("RouterTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
