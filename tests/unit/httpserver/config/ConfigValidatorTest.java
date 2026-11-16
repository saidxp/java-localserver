package httpserver.config;

import httpserver.http.HttpMethod;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Unit tests for ConfigValidator: all errors are reported, with paths. */
public class ConfigValidatorTest {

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

    private static RouteConfig route(String path, Set<HttpMethod> methods, String root,
                                     String redirect, httpserver.http.HttpStatus redirectCode) {
        return new RouteConfig(path, methods, root, "index.html", false, null, null,
                false, false, redirect, redirectCode);
    }

    private static VirtualServerConfig server(String name, String host, List<Integer> ports,
                                               boolean isDefault, String root, long maxBody,
                                               List<RouteConfig> routes) {
        return new VirtualServerConfig(name, host, ports, isDefault, root, "index.html", maxBody, routes);
    }

    public static void main(String[] args) {
        // 1) A valid config reports no errors.
        AppConfig ok = new AppConfig(List.of(
                server("main", "0.0.0.0", List.of(8080), true, "www", 1_048_576L,
                        List.of(route("/", Set.of(HttpMethod.GET), "www", null, null)))
        ), Map.of());
        check("valid config has no errors", ConfigValidator.validate(ok).isEmpty(),
                ConfigValidator.validate(ok).toString());

        // 2) Port out of range, bad route path, duplicate name.
        AppConfig bad = new AppConfig(List.of(
                server("a", "0.0.0.0", List.of(99999), true, "www", 1_048_576L,
                        List.of(route("bad-path", Set.of(HttpMethod.GET), "www", null, null))),
                server("a", "0.0.0.0", List.of(70000), false, "www", 1_048_576L, List.of())
        ), Map.of());
        List<String> errs = ConfigValidator.validate(bad);
        check("port 99999 out of range reported",
                errs.stream().anyMatch(e -> e.contains("port 99999 out of range")), errs.toString());
        check("route path must start with '/' reported",
                errs.stream().anyMatch(e -> e.contains("must start with '/'")), errs.toString());
        check("duplicate server name reported",
                errs.stream().anyMatch(e -> e.contains("duplicate server name")), errs.toString());
        check("non-positive body limit reported",
                ConfigValidator.validate(new AppConfig(List.of(
                        server("z", "0.0.0.0", List.of(8080), true, "www", 0L, List.of())
                ), Map.of())).stream().anyMatch(e -> e.contains("client_max_body_size")), "");

        // 3) Duplicate host/port and two default servers on the same port.
        AppConfig dup = new AppConfig(List.of(
                server("a", "0.0.0.0", List.of(8080), true, "www", 1_048_576L, List.of()),
                server("b", "0.0.0.0", List.of(8080), true, "www", 1_048_576L, List.of())
        ), Map.of());
        List<String> dupErrs = ConfigValidator.validate(dup);
        check("duplicate host/port reported",
                dupErrs.stream().anyMatch(e -> e.contains("duplicate host/port")), dupErrs.toString());
        check("more than one default on port reported",
                dupErrs.stream().anyMatch(e -> e.contains("more than one default server on port 8080")),
                dupErrs.toString());

        // 4) Missing root, missing error page, invalid redirect_code.
        AppConfig missing = new AppConfig(List.of(
                server("m", "0.0.0.0", List.of(8080), true, "no-such-root", 1_048_576L,
                        List.of(route("/moved", Set.of(HttpMethod.GET), "www", "/target", null)))
        ), Map.of(404, "no-such-error-page.html"));
        List<String> missingErrs = ConfigValidator.validate(missing);
        check("missing root reported",
                missingErrs.stream().anyMatch(e -> e.contains("root directory not found")),
                missingErrs.toString());
        check("missing error page reported",
                missingErrs.stream().anyMatch(e -> e.contains("error_pages.404")),
                missingErrs.toString());
        check("invalid redirect_code reported",
                missingErrs.stream().anyMatch(e -> e.contains("redirect_code must be 301 or 302")),
                missingErrs.toString());

        System.out.println("ConfigValidatorTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
