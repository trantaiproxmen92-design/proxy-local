package com.proxylocal.web;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Serves the embedded static Web Dashboard UI under /__proxy/.
 */
public final class DashboardHandler implements HttpHandler {

    private static final String PREFIX = "/__proxy";
    private static final Map<String, String> CONTENT_TYPES = Map.of(
            ".html", "text/html; charset=utf-8",
            ".css", "text/css; charset=utf-8",
            ".js", "application/javascript; charset=utf-8",
            ".json", "application/json; charset=utf-8",
            ".svg", "image/svg+xml",
            ".ico", "image/x-icon"
    );

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
            return;
        }

        String rawPath = exchange.getRequestURI().getRawPath();
        if (PREFIX.equals(rawPath)) {
            exchange.getResponseHeaders().set("Location", "/__proxy/");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
            return;
        }

        String relative;
        if ("/favicon.ico".equals(rawPath)) {
            relative = "favicon.ico";
        } else {
            relative = rawPath.startsWith(PREFIX + "/")
                    ? rawPath.substring((PREFIX + "/").length())
                    : "";
        }
        if (relative.isEmpty()) {
            relative = "index.html";
        } else if ("check".equals(relative) || "check/".equals(relative)) {
            relative = "check.html";
        }

        if (relative.contains("..") || relative.contains("\\")) {
            sendText(exchange, 400, "Bad Request");
            return;
        }

        byte[] content = loadStaticResource(relative);
        if (content == null) {
            sendText(exchange, 404, "Not Found: " + relative);
            return;
        }

        exchange.getResponseHeaders().set("Content-Type", resolveContentType(relative));
        boolean isIcon = relative.endsWith(".ico") || relative.endsWith(".svg");
        exchange.getResponseHeaders().set("Cache-Control", isIcon ? "public, max-age=86400" : "no-cache");

        if ("HEAD".equalsIgnoreCase(method)) {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            return;
        }

        exchange.sendResponseHeaders(200, content.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(content);
        }
    }

    private static byte[] loadStaticResource(String relative) throws IOException {
        String classpathLocation = "/static/" + relative;
        try (InputStream in = DashboardHandler.class.getResourceAsStream(classpathLocation)) {
            if (in != null) {
                return in.readAllBytes();
            }
        }
        // Fallback for running directly without copying resources to classpath
        Path devPath = Path.of("src", "main", "resources", "static", relative).normalize();
        Path root = Path.of("src", "main", "resources", "static").toAbsolutePath().normalize();
        if (devPath.toAbsolutePath().normalize().startsWith(root) && Files.isRegularFile(devPath)) {
            return Files.readAllBytes(devPath);
        }
        return null;
    }

    private static String resolveContentType(String filename) {
        int dot = filename.lastIndexOf('.');
        if (dot >= 0) {
            String ext = filename.substring(dot).toLowerCase();
            return CONTENT_TYPES.getOrDefault(ext, "application/octet-stream");
        }
        return "application/octet-stream";
    }

    private static void sendText(HttpExchange exchange, int status, String message) throws IOException {
        byte[] bytes = message.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
