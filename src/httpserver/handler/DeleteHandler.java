package httpserver.handler;

import httpserver.config.RouteConfig;
import httpserver.config.VirtualServerConfig;
import httpserver.http.HttpRequest;
import httpserver.http.HttpResponse;
import httpserver.http.HttpStatus;
import httpserver.util.Html;
import httpserver.util.PathResolver;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** Deletes a file under the route root (DELETE method). */
public final class DeleteHandler implements Handler {

    private final ErrorPageHandler errors;

    public DeleteHandler(ErrorPageHandler errors) {
        this.errors = errors;
    }

    @Override
    public HttpResponse handle(HttpRequest request, VirtualServerConfig server, RouteConfig route) {
        String base = route.root() != null ? route.root() : server.root();
        Path baseRoot = Paths.get(base).toAbsolutePath().normalize();
        Path target = PathResolver.resolveUnder(baseRoot, PathResolver.stripPrefix(request.path(), route.path()));
        if (target == null) return errors.build(HttpStatus.FORBIDDEN, "Forbidden path");

        try {
            if (Files.isRegularFile(target)) {
                Files.delete(target);
                return HttpResponse.builder(HttpStatus.OK)
                        .header("Content-Type", "application/json")
                        .body("{\"deleted\":\"" + Html.escape(target.getFileName().toString()) + "\"}")
                        .build();
            }
            if (Files.isDirectory(target)) {
                return errors.build(HttpStatus.FORBIDDEN, "Cannot delete a directory");
            }
            return errors.build(HttpStatus.NOT_FOUND, "Nothing to delete");
        } catch (IOException e) {
            return errors.build(HttpStatus.INTERNAL_SERVER_ERROR, "Delete failed");
        }
    }
}
