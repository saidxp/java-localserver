package httpserver.config;

import httpserver.http.HttpMethod;
import httpserver.http.HttpStatus;

import java.util.Set;

/**
 * Immutable configuration for one route ("location").
 */

public record RouteConfig(
        String path,
        Set<HttpMethod> methods,
        String root,
        String index,
        boolean directoryListing,
        String directoryResponse,
        String cgiExtension,
        boolean upload,
        boolean session,
        String redirect,
        HttpStatus redirectCode,
        boolean metrics
) {

    public RouteConfig(String path, Set<HttpMethod> methods, String root, String index,
                       boolean directoryListing, String directoryResponse, String cgiExtension,
                       boolean upload, boolean session, String redirect, HttpStatus redirectCode) {
        this(path, methods, root, index, directoryListing, directoryResponse,
                cgiExtension, upload, session, redirect, redirectCode, false);
    }

    public boolean isRedirect() { return redirect != null; }

    public boolean isCgi() { return cgiExtension != null; }
}
