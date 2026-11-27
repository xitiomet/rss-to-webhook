package org.openstatic;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

class AdminServletTest
{
    @TempDir Path directory;

    @Test
    void jettyLoggingSuppressesInfoButKeepsWarningsAndErrors()
    {
        for (String name : new String[] { "org.eclipse.jetty.server.Server", "org.eclipse.jetty.client.HttpClient" })
        {
            Logger logger = LoggerFactory.getLogger(name);
            assertFalse(logger.isInfoEnabled(), name);
            assertTrue(logger.isWarnEnabled(), name);
            assertTrue(logger.isErrorEnabled(), name);
        }
        assertTrue(LoggerFactory.getLogger("org.openstatic").isInfoEnabled());
    }

    @Test
    void protectedAdminServesUiAndPersistsValidatedConfiguration() throws Exception
    {
        Path file = directory.resolve("nested/settings.json");
        ConfigStore config = new ConfigStore(file);
        try (FeedPoller poller = new FeedPoller(config); HttpClient client = HttpClient.newHttpClient())
        {
            Server server = RSStoWebhookMain.createServer("127.0.0.1", 0, config, poller, "test-password");
            try
            {
                server.start();
                String base = "http://127.0.0.1:" + ((ServerConnector) server.getConnectors()[0]).getLocalPort();
                for (String path : new String[] { "/style.css", "/login.js" })
                    assertEquals(200, client.send(HttpRequest.newBuilder(URI.create(base + path)).build(),
                        HttpResponse.BodyHandlers.ofString()).statusCode(), "Sign-in page assets must be public");
                HttpResponse<byte[]> favicon = client.send(HttpRequest.newBuilder(URI.create(base + "/favicon.ico")).build(),
                    HttpResponse.BodyHandlers.ofByteArray());
                assertEquals(200, favicon.statusCode(), "The favicon must be available before sign-in");
                assertEquals("image/x-icon", favicon.headers().firstValue("Content-Type").orElseThrow());
                try (var icon = AdminServlet.class.getResourceAsStream("/rss-to-webhook.ico"))
                {
                    assertNotNull(icon);
                    assertArrayEquals(icon.readAllBytes(), favicon.body());
                }
                HttpResponse<String> loginPage = client.send(HttpRequest.newBuilder(URI.create(base + "/")).build(),
                    HttpResponse.BodyHandlers.ofString());
                assertEquals(200, loginPage.statusCode());
                assertTrue(loginPage.body().contains("src=\"login.js\"") && !loginPage.body().contains("app.js"));
                assertTrue(loginPage.body().contains("href=\"favicon.ico\""));
                assertTrue(loginPage.headers().firstValue("WWW-Authenticate").isEmpty());
                for (String path : new String[] { "/app.js", "/api/config", "/api/status", "/api/entries", "/api/deliveries", "/api/test-send" })
                {
                    HttpResponse<String> denied = client.send(HttpRequest.newBuilder(URI.create(base + path)).build(),
                        HttpResponse.BodyHandlers.ofString());
                    assertEquals(401, denied.statusCode());
                    assertTrue(denied.headers().firstValue("WWW-Authenticate").isEmpty(), "Browser Basic auth prompt must not appear");
                }
                assertEquals(401, login(client, base, "wrong").statusCode());
                assertEquals(403, client.send(HttpRequest.newBuilder(URI.create(base + "/login"))
                    .header("Origin", "http://other.example").header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"password\":\"test-password\"}")).build(),
                    HttpResponse.BodyHandlers.ofString()).statusCode());
                HttpResponse<String> signedIn = login(client, base, "test-password");
                assertEquals(200, signedIn.statusCode());
                String setCookie = signedIn.headers().firstValue("Set-Cookie").orElseThrow();
                assertTrue(setCookie.contains("HttpOnly") && setCookie.contains("SameSite=Strict"));
                assertFalse(setCookie.contains("Path="), "Cookie must default to the proxy mount path");
                String auth = setCookie.split(";", 2)[0];
                HttpResponse<String> page = client.send(HttpRequest.newBuilder(URI.create(base + "/"))
                    .header("Cookie", auth).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, page.statusCode());
                assertTrue(page.body().contains("RSS to Webhook"));
                assertTrue(page.body().contains("href=\"style.css\"") && page.body().contains("src=\"app.js\""));
                assertTrue(page.body().contains("href=\"favicon.ico\""));
                assertFalse(page.body().matches("(?s).*(href|src)=\"/.*"), "UI must work below a proxy path prefix");
                assertTrue(page.headers().firstValue("Content-Security-Policy").orElseThrow().contains("frame-ancestors 'none'"));
                assertTabMarkup(page.body());
                assertEquals(200, client.send(HttpRequest.newBuilder(URI.create(base + "/app.js"))
                    .header("Cookie", auth).build(), HttpResponse.BodyHandlers.ofString()).statusCode());
                String valid = """
                    {"feeds":[{"url":"https://example.org/rss","intervalSeconds":120}],
                     "webhooks":[{"url":"https://example.org/hook"}]}
                    """;
                HttpResponse<String> saved = put(client, base, auth, valid, base, "application/json");
                assertEquals(200, saved.statusCode());
                assertEquals(120, new ConfigStore(file).get().feeds().getFirst().intervalSeconds());
                assertFalse(Files.readString(file).contains("test-password"));
                assertEquals(403, put(client, base, auth, valid, "http://other.example", "application/json").statusCode());
                HttpResponse<String> proxied = client.send(HttpRequest.newBuilder(URI.create(base + "/api/config"))
                    .header("Cookie", auth).header("Origin", "https://admin.example")
                    .header("X-Forwarded-Proto", "https").header("X-Forwarded-Host", "admin.example")
                    .header("Content-Type", "application/json").PUT(HttpRequest.BodyPublishers.ofString(valid)).build(),
                    HttpResponse.BodyHandlers.ofString());
                assertEquals(200, proxied.statusCode(), "HTTPS reverse proxy origin must be accepted");
                assertEquals(415, put(client, base, auth, valid, base, "text/plain").statusCode());
                assertEquals(400, put(client, base, auth, valid.replace("120", "59"), base, "application/json").statusCode());
                assertEquals(400, put(client, base, auth, "{", base, "application/json").statusCode());
                assertEquals(400, put(client, base, auth, valid + " {}", base, "application/json").statusCode());
                assertEquals(120, config.get().feeds().getFirst().intervalSeconds(), "Rejected updates must preserve configuration");
                HttpResponse<String> status = client.send(HttpRequest.newBuilder(URI.create(base + "/api/status"))
                    .header("Cookie", auth).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, status.statusCode());
                assertEquals(0, JsonFiles.JSON.readTree(status.body()).get("pendingCount").asInt());
                assertEquals(200, client.send(HttpRequest.newBuilder(URI.create(base + "/logout")).header("Cookie", auth)
                    .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString()).statusCode());
                assertEquals(401, client.send(HttpRequest.newBuilder(URI.create(base + "/api/status"))
                    .header("Cookie", auth).build(), HttpResponse.BodyHandlers.ofString()).statusCode(), "Sign-out must end the session");
                for (int i = 0; i < 5; i++)
                    assertEquals(401, login(client, base, "guess-" + i).statusCode());
                HttpResponse<String> throttled = login(client, base, "test-password");
                assertEquals(429, throttled.statusCode(), "Repeated failures must be throttled");
                assertTrue(throttled.headers().firstValue("Retry-After").isPresent());
            }
            finally
            {
                server.stop();
            }
        }
    }

    @Test
    void entryBrowserAndTestSendApiAreProtectedAndReportActualDeliveryResult() throws Exception
    {
        try (FeedPollerTest.Fixtures fixtures = new FeedPollerTest.Fixtures();
             HttpClient client = HttpClient.newHttpClient())
        {
            ConfigStore config = new ConfigStore(directory.resolve("entries.json"));
            config.save(new AppConfig(java.util.List.of(new AppConfig.Feed(fixtures.url("/feed"), 60, true)),
                java.util.List.of(new AppConfig.Webhook(fixtures.url("/good"), false),
                    new AppConfig.Webhook(fixtures.url("/flaky"), false))));
            try (FeedPoller poller = new FeedPoller(config, new FeedPollerTest.TestClock()))
            {
                poller.tick();
                Server server = RSStoWebhookMain.createServer("127.0.0.1", 0, config, poller, "pw");
                try
                {
                    server.start();
                    String base = "http://127.0.0.1:" + ((ServerConnector) server.getConnectors()[0]).getLocalPort();
                    String auth = login(client, base, "pw").headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];
                    HttpResponse<String> page = client.send(HttpRequest.newBuilder(URI.create(base + "/api/entries?limit=1"))
                        .header("Cookie", auth).build(), HttpResponse.BodyHandlers.ofString());
                    assertEquals(200, page.statusCode());
                    var entries = JsonFiles.JSON.readTree(page.body());
                    assertEquals(1, entries.get("total").asInt());
                    String id = entries.get("entries").get(0).get("id").asText();
                    String body = JsonFiles.JSON.createObjectNode().put("entryId", id)
                        .put("webhookUrl", fixtures.url("/good")).toString();
                    assertEquals(401, client.send(HttpRequest.newBuilder(URI.create(base + "/api/test-send"))
                        .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                        HttpResponse.BodyHandlers.ofString()).statusCode());
                    HttpResponse<String> delivered = post(client, base, auth, body, base);
                    assertEquals(200, delivered.statusCode());
                    assertEquals(204, JsonFiles.JSON.readTree(delivered.body()).get("statusCode").asInt());
                    assertEquals(1, fixtures.good.size());
                    assertEquals(403, post(client, base, auth, body, "http://other.example").statusCode());
                    assertEquals(400, post(client, base, auth, "{}", base).statusCode());
                    assertEquals(400, post(client, base, auth, body.replace(id, "missing"), base).statusCode());
                    HttpResponse<String> failed = post(client, base, auth, body.replace("/good", "/flaky"), base);
                    assertEquals(502, failed.statusCode());
                    assertTrue(JsonFiles.JSON.readTree(failed.body()).get("error").asText().contains("503"));
                    assertEquals(0, poller.status().get("pendingCount").asInt());
                    HttpResponse<String> logPage = client.send(HttpRequest.newBuilder(URI.create(base + "/api/deliveries?failed=true"))
                        .header("Cookie", auth).build(), HttpResponse.BodyHandlers.ofString());
                    assertEquals(200, logPage.statusCode());
                    var failedLog = JsonFiles.JSON.readTree(logPage.body());
                    assertEquals(1, failedLog.get("total").asInt());
                    assertEquals(fixtures.url("/flaky"), failedLog.get("deliveries").get(0).get("webhookUrl").asText());
                    assertTrue(failedLog.get("deliveries").get(0).get("test").asBoolean());
                    assertEquals(2, poller.deliveries(0, 10, null, false).get("total").asInt());
                    for (String query : new String[] { "offset=-1", "limit=101", "offset=abc" })
                        assertEquals(400, client.send(HttpRequest.newBuilder(URI.create(base + "/api/entries?" + query))
                            .header("Cookie", auth).build(), HttpResponse.BodyHandlers.ofString()).statusCode());
                }
                finally
                {
                    server.stop();
                }
            }
        }
    }

    private static void assertTabMarkup(String html)
    {
        assertEquals(1, Pattern.compile("role=\"tablist\"").matcher(html).results().count());
        assertEquals(5, Pattern.compile("role=\"tabpanel\"").matcher(html).results().count());
        Matcher tabs = Pattern.compile("<button\\b(?=[^>]*\\brole=\"tab\")(?=[^>]*\\bid=\"([^\"]+)\")"
            + "(?=[^>]*\\baria-controls=\"([^\"]+)\")(?=[^>]*\\baria-selected=\"(true|false)\")[^>]*>").matcher(html);
        Set<String> tabIds = new HashSet<>();
        Set<String> panelIds = new HashSet<>();
        int selectedCount = 0;
        while (tabs.find())
        {
            String tabId = tabs.group(1);
            String panelId = tabs.group(2);
            boolean selected = Boolean.parseBoolean(tabs.group(3));
            assertTrue(tabIds.add(tabId), "Duplicate tab ID: " + tabId);
            assertTrue(panelIds.add(panelId), "Duplicate tab panel: " + panelId);
            Matcher panel = Pattern.compile("<section\\b(?=[^>]*\\bid=\"" + Pattern.quote(panelId) + "\")[^>]*>")
                .matcher(html);
            assertTrue(panel.find(), "Missing panel: " + panelId);
            String panelTag = panel.group();
            assertTrue(panelTag.contains("role=\"tabpanel\"") && panelTag.contains("aria-labelledby=\"" + tabId + "\""));
            assertEquals(!selected, Pattern.compile("\\bhidden\\b").matcher(panelTag).find(), panelId);
            assertTrue(tabs.group().contains(selected ? "tabindex=\"0\"" : "tabindex=\"-1\""), tabId);
            if (selected)
                selectedCount++;
        }
        assertEquals(5, tabIds.size());
        assertEquals(1, selectedCount);
    }

    private static HttpResponse<String> login(HttpClient client, String base, String password) throws Exception
    {
        return client.send(HttpRequest.newBuilder(URI.create(base + "/login")).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(JsonFiles.JSON.createObjectNode().put("password", password).toString())).build(),
            HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> post(HttpClient client, String base, String auth, String body, String origin) throws Exception
    {
        return client.send(HttpRequest.newBuilder(URI.create(base + "/api/test-send"))
            .header("Cookie", auth).header("Origin", origin).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> put(HttpClient client, String base, String auth, String body,
        String origin, String contentType) throws Exception
    {
        return client.send(HttpRequest.newBuilder(URI.create(base + "/api/config"))
            .header("Cookie", auth).header("Origin", origin).header("Content-Type", contentType)
            .PUT(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void cliAliasesAndConfigurationValidation() throws Exception
    {
        var arguments = RSStoWebhookMain.parseArguments(new String[] { "-p", "9090", "-f", "custom.json", "--password", "pw" });
        assertEquals(9090, arguments.port());
        assertEquals(Path.of("custom.json"), arguments.configFile());
        assertEquals("pw", arguments.password());
        assertEquals("127.0.0.1", arguments.bindAddress());
        var longArguments = RSStoWebhookMain.parseArguments(new String[] { "--port", "9091", "--config-file", "other.json" });
        assertEquals(9091, longArguments.port());
        assertEquals(Path.of("other.json"), longArguments.configFile());
        assertTrue(RSStoWebhookMain.parseArguments(new String[] { "--help" }).help());
        var defaults = RSStoWebhookMain.parseArguments(new String[0]);
        assertEquals(28215, defaults.port());
        assertEquals(Path.of("").toAbsolutePath().resolve(".rss-to-webhook.json"), defaults.configFile());
        Path launch = Files.createDirectories(directory.resolve("launch"));
        Path home = Files.createDirectories(directory.resolve("home"));
        assertEquals(launch.resolve(".rss-to-webhook.json"), RSStoWebhookMain.defaultConfigFile(launch, home));
        try (var probes = Files.list(launch))
        {
            assertEquals(0, probes.count(), "Writability probe must not leave files behind");
        }
        assertEquals(home.resolve(".rss-to-webhook.json"),
            RSStoWebhookMain.defaultConfigFile(directory.resolve("missing-or-unwritable"), home));
        assertThrows(org.apache.commons.cli.ParseException.class,
            () -> RSStoWebhookMain.parseArguments(new String[] { "-p", "0" }));
        assertThrows(org.apache.commons.cli.ParseException.class,
            () -> RSStoWebhookMain.parseArguments(new String[] { "--port", "abc" }));
        for (String bad : new String[] {
            "{\"feeds\":[],\"webhooks\":[{\"url\":\"file:///tmp/file\"}]}",
            "{\"feeds\":[],\"webhooks\":[{\"url\":\"https://user:pw@example.org\"}]}",
            "{\"feeds\":[{\"url\":\"https://example.org\",\"intervalSeconds\":60.5}],\"webhooks\":[]}",
            "{\"feeds\":[],\"webhooks\":[],\"typo\":true}",
            "{\"feeds\":[],\"webhooks\":[{\"url\":\"https://example.org\"},{\"url\":\"https://example.org\"}]}",
            "{\"feeds\":[],\"webhooks\":[{\"url\":\"https://example.org\",\"enabled\":\"false\"}]}"
        })
            assertThrows(IllegalArgumentException.class, () -> AppConfig.parse(JsonFiles.JSON.readTree(bad)), bad);
    }
}
