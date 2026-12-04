package org.openstatic;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Deque;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

final class AdminServlet extends HttpServlet
{
    private static final int MAX_CONFIG_BYTES = 1024 * 1024;
    static final String COOKIE = "rsswh_session";
    private static final long SESSION_IDLE_MILLIS = 12L * 60 * 60 * 1000;
    private static final int MAX_FAILURES = 5;
    private static final long FAILURE_WINDOW_MILLIS = 5L * 60 * 1000;
    private final ConfigStore configs;
    private final FeedPoller poller;
    private final byte[] passwordHash;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Long> sessions = new ConcurrentHashMap<>();
    private final Map<String, Deque<Long>> failures = new ConcurrentHashMap<>();

    AdminServlet(ConfigStore configs, FeedPoller poller, String password)
    {
        this.configs = configs;
        this.poller = poller;
        passwordHash = password == null ? null : sha256(password);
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
        String path = request.getPathInfo();
        if (path == null)
            path = "/";
        String method = request.getMethod();
        if ("GET".equals(method) && "/favicon.ico".equals(path))
        {
            resource(response, "/rss-to-webhook.ico", "image/x-icon");
            return;
        }
        if ("GET".equals(method) && "/icon.png".equals(path))
        {
            resource(response, "/icon-128.png", "image/png");
            return;
        }
        if ("GET".equals(method) && "/style.css".equals(path))
        {
            resource(response, "/admin/style.css", "text/css");
            return;
        }
        if ("GET".equals(method) && "/login.js".equals(path))
        {
            resource(response, "/admin/login.js", "text/javascript");
            return;
        }
        if ("GET".equals(method) && "/pngj-license.txt".equals(path))
        {
            resource(response, "/META-INF/LICENSE-PNGJ.txt", "text/plain");
            return;
        }
        if ("POST".equals(method) && "/login".equals(path))
        {
            login(request, response);
            return;
        }
        if ("POST".equals(method) && "/logout".equals(path))
        {
            logout(request, response);
            return;
        }
        // Webhook receivers fetch iconUrl links without a session, so icons are public once a public URL is configured.
        if ("GET".equals(method) && path.startsWith("/res/") && !configs.get().publicUrl().isEmpty())
        {
            response.setHeader("Cache-Control", "public, max-age=86400");
            feedIcon(response, path.substring("/res/".length()));
            return;
        }
        if (!authenticated(request))
        {
            if ("GET".equals(method) && "/".equals(path))
                resource(response, "/admin/login.html", "text/html");
            else
                error(response, 401, "Authentication required");
            return;
        }
        if ("GET".equals(method))
        {
            if (path.startsWith("/res/"))
            {
                feedIcon(response, path.substring("/res/".length()));
                return;
            }
            switch (path)
            {
                case "/api/config" -> json(response, 200, configs.get().toJson());
                case "/api/settings" -> json(response, 200, settings(configs.get()));
                case "/api/status" -> json(response, 200, poller.status());
                case "/api/session" -> json(response, 200,
                    JsonFiles.JSON.createObjectNode().put("passwordProtected", passwordHash != null));
                case "/api/entries" -> browse(request, response);
                case "/api/deliveries" -> deliveries(request, response);
                case "/api/entry-request" -> entryRequest(request, response);
                case "/" -> resource(response, "/admin/index.html", "text/html");
                case "/app.js" -> resource(response, "/admin/app.js", "text/javascript");
                default -> error(response, 404, "Not found");
            }
        }
        else if ("PUT".equals(method) && "/api/config".equals(path))
        {
            save(request, response);
        }
        else if ("PUT".equals(method) && "/api/settings".equals(path))
        {
            saveSettings(request, response);
        }
        else if ("POST".equals(method) && "/api/test-send".equals(path))
        {
            testSend(request, response);
        }
        else if ("POST".equals(method) && "/api/feed-title".equals(path))
        {
            feedTitle(request, response);
        }
        else if ("POST".equals(method) && "/api/template-preview".equals(path))
        {
            templatePreview(request, response);
        }
        else
        {
            response.setHeader("Allow", "/api/config".equals(path) || "/api/settings".equals(path) ? "GET, PUT"
                : "/api/test-send".equals(path) || "/api/feed-title".equals(path)
                || "/api/template-preview".equals(path) ? "POST" : "GET");
            error(response, 405, "Method not allowed");
        }
    }

    private void templatePreview(HttpServletRequest request, HttpServletResponse response) throws IOException
    {
        JsonNode body = readBody(request, response);
        if (body == null)
            return;
        if (!body.isObject() || !body.path("format").isTextual() || !body.path("body").isTextual())
        {
            error(response, 400, "Provide a template object with format and body strings");
            return;
        }
        try
        {
            ObjectNode candidate = ((ObjectNode) body).deepCopy();
            if (!candidate.path("name").isTextual() || candidate.get("name").textValue().isBlank())
                candidate.put("name", "Preview");
            json(response, 200, poller.previewTemplate(AppConfig.parseTemplate(candidate)));
        }
        catch (IllegalArgumentException e)
        {
            error(response, 400, e.getMessage());
        }
    }

    private boolean authenticated(HttpServletRequest request)
    {
        if (passwordHash == null)
            return true;
        String token = sessionToken(request);
        if (token == null)
            return false;
        long now = System.currentTimeMillis();
        Long expires = sessions.get(token);
        if (expires == null || expires < now)
        {
            sessions.remove(token);
            return false;
        }
        sessions.put(token, now + SESSION_IDLE_MILLIS);
        return true;
    }

    private static String sessionToken(HttpServletRequest request)
    {
        Cookie[] cookies = request.getCookies();
        if (cookies != null)
            for (Cookie cookie : cookies)
                if (COOKIE.equals(cookie.getName()))
                    return cookie.getValue();
        return null;
    }

    private void login(HttpServletRequest request, HttpServletResponse response) throws IOException
    {
        JsonNode body = readBody(request, response);
        if (body == null)
            return;
        if (!body.isObject() || !body.path("password").isTextual() || body.size() != 1)
        {
            error(response, 400, "Provide a password string");
            return;
        }
        if (passwordHash == null)
        {
            json(response, 200, JsonFiles.JSON.createObjectNode().put("passwordProtected", false));
            return;
        }
        long now = System.currentTimeMillis();
        String client = request.getRemoteAddr();
        failures.values().forEach(times -> { synchronized (times) { times.removeIf(time -> time < now - FAILURE_WINDOW_MILLIS); } });
        failures.values().removeIf(times -> { synchronized (times) { return times.isEmpty(); } });
        if (failures.size() > 10000)
            failures.clear();
        Deque<Long> attempts = failures.computeIfAbsent(client, key -> new ArrayDeque<>());
        synchronized (attempts)
        {
            if (attempts.size() >= MAX_FAILURES)
            {
                long retry = Math.max(1, (attempts.peekFirst() + FAILURE_WINDOW_MILLIS - now + 999) / 1000);
                response.setHeader("Retry-After", Long.toString(retry));
                error(response, 429, "Too many failed sign-in attempts. Try again in " + retry + " seconds.");
                return;
            }
            if (!MessageDigest.isEqual(passwordHash, sha256(body.get("password").asText())))
            {
                attempts.addLast(now);
                error(response, 401, "Incorrect password");
                return;
            }
            attempts.clear();
        }
        sessions.values().removeIf(expires -> expires < now);
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        sessions.put(token, now + SESSION_IDLE_MILLIS);
        // No Path attribute: the browser scopes the cookie to the directory of this request, i.e. the mount path.
        response.addHeader("Set-Cookie", COOKIE + "=" + token + "; HttpOnly; SameSite=Strict"
            + (request.isSecure() ? "; Secure" : ""));
        json(response, 200, JsonFiles.JSON.createObjectNode().put("passwordProtected", true));
    }

    private void logout(HttpServletRequest request, HttpServletResponse response) throws IOException
    {
        String origin = request.getHeader("Origin");
        if (origin != null && !sameOrigin(origin, request))
        {
            error(response, 403, "Cross-origin requests are not allowed");
            return;
        }
        String token = sessionToken(request);
        if (token != null)
            sessions.remove(token);
        response.addHeader("Set-Cookie", COOKIE + "=; Max-Age=0; HttpOnly; SameSite=Strict"
            + (request.isSecure() ? "; Secure" : ""));
        json(response, 200, JsonFiles.JSON.createObjectNode().put("signedOut", true));
    }

    private static byte[] sha256(String value)
    {
        try
        {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        }
        catch (NoSuchAlgorithmException e)
        {
            throw new IllegalStateException(e);
        }
    }

    private void entryRequest(HttpServletRequest request, HttpServletResponse response) throws IOException
    {
        String entryId = request.getParameter("entryId");
        String webhookUrl = request.getParameter("webhookUrl");
        if (entryId == null || webhookUrl == null)
        {
            error(response, 400, "Provide entryId and webhookUrl parameters");
            return;
        }
        try
        {
            json(response, 200, poller.entryRequest(entryId, webhookUrl));
        }
        catch (IllegalArgumentException e)
        {
            error(response, 400, e.getMessage());
        }
    }

    private void deliveries(HttpServletRequest request, HttpServletResponse response) throws IOException
    {
        try
        {
            String offset = request.getParameter("offset");
            String limit = request.getParameter("limit");
            String webhookUrl = request.getParameter("webhookUrl");
            json(response, 200, poller.deliveries(offset == null ? 0 : Integer.parseInt(offset),
                limit == null ? 25 : Integer.parseInt(limit), webhookUrl == null || webhookUrl.isEmpty() ? null : webhookUrl,
                "true".equals(request.getParameter("failed"))));
        }
        catch (IllegalArgumentException e)
        {
            error(response, 400, e instanceof NumberFormatException ? "offset and limit must be integers" : e.getMessage());
        }
    }

    private void save(HttpServletRequest request, HttpServletResponse response) throws IOException
    {
        JsonNode body = readBody(request, response);
        if (body == null)
            return;
        // Like publicUrl, omitted templates are kept, so older scripts that only send feeds/webhooks don't drop them.
        if (body.isObject() && !body.has("templates"))
        {
            ObjectNode merged = ((ObjectNode) body).deepCopy();
            merged.set("templates", configs.get().toJson().get("templates"));
            body = merged;
        }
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
        AppConfig saved;
        try
        {
            // The feeds/webhooks form omits publicUrl, which is managed in global settings.
            AppConfig parsed = replacement;
            saved = body.has("publicUrl") ? configs.update(current -> parsed)
                : configs.update(current -> parsed.withPublicUrl(current.publicUrl()));
        }
        catch (IOException e)
        {
            System.err.println("Configuration save failed: " + e.getMessage());
            error(response, 500, "Unable to persist configuration; see server log");
            return;
        }
        json(response, 200, saved.toJson());
    }

    private static ObjectNode settings(AppConfig config)
    {
        return JsonFiles.JSON.createObjectNode().put("publicUrl", config.publicUrl());
    }

    private void saveSettings(HttpServletRequest request, HttpServletResponse response) throws IOException
    {
        JsonNode body = readBody(request, response);
        if (body == null)
            return;
        if (!body.isObject() || !body.path("publicUrl").isTextual() || body.size() != 1)
        {
            error(response, 400, "Provide a publicUrl string");
            return;
        }
        String publicUrl;
        try
        {
            publicUrl = AppConfig.validatePublicUrl(body.get("publicUrl").textValue());
        }
        catch (IllegalArgumentException e)
        {
            error(response, 400, e.getMessage());
            return;
        }
        try
        {
            json(response, 200, settings(configs.update(current -> current.withPublicUrl(publicUrl))));
        }
        catch (IOException e)
        {
            System.err.println("Settings save failed: " + e.getMessage());
            error(response, 500, "Unable to persist settings; see server log");
        }
    }

    private void feedTitle(HttpServletRequest request, HttpServletResponse response) throws IOException
    {
        JsonNode body = readBody(request, response);
        if (body == null)
            return;
        if (!body.isObject() || !body.path("url").isTextual() || body.size() != 1)
        {
            error(response, 400, "Provide a feed URL string");
            return;
        }
        String url;
        try
        {
            url = AppConfig.validateUrl(body.get("url").asText());
        }
        catch (IllegalArgumentException e)
        {
            error(response, 400, e.getMessage());
            return;
        }
        String title;
        try
        {
            title = poller.feedTitle(url);
        }
        catch (Exception e)
        {
            if (e instanceof InterruptedException)
                Thread.currentThread().interrupt();
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            System.err.println("Feed title lookup failed (" + url + "): " + message);
            error(response, 502, "Unable to look up feed title: " + message);
            return;
        }
        json(response, 200, JsonFiles.JSON.createObjectNode().put("title", title));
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
            response.setContentType(type.startsWith("text/") ? type + ";charset=utf-8" : type);
            stream.transferTo(response.getOutputStream());
        }
    }

    private void feedIcon(HttpServletResponse response, String name) throws IOException
    {
        if (!name.matches("[0-9a-f]{64}\\.png"))
        {
            error(response, 404, "Not found");
            return;
        }
        Path icon = configs.resourceDirectory().resolve(name);
        if (!Files.isRegularFile(icon, LinkOption.NOFOLLOW_LINKS))
        {
            error(response, 404, "Not found");
            return;
        }
        response.setContentType("image/png");
        try (InputStream stream = Files.newInputStream(icon))
        {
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
