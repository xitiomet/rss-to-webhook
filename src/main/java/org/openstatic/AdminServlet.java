package org.openstatic;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Locale;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

final class AdminServlet extends HttpServlet
{
    private static final int MAX_CONFIG_BYTES = 1024 * 1024;
    private final ConfigStore configs;
    private final FeedPoller poller;
    private final byte[] authorization;

    AdminServlet(ConfigStore configs, FeedPoller poller, String password)
    {
        this.configs = configs;
        this.poller = poller;
        authorization = password == null ? null : ("Basic " + Base64.getEncoder()
            .encodeToString(("admin:" + password).getBytes(StandardCharsets.UTF_8))).getBytes(StandardCharsets.UTF_8);
    }

    @Override
    protected void service(HttpServletRequest request, HttpServletResponse response) throws IOException
    {
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Content-Security-Policy",
            "default-src 'self'; script-src 'self'; style-src 'self'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'");
        String provided = request.getHeader("Authorization");
        if (authorization != null && (provided == null
            || !MessageDigest.isEqual(authorization, provided.getBytes(StandardCharsets.UTF_8))))
        {
            response.setHeader("WWW-Authenticate", "Basic realm=\"RSS to Webhook\", charset=\"UTF-8\"");
            error(response, 401, "Authentication required");
            return;
        }
        String path = request.getPathInfo();
        if (path == null)
            path = "/";
        if ("GET".equals(request.getMethod()))
        {
            switch (path)
            {
                case "/api/config" -> json(response, 200, configs.get().toJson());
                case "/api/status" -> json(response, 200, poller.status());
                case "/api/entries" -> browse(request, response);
                case "/" -> resource(response, "/admin/index.html", "text/html");
                case "/app.js" -> resource(response, "/admin/app.js", "text/javascript");
                case "/style.css" -> resource(response, "/admin/style.css", "text/css");
                default -> error(response, 404, "Not found");
            }
        }
        else if ("PUT".equals(request.getMethod()) && "/api/config".equals(path))
        {
            save(request, response);
        }
        else if ("POST".equals(request.getMethod()) && "/api/test-send".equals(path))
        {
            testSend(request, response);
        }
        else
        {
            response.setHeader("Allow", "/api/config".equals(path) ? "GET, PUT" : "/api/test-send".equals(path) ? "POST" : "GET");
            error(response, 405, "Method not allowed");
        }
    }

    private void save(HttpServletRequest request, HttpServletResponse response) throws IOException
    {
        JsonNode body = readBody(request, response);
        if (body == null)
            return;
        AppConfig replacement;
        try
        {
            replacement = AppConfig.parse(body);
        }
        catch (IllegalArgumentException e)
        {
            error(response, 400, e.getMessage());
            return;
        }
        try
        {
            configs.save(replacement);
        }
        catch (IOException e)
        {
            System.err.println("Configuration save failed: " + e.getMessage());
            error(response, 500, "Unable to persist configuration; see server log");
            return;
        }
        json(response, 200, replacement.toJson());
    }

    private void browse(HttpServletRequest request, HttpServletResponse response) throws IOException
    {
        try
        {
            int offset = request.getParameter("offset") == null ? 0 : Integer.parseInt(request.getParameter("offset"));
            int limit = request.getParameter("limit") == null ? 50 : Integer.parseInt(request.getParameter("limit"));
            json(response, 200, poller.entries(offset, limit, request.getParameter("feedUrl")));
        }
        catch (IllegalArgumentException e)
        {
            error(response, 400, "Invalid pagination: offset must be nonnegative and limit must be between 1 and 100");
        }
    }

    private void testSend(HttpServletRequest request, HttpServletResponse response) throws IOException
    {
        JsonNode body = readBody(request, response);
        if (body == null)
            return;
        if (!body.isObject() || !body.path("entryId").isTextual() || !body.path("webhookUrl").isTextual()
            || body.size() != 2)
        {
            error(response, 400, "Provide entryId and webhookUrl strings");
            return;
        }
        JsonNode result;
        try
        {
            result = poller.testSend(body.get("entryId").asText(), body.get("webhookUrl").asText());
        }
        catch (IllegalArgumentException e)
        {
            error(response, 400, e.getMessage());
            return;
        }
        catch (Exception e)
        {
            if (e instanceof InterruptedException)
                Thread.currentThread().interrupt();
            System.err.println("Test send failed: " + e.getMessage());
            error(response, 502, "Test send failed: " + e.getMessage());
            return;
        }
        json(response, 200, result);
    }

    private static JsonNode readBody(HttpServletRequest request, HttpServletResponse response) throws IOException
    {
        String origin = request.getHeader("Origin");
        if (origin != null && !sameOrigin(origin, request))
        {
            error(response, 403, "Cross-origin requests are not allowed");
            return null;
        }
        String type = request.getContentType();
        if (type == null || !"application/json".equals(type.split(";", 2)[0].trim().toLowerCase(Locale.ROOT)))
        {
            error(response, 415, "Content-Type must be application/json");
            return null;
        }
        byte[] body = request.getInputStream().readNBytes(MAX_CONFIG_BYTES + 1);
        if (body.length > MAX_CONFIG_BYTES)
        {
            error(response, 413, "Request body is too large");
            return null;
        }
        try
        {
            JsonNode parsed = JsonFiles.JSON.readTree(body);
            if (parsed == null)
            {
                error(response, 400, "JSON body is required");
                return null;
            }
            return parsed;
        }
        catch (JsonProcessingException e)
        {
            error(response, 400, e.getMessage());
            return null;
        }
    }

    // Uses the effective request origin, including Forwarded/X-Forwarded-* headers applied by Jetty.
    private static boolean sameOrigin(String origin, HttpServletRequest request)
    {
        try
        {
            java.net.URI uri = java.net.URI.create(origin);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            int port = uri.getPort() != -1 ? uri.getPort() : "https".equals(scheme) ? 443 : "http".equals(scheme) ? 80 : -1;
            return scheme.equalsIgnoreCase(request.getScheme()) && uri.getHost() != null
                && uri.getHost().equalsIgnoreCase(request.getServerName()) && port == request.getServerPort();
        }
        catch (IllegalArgumentException e)
        {
            return false;
        }
    }

    private static void resource(HttpServletResponse response, String name, String type) throws IOException
    {
        try (InputStream stream = AdminServlet.class.getResourceAsStream(name))
        {
            if (stream == null)
            {
                System.err.println("Missing admin resource: " + name);
                error(response, 500, "Admin resource is missing");
                return;
            }
            response.setContentType(type + ";charset=utf-8");
            stream.transferTo(response.getOutputStream());
        }
    }

    private static void error(HttpServletResponse response, int status, String message) throws IOException
    {
        json(response, status, JsonFiles.JSON.createObjectNode().put("error", message));
    }

    private static void json(HttpServletResponse response, int status, JsonNode value) throws IOException
    {
        response.setStatus(status);
        response.setContentType("application/json;charset=utf-8");
        JsonFiles.JSON.writeValue(response.getOutputStream(), value);
    }
}
