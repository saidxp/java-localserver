package httpserver.util;

import java.nio.file.Path;

/** Resolves a request sub-path under a document root without escaping it. */
public final class PathResolver {
    private PathResolver() { }

    /** Resolve subPath under base; returns null if it escapes base (traversal). */
    public static Path resolveUnder(Path base, String subPath) {
        String cleaned = subPath;
        while (cleaned.startsWith("/")) cleaned = cleaned.substring(1);
        Path resolved = base.resolve(cleaned).normalize();
        return resolved.startsWith(base) ? resolved : null;
    }

    /** Remove the matched route prefix from the request path. */
    public static String stripPrefix(String path, String routePath) {
        if (routePath.equals("/")) return path;
        if (path.length() == routePath.length()) return "";
        return path.substring(routePath.length()); // begins with '/' or is ""
    }
}
