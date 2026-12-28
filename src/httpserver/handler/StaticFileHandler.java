package httpserver.handler;

import httpserver.config.RouteConfig;
import httpserver.config.VirtualServerConfig;
import httpserver.http.HttpRequest;
import httpserver.http.HttpResponse;
import httpserver.http.HttpStatus;
import httpserver.util.Html;
import httpserver.util.MimeTypes;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Serves static files, directory index files, and directory listings. */
public final class StaticFileHandler implements Handler {

    private final ErrorPageHandler errors;

    public StaticFileHandler(ErrorPageHandler errors) {
        this.errors = errors;
    }

    @Override
    public HttpResponse handle(HttpRequest request, VirtualServerConfig server, RouteConfig route) {
        Path target = Handler.resolveTarget(request, server, route);
        if (target == null) return errors.build(HttpStatus.FORBIDDEN, "Forbidden path");

        HttpResponse resp = serveStatic(request, server, route, target);
        return Handler.applyHead(request.method(), resp);
    }

    private HttpResponse serveStatic(HttpRequest request, VirtualServerConfig server, RouteConfig route, Path target) {
        try {
            if (Files.isRegularFile(target)) return fileResponse(target);

            if (Files.isDirectory(target)) {
                if (route.directoryListing() && request.path() != null
                        && !request.path().endsWith("/")) {
                    return HttpResponse.builder(HttpStatus.MOVED_PERMANENTLY)
                            .header("Location", request.path() + "/")
                            .build();
                }
                String indexName = route.index() != null ? route.index() : server.index();
                Path indexFile = target.resolve(indexName).normalize();
                if (Files.isRegularFile(indexFile) && indexFile.startsWith(target)) {
                    return fileResponse(indexFile);
                }
                if (route.directoryResponse() != null) {
                    Path resp = target.resolve(route.directoryResponse()).normalize();
                    if (Files.isRegularFile(resp) && resp.startsWith(target)) {
                        return fileResponse(resp);
                    }
                }
                if (route.directoryListing()) return directoryListing(target);
                return errors.build(HttpStatus.FORBIDDEN, "Directory listing denied");
            }

            return errors.build(HttpStatus.NOT_FOUND, "Not found: " + target.getFileName());
        } catch (IOException e) {
            return errors.build(HttpStatus.INTERNAL_SERVER_ERROR, "Read error");
        }
    }

    private HttpResponse fileResponse(Path file) throws IOException {
        byte[] content = Files.readAllBytes(file);
        return HttpResponse.builder(HttpStatus.OK)
                .header("Content-Type", MimeTypes.forFileName(file.getFileName().toString()))
                .body(content)
                .build();
    }

    private HttpResponse directoryListing(Path dir) {
        StringBuilder sb = new StringBuilder();
        sb.append("<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>Index of ")
          .append(Html.escape(dir.getFileName() == null ? "/" : dir.getFileName().toString()))
          .append("</title></head><body><h1>Directory Listing</h1><ul>");
        List<Path> entries = new ArrayList<>();
        try (var stream = Files.list(dir)) {
            stream.forEach(entries::add);
        } catch (IOException e) {
            return errors.build(HttpStatus.INTERNAL_SERVER_ERROR, "Cannot list dir");
        }
        entries.sort(Path::compareTo);
        for (Path p : entries) {
            String name = p.getFileName().toString();
            boolean isDir = Files.isDirectory(p);
            sb.append("<li><a href=\"").append(Html.escape(name)).append(isDir ? "/" : "").append("\">")
              .append(Html.escape(name)).append(isDir ? "/" : "").append("</a></li>");
        }
        sb.append("</ul></body></html>");
        return HttpResponse.builder(HttpStatus.OK)
                .header("Content-Type", "text/html; charset=utf-8")
                .body(sb.toString())
                .build();
    }
}
