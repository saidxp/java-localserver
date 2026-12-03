package httpserver.handler;

import httpserver.config.RouteConfig;
import httpserver.config.VirtualServerConfig;
import httpserver.http.HttpRequest;
import httpserver.http.HttpResponse;
import httpserver.http.HttpStatus;
import httpserver.util.Html;
import httpserver.util.MultipartParser;
import httpserver.util.PathResolver;
import httpserver.util.UrlUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/** Handles file uploads (raw body or multipart/form-data) into the route root. */
public final class UploadHandler implements Handler {

    private final ErrorPageHandler errors;

    public UploadHandler(ErrorPageHandler errors) {
        this.errors = errors;
    }

    @Override
    public HttpResponse handle(HttpRequest request, VirtualServerConfig server, RouteConfig route) {
        String base = route.root() != null ? route.root() : server.root();
        Path baseRoot = Paths.get(base).toAbsolutePath().normalize();
        Path target = PathResolver.resolveUnder(baseRoot, PathResolver.stripPrefix(request.path(), route.path()));
        if (target == null) return errors.build(HttpStatus.FORBIDDEN, "Forbidden path");
        return handleUpload(target, request);
    }

    private HttpResponse handleUpload(Path target, HttpRequest req) {
        try {
            Path dir = Files.isDirectory(target) ? target : target.getParent();
            if (dir == null) return errors.build(HttpStatus.BAD_REQUEST, "Bad upload target");
            Files.createDirectories(dir);

            String ct = req.header("content-type");
            List<String> saved = new ArrayList<>();

            if (ct != null && ct.toLowerCase().contains("multipart/form-data")) {
                String boundary = extractBoundary(ct);
                if (boundary == null) {
                    return errors.build(HttpStatus.BAD_REQUEST, "Missing multipart boundary");
                }
                for (MultipartParser.Part part : MultipartParser.parse(req.body(), boundary)) {
                    if (part.fileName == null || part.fileName.isEmpty()) continue;
                    String safe = sanitizeFileName(part.fileName);
                    Path out = dir.resolve(safe).normalize();
                    if (!out.startsWith(dir)) continue; // traversal guard
                    Files.write(out, part.content);
                    saved.add(safe);
                }
            } else {
                // raw body upload: name from ?name= or generated
                String name = UrlUtils.queryParam(req.queryString(), "name");
                if (name == null || name.isEmpty()) name = "upload-" + System.currentTimeMillis();
                String safe = sanitizeFileName(name);
                Path out = dir.resolve(safe).normalize();
                if (!out.startsWith(dir)) {
                    return errors.build(HttpStatus.FORBIDDEN, "Bad file name");
                }
                Files.write(out, req.body());
                saved.add(safe);
            }

            String body = saved.isEmpty()
                    ? "{\"saved\":[]}"
                    : "{\"saved\":[" + joinQuoted(saved) + "]}";
            return HttpResponse.builder(HttpStatus.CREATED)
                    .header("Content-Type", "application/json")
                    .body(body)
                    .build();
        } catch (IOException e) {
            return errors.build(HttpStatus.INTERNAL_SERVER_ERROR, "Upload failed");
        }
    }

    private static String extractBoundary(String contentType) {
        for (String seg : contentType.split(";")) {
            String t = seg.trim();
            if (t.toLowerCase().startsWith("boundary=")) {
                String b = t.substring("boundary=".length());
                if (b.startsWith("\"") && b.endsWith("\"") && b.length() > 1) {
                    b = b.substring(1, b.length() - 1);
                }
                return b;
            }
        }
        return null;
    }

    private static String sanitizeFileName(String raw) {
        String name = raw;
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) name = name.substring(slash + 1);
        name = name.replaceAll("[^A-Za-z0-9._-]", "_");
        if (name.isEmpty() || name.equals(".") || name.equals("..")) name = "file";
        return name;
    }

    private static String joinQuoted(List<String> list) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append('"').append(Html.escape(list.get(i))).append('"');
        }
        return sb.toString();
    }
}
