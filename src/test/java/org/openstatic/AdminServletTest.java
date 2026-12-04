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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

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
                for (String path : new String[] { "/style.css", "/login.js", "/icon.png" })
                    assertEquals(200, client.send(HttpRequest.newBuilder(URI.create(base + path)).build(),
                        HttpResponse.BodyHandlers.ofString()).statusCode(), "Sign-in page assets must be public");
                HttpResponse<String> license = client.send(HttpRequest.newBuilder(URI.create(base + "/pngj-license.txt")).build(),
                    HttpResponse.BodyHandlers.ofString());
                assertEquals(200, license.statusCode());
                assertTrue(license.body().contains("PNGJ"));
                assertTrue(license.body().contains("Apache License"));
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
                    {"feeds":[{"url":"https://example.org/rss","name":"News","intervalSeconds":120}],
                     "webhooks":[{"url":"https://example.org/hook","feedUrls":["https://example.org/rss"]}]}
                    """;
                HttpResponse<String> saved = put(client, base, auth, valid, base, "application/json");
                assertEquals(200, saved.statusCode());
                AppConfig stored = new ConfigStore(file).get();
                assertEquals(120, stored.feeds().getFirst().intervalSeconds());
                assertEquals("News", stored.feeds().getFirst().name());
                assertEquals(java.util.List.of("https://example.org/rss"), stored.webhooks().getFirst().feedUrls());
                assertEquals(JsonFiles.JSON.readTree(valid).get("webhooks").get(0).get("feedUrls"),
                    JsonFiles.JSON.readTree(saved.body()).get("webhooks").get(0).get("feedUrls"));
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
                assertEquals(400, put(client, base, auth, valid.replace(
                    "\"feedUrls\":[\"https://example.org/rss\"]", "\"feedUrls\":[\"https://example.org/unknown\"]"),
                    base, "application/json").statusCode());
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

    @Test
    void feedTitleLookupHandlesEmptyFeedsValidationAndFailures() throws Exception
    {
        try (FeedPollerTest.Fixtures fixtures = new FeedPollerTest.Fixtures();
             HttpClient client = HttpClient.newHttpClient())
        {
            fixtures.server.createContext("/empty-rss", exchange -> FeedPollerTest.Fixtures.respond(exchange, 200,
                "<rss version=\"2.0\"><channel><title>  PayPal Status - Event History  </title>"
                    + "<link>https://example.org/</link><description>Status</description></channel></rss>"));
            fixtures.server.createContext("/empty-atom", exchange -> FeedPollerTest.Fixtures.respond(exchange, 200,
                "<feed xmlns=\"http://www.w3.org/2005/Atom\"><title>Atom &amp; News</title>"
                    + "<id>urn:feed</id><updated>2026-01-01T00:00:00Z</updated></feed>"));
            fixtures.server.createContext("/untitled", exchange -> FeedPollerTest.Fixtures.respond(exchange, 200,
                "<rss version=\"2.0\"><channel><link>https://example.org/</link><description>News</description></channel></rss>"));
            fixtures.server.createContext("/unavailable", exchange -> FeedPollerTest.Fixtures.respond(exchange, 503, ""));
            fixtures.server.createContext("/unsafe", exchange -> FeedPollerTest.Fixtures.respond(exchange, 200,
                "<!DOCTYPE rss [<!ENTITY bad SYSTEM 'file:///does-not-exist'>]><rss>&bad;</rss>"));
            ConfigStore config = new ConfigStore(directory.resolve("title.json"));
            try (FeedPoller poller = new FeedPoller(config))
            {
                Server server = RSStoWebhookMain.createServer("127.0.0.1", 0, config, poller, "pw");
                try
                {
                    server.start();
                    String base = "http://127.0.0.1:" + ((ServerConnector) server.getConnectors()[0]).getLocalPort();
                    String body = JsonFiles.JSON.createObjectNode().put("url", fixtures.url("/empty-rss")).toString();
                    assertEquals(401, client.send(HttpRequest.newBuilder(URI.create(base + "/api/feed-title"))
                        .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                        HttpResponse.BodyHandlers.ofString()).statusCode());
                    String auth = login(client, base, "pw").headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];
                    for (String[] sample : new String[][] {
                        {"/empty-rss", "PayPal Status - Event History"}, {"/empty-atom", "Atom & News"}, {"/untitled", ""}
                    })
                    {
                        String json = JsonFiles.JSON.createObjectNode().put("url", fixtures.url(sample[0])).toString();
                        HttpResponse<String> result = postTitle(client, base, auth, json, base);
                        assertEquals(200, result.statusCode(), sample[0] + ": " + result.body());
                        assertEquals(sample[1], JsonFiles.JSON.readTree(result.body()).get("title").asText());
                    }
                    for (String invalid : new String[] {
                        "{}", "{\"url\":123}", "{\"url\":\"file:///tmp/feed\"}",
                        "{\"url\":\"http://user:pass@example.org/feed\"}",
                        "{\"url\":\"https://example.org/feed#fragment\"}",
                        "{\"url\":\"https://example.org/feed\",\"extra\":true}"
                    })
                        assertEquals(400, postTitle(client, base, auth, invalid, base).statusCode(), invalid);
                    assertEquals(403, postTitle(client, base, auth, body, "http://other.example").statusCode());
                    for (String path : new String[] { "/unavailable", "/unsafe" })
                    {
                        String json = JsonFiles.JSON.createObjectNode().put("url", fixtures.url(path)).toString();
                        HttpResponse<String> failure = postTitle(client, base, auth, json, base);
                        assertEquals(502, failure.statusCode(), path);
                        assertTrue(JsonFiles.JSON.readTree(failure.body()).get("error").asText().contains("Unable to look up feed title"));
                    }
                    assertTrue(config.get().feeds().isEmpty(), "Previewing a title must not modify the configuration");
                    assertEquals(0, poller.status().get("feeds").size(), "Previewing a title must not initialize a feed");
                }
                finally
                {
                    server.stop();
                }
            }
        }
    }

    @Test
    void cachedFeedIconsArePrivateUntilAPublicUrlIsSet() throws Exception
    {
        ConfigStore config = new ConfigStore(directory.resolve("icon-api.json"));
        String feedUrl = "https://example.org/feed";
        config.save(new AppConfig(java.util.List.of(new AppConfig.Feed(feedUrl, "News", 60, false)), java.util.List.of()));
        String filename = FeedReader.hash(feedUrl) + ".png";
        byte[] image;
        try (var source = AdminServlet.class.getResourceAsStream("/icon-64.png"))
        {
            assertNotNull(source);
            image = source.readAllBytes();
        }
        Files.write(config.resourceDirectory().resolve(filename), image);
        try (FeedPoller poller = new FeedPoller(config); HttpClient client = HttpClient.newHttpClient())
        {
            Server server = RSStoWebhookMain.createServer("127.0.0.1", 0, config, poller, "pw");
            try
            {
                server.start();
                String base = "http://127.0.0.1:" + ((ServerConnector) server.getConnectors()[0]).getLocalPort();
                String path = "/res/" + filename;
                assertEquals(401, client.send(HttpRequest.newBuilder(URI.create(base + path)).build(),
                    HttpResponse.BodyHandlers.ofByteArray()).statusCode());
                String auth = login(client, base, "pw").headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];
                HttpResponse<byte[]> icon = client.send(HttpRequest.newBuilder(URI.create(base + path))
                    .header("Cookie", auth).build(), HttpResponse.BodyHandlers.ofByteArray());
                assertEquals(200, icon.statusCode());
                assertEquals("image/png", icon.headers().firstValue("Content-Type").orElseThrow());
                assertArrayEquals(image, icon.body());
                HttpResponse<String> status = client.send(HttpRequest.newBuilder(URI.create(base + "/api/status"))
                    .header("Cookie", auth).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals("res/" + filename, JsonFiles.JSON.readTree(status.body()).get("feedIcons").get(feedUrl).asText());
                for (String bad : new String[] { "/res/not-a-hash.png", "/res/" + "0".repeat(64) + ".png" })
                    assertEquals(404, client.send(HttpRequest.newBuilder(URI.create(base + bad)).header("Cookie", auth).build(),
                        HttpResponse.BodyHandlers.ofString()).statusCode());

                assertEquals("", JsonFiles.JSON.readTree(client.send(HttpRequest.newBuilder(URI.create(base + "/api/settings"))
                    .header("Cookie", auth).build(), HttpResponse.BodyHandlers.ofString()).body()).get("publicUrl").asText());
                for (String invalid : new String[] { "{\"publicUrl\":\"ftp://example.org/\"}", "{\"publicUrl\":\"https://example.org/?a=b\"}",
                    "{\"publicUrl\":5}", "{\"publicUrl\":\"\",\"x\":1}" })
                    assertEquals(400, putSettings(client, base, auth, invalid, base).statusCode(), invalid);
                assertEquals(403, putSettings(client, base, auth, "{\"publicUrl\":\"\"}", "http://other.example").statusCode());
                HttpResponse<String> saved = putSettings(client, base, auth, "{\"publicUrl\":\" https://example.org/rsstowebhook \"}", base);
                assertEquals(200, saved.statusCode(), saved.body());
                assertEquals("https://example.org/rsstowebhook/", JsonFiles.JSON.readTree(saved.body()).get("publicUrl").asText());
                assertEquals(200, put(client, base, auth, "{\"feeds\":[{\"url\":\"" + feedUrl + "\",\"name\":\"News\"}],\"webhooks\":[]}",
                    base, "application/json").statusCode());
                assertEquals("https://example.org/rsstowebhook/", config.get().publicUrl(), "Saving feeds must keep the public URL");
                HttpResponse<byte[]> publicIcon = client.send(HttpRequest.newBuilder(URI.create(base + path)).build(),
                    HttpResponse.BodyHandlers.ofByteArray());
                assertEquals(200, publicIcon.statusCode(), "Icons are public once a public URL is set");
                assertArrayEquals(image, publicIcon.body());
                assertTrue(publicIcon.headers().firstValue("Cache-Control").orElseThrow().contains("public"));
                for (String traversal : new String[] { "/res/../icon-api.json", "/res/..%2Ficon-api.json" })
                    assertNotEquals(200, client.send(HttpRequest.newBuilder(URI.create(base + traversal)).build(),
                        HttpResponse.BodyHandlers.ofString()).statusCode(), traversal);
                assertEquals(401, client.send(HttpRequest.newBuilder(URI.create(base + "/api/status")).build(),
                    HttpResponse.BodyHandlers.ofString()).statusCode());
                assertEquals(200, putSettings(client, base, auth, "{\"publicUrl\":\"\"}", base).statusCode());
                assertEquals(401, client.send(HttpRequest.newBuilder(URI.create(base + path)).build(),
                    HttpResponse.BodyHandlers.ofByteArray()).statusCode(), "Clearing the public URL makes icons private again");
            }
            finally
            {
                server.stop();
            }
        }
    }

    private static void assertTabMarkup(String html)
    {
        assertEquals(1, Pattern.compile("role=\"tablist\"").matcher(html).results().count());
        assertEquals(6, Pattern.compile("role=\"tabpanel\"").matcher(html).results().count());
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
        assertEquals(6, tabIds.size());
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

    private static HttpResponse<String> postTitle(HttpClient client, String base, String auth, String body, String origin) throws Exception
    {
        return client.send(HttpRequest.newBuilder(URI.create(base + "/api/feed-title"))
            .header("Cookie", auth).header("Origin", origin).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> putSettings(HttpClient client, String base, String auth, String body, String origin)
        throws Exception
    {
        return client.send(HttpRequest.newBuilder(URI.create(base + "/api/settings"))
            .header("Cookie", auth).header("Origin", origin).header("Content-Type", "application/json")
            .PUT(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> put(HttpClient client, String base, String auth, String body,
        String origin, String contentType) throws Exception
    {
        return client.send(HttpRequest.newBuilder(URI.create(base + "/api/config"))
            .header("Cookie", auth).header("Origin", origin).header("Content-Type", contentType)
            .PUT(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void payloadTemplatesValidateRoundTripAndAreKeptWhenOmitted() throws Exception
    {
        ObjectNode valid = templateConfig("json", "{\"text\": \"\\\"{{ title }}\\\" {{content.0.value}} {{categories}}\"}");
        ObjectNode atom = ((ArrayNode) valid.get("templates")).addObject().put("name", "Atom").put("format", "xml")
            .put("body", "<e link=\"{{link}}\"><![CDATA[{{summary}}]]></e>").put("username", "bob").put("password", "s3cret");
        atom.putArray("headers").addObject().put("name", " X-Api-Key ").put("value", " key ");
        ((ArrayNode) valid.get("webhooks")).addObject().put("url", "https://example.org/hook").put("template", " T ");
        AppConfig parsed = AppConfig.parse(valid);
        assertEquals(parsed.templates().getFirst(), parsed.templateFor(parsed.webhooks().getFirst()));
        assertEquals(java.util.List.of(new AppConfig.Header("X-Api-Key", "key")), parsed.templates().get(1).headers());
        assertEquals(parsed, AppConfig.parse(parsed.toJson()));
        assertFalse(parsed.toJson().get("templates").get(0).has("password"), "Empty credentials are not written");

        ObjectNode duplicate = templateConfig("json", "{}");
        ((ArrayNode) duplicate.get("templates")).add(duplicate.get("templates").get(0).deepCopy());
        ObjectNode unknownReference = templateConfig("json", "{}");
        ((ArrayNode) unknownReference.get("webhooks")).addObject().put("url", "https://example.org/hook").put("template", "Other");
        ObjectNode unnamed = templateConfig("json", "{}");
        ((ObjectNode) unnamed.get("templates").get(0)).put("name", " ");
        ObjectNode colonUser = templateConfig("json", "{}");
        ((ObjectNode) colonUser.get("templates").get(0)).put("username", "a:b");
        ObjectNode authConflict = withHeaders("Authorization", "Bearer x");
        ((ObjectNode) authConflict.get("templates").get(0)).put("password", "pw");
        ObjectNode duplicateHeader = withHeaders("X-Key", "a", "x-key", "b");
        for (ObjectNode invalid : new ObjectNode[] {
            templateConfig("json", "{\"t\": \"{{tittle}}\"}"),
            templateConfig("json", "{\"t\": {{title}}}"),
            templateConfig("json", "{\"t\": \"say \\\"hi\\\"\", \"u\": {{title}}}"),
            templateConfig("json", "{\"t\": \"{{title\"}"),
            templateConfig("json", " "),
            templateConfig("xml", "<e>{{title}}</f>"),
            templateConfig("yaml", "t: {{title}}"),
            duplicate, unknownReference, unnamed, colonUser, authConflict, duplicateHeader,
            withHeaders("Bad Name", "v"), withHeaders("X-Key", "line\r\nInjected: yes"), withHeaders("X-Key", " "),
            withHeaders("Host", "example.org"), withHeaders("Content-Length", "1"), withHeaders("X-RSS-Delivery-ID", "x")
        })
            assertThrows(IllegalArgumentException.class, () -> AppConfig.parse(invalid), invalid.toString());

        ConfigStore config = new ConfigStore(directory.resolve("templates.json"));
        try (FeedPoller poller = new FeedPoller(config); HttpClient client = HttpClient.newHttpClient())
        {
            Server server = RSStoWebhookMain.createServer("127.0.0.1", 0, config, poller, "pw");
            try
            {
                server.start();
                String base = "http://127.0.0.1:" + ((ServerConnector) server.getConnectors()[0]).getLocalPort();
                String auth = login(client, base, "pw").headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];
                HttpResponse<String> preview = postPreview(client, base, auth, "{\"format\":\"xml\",\"body\":\"<t a='{{title}}'/>\"}");
                assertEquals(200, preview.statusCode(), preview.body());
                JsonNode result = JsonFiles.JSON.readTree(preview.body());
                assertTrue(result.get("sample").asBoolean(), "Without imported entries the preview uses sample values");
                assertEquals("application/xml", result.get("contentType").asText());
                assertTrue(result.get("body").asText().startsWith("<t a='Sample &quot;quoted&quot; &lt;b&gt;"), result.get("body").asText());
                HttpResponse<String> withAuth = postPreview(client, base, auth, "{\"format\":\"json\",\"body\":\"{}\","
                    + "\"headers\":[{\"name\":\"Content-Type\",\"value\":\"text/plain\"},{\"name\":\"X-Key\",\"value\":\"k\"}],"
                    + "\"username\":\"bob\",\"password\":\"s3cret\"}");
                assertEquals(200, withAuth.statusCode(), withAuth.body());
                JsonNode previewed = JsonFiles.JSON.readTree(withAuth.body());
                assertEquals("text/plain", previewed.get("contentType").asText());
                assertEquals("[{\"name\":\"Content-Type\",\"value\":\"text/plain\"},{\"name\":\"X-Key\",\"value\":\"k\"},"
                    + "{\"name\":\"Authorization\",\"value\":\"Basic (credentials for \\\"bob\\\")\"}]", previewed.get("headers").toString(),
                    "Previews list the effective headers without revealing the password");
                HttpResponse<String> rejected = postPreview(client, base, auth, "{\"format\":\"json\",\"body\":\"{\\\"t\\\": {{title}}}\"}");
                assertEquals(400, rejected.statusCode());
                assertTrue(JsonFiles.JSON.readTree(rejected.body()).get("error").asText().contains("{{title}} must be inside a quoted string"));

                ObjectNode full = templateConfig("json", "{\"t\": \"{{title}}\"}");
                ((ArrayNode) full.get("webhooks")).addObject().put("url", "https://example.org/hook").put("template", "T");
                assertEquals(200, put(client, base, auth, full.toString(), base, "application/json").statusCode());
                full.remove("templates");
                HttpResponse<String> kept = put(client, base, auth, full.toString(), base, "application/json");
                assertEquals(200, kept.statusCode(), "Omitting templates keeps the saved ones: " + kept.body());
                assertEquals(1, config.get().templates().size());
                assertEquals("T", config.get().webhooks().getFirst().template());
            }
            finally
            {
                server.stop();
            }
        }
    }

    private static ObjectNode templateConfig(String format, String body)
    {
        ObjectNode root = JsonFiles.JSON.createObjectNode();
        root.putArray("feeds");
        root.putArray("webhooks");
        root.putArray("templates").addObject().put("name", "T").put("format", format).put("body", body);
        return root;
    }

    private static ObjectNode withHeaders(String... namesAndValues)
    {
        ObjectNode root = templateConfig("json", "{}");
        ArrayNode headers = ((ObjectNode) root.get("templates").get(0)).putArray("headers");
        for (int i = 0; i < namesAndValues.length; i += 2)
            headers.addObject().put("name", namesAndValues[i]).put("value", namesAndValues[i + 1]);
        return root;
    }

    private static HttpResponse<String> postPreview(HttpClient client, String base, String auth, String body) throws Exception
    {
        return client.send(HttpRequest.newBuilder(URI.create(base + "/api/template-preview"))
            .header("Cookie", auth).header("Origin", base).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void feedNamesAndWebhookSelectionsValidateAndRoundTrip() throws Exception
    {
        AppConfig legacy = AppConfig.parse(JsonFiles.JSON.readTree("""
            {"feeds":[{"url":"https://example.org/one"}],"webhooks":[{"url":"https://example.org/hook"}]}
            """));
        assertEquals("", legacy.feeds().getFirst().name());
        assertTrue(legacy.webhooks().getFirst().receives("https://example.org/one"));
        assertTrue(legacy.webhooks().getFirst().receives("https://example.org/new"),
            "Legacy endpoints must continue receiving feeds added later");
        assertFalse(legacy.toJson().get("webhooks").get(0).has("feedUrls"));
        assertEquals(legacy, AppConfig.parse(legacy.toJson()));

        AppConfig selected = AppConfig.parse(JsonFiles.JSON.readTree("""
            {"feeds":[{"url":"https://example.org/one","name":"  News  "},
                      {"url":"https://example.org/two","name":""}],
             "webhooks":[{"url":"https://example.org/hook","feedUrls":["https://example.org/one"]},
                         {"url":"https://example.org/none","feedUrls":[]}]}
            """));
        assertEquals("News", selected.feeds().getFirst().name());
        assertTrue(selected.webhooks().get(0).receives("https://example.org/one"));
        assertFalse(selected.webhooks().get(0).receives("https://example.org/two"));
        assertFalse(selected.webhooks().get(1).receives("https://example.org/one"));
        assertEquals(selected, AppConfig.parse(selected.toJson()));

        for (String invalid : new String[] {
            "{\"feeds\":[{\"url\":\"https://example.org/one\",\"name\":null}],\"webhooks\":[]}",
            "{\"feeds\":[],\"webhooks\":[{\"url\":\"https://example.org/hook\",\"feedUrls\":null}]}",
            "{\"feeds\":[],\"webhooks\":[{\"url\":\"https://example.org/hook\",\"feedUrls\":[42]}]}",
            "{\"feeds\":[],\"webhooks\":[{\"url\":\"https://example.org/hook\",\"feedUrls\":[\"https://example.org/missing\"]}]}",
            "{\"feeds\":[{\"url\":\"https://example.org/one\"}],\"webhooks\":[{\"url\":\"https://example.org/hook\","
                + "\"feedUrls\":[\"https://example.org/one\",\"https://example.org/one\"]}]}"
        })
            assertThrows(IllegalArgumentException.class, () -> AppConfig.parse(JsonFiles.JSON.readTree(invalid)), invalid);
    }

    @Test
    void cliAliasesAndConfigurationValidation() throws Exception
    {
        var arguments = RSStoWebhookMain.parseArguments(new String[] { "-p", "9090", "-d", "custom-dir", "--password", "pw" });
        assertEquals(9090, arguments.port());
        assertEquals(Path.of("custom-dir"), arguments.configDirectory());
        assertFalse(arguments.defaultDirectory());
        assertEquals("pw", arguments.password());
        assertEquals("127.0.0.1", arguments.bindAddress());
        var longArguments = RSStoWebhookMain.parseArguments(new String[] { "--port", "9091", "--config-dir", "other-dir" });
        assertEquals(9091, longArguments.port());
        assertEquals(Path.of("other-dir"), longArguments.configDirectory());
        assertTrue(RSStoWebhookMain.parseArguments(new String[] { "--help" }).help());
        var defaults = RSStoWebhookMain.parseArguments(new String[0]);
        assertEquals(28215, defaults.port());
        assertEquals(Path.of("").toAbsolutePath().resolve(".rss-to-webhook"), defaults.configDirectory());
        assertTrue(defaults.defaultDirectory());
        Path launch = Files.createDirectories(directory.resolve("launch"));
        Path home = Files.createDirectories(directory.resolve("home"));
        assertEquals(launch.resolve(".rss-to-webhook"), RSStoWebhookMain.defaultConfigDirectory(launch, home));
        try (var probes = Files.list(launch))
        {
            assertEquals(0, probes.count(), "Writability probe must not leave files behind");
        }
        assertEquals(home.resolve(".rss-to-webhook"),
            RSStoWebhookMain.defaultConfigDirectory(directory.resolve("missing-or-unwritable"), home));
        Files.writeString(launch.resolve(".rss-to-webhook"), "not a directory");
        assertEquals(home.resolve(".rss-to-webhook"), RSStoWebhookMain.defaultConfigDirectory(launch, home));
        assertThrows(org.apache.commons.cli.ParseException.class,
            () -> RSStoWebhookMain.parseArguments(new String[] { "--config-dir", "" }));
        assertThrows(org.apache.commons.cli.ParseException.class,
            () -> RSStoWebhookMain.parseArguments(new String[] { "--config-file", "old.json" }));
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

    @Test
    void defaultDirectoryMigratesLegacyFilesWithoutOverwritingThem() throws Exception
    {
        Path launch = Files.createDirectories(directory.resolve("old-launch"));
        Path legacy = launch.resolve(".rss-to-webhook.json");
        JsonFiles.write(legacy, JsonFiles.JSON.readTree("""
            {"feeds":[{"url":"https://example.org/feed"}],"webhooks":[{"url":"https://example.org/hook"}]}
            """));
        Path oldState = launch.resolve(".rss-to-webhook.json.state.json");
        Path oldLog = launch.resolve(".rss-to-webhook.json.log.json");
        JsonFiles.write(oldState, JsonFiles.JSON.readTree("{\"feeds\":{},\"pending\":[]}"));
        JsonFiles.write(oldLog, JsonFiles.JSON.readTree("[]"));
        Path target = launch.resolve(".rss-to-webhook");
        RSStoWebhookMain.migrateDefaultConfig(target);
        Path newConfig = target.resolve("rss-to-webhook.json");
        assertEquals(Files.readString(legacy), Files.readString(newConfig));
        assertEquals(Files.readString(oldState), Files.readString(target.resolve("state.json")));
        assertEquals(Files.readString(oldLog), Files.readString(target.resolve("log.json")));
        ConfigStore migrated = new ConfigStore(newConfig);
        try (FeedPoller poller = new FeedPoller(migrated))
        {
            assertEquals(1, migrated.get().feeds().size());
            assertEquals(0, poller.status().get("pendingCount").asInt());
        }
        Files.writeString(legacy, "changed old file");
        RSStoWebhookMain.migrateDefaultConfig(target);
        assertEquals(1, new ConfigStore(newConfig).get().feeds().size(), "Existing new configuration must win");

        Path conflictLaunch = Files.createDirectories(directory.resolve("conflict-launch"));
        Files.copy(oldState, conflictLaunch.resolve(".rss-to-webhook.json.state.json"));
        Files.writeString(conflictLaunch.resolve(".rss-to-webhook.json"), "{}");
        Path conflictDirectory = Files.createDirectories(conflictLaunch.resolve(".rss-to-webhook"));
        Files.writeString(conflictDirectory.resolve("state.json"), "different state");
        assertThrows(java.io.IOException.class, () -> RSStoWebhookMain.migrateDefaultConfig(conflictDirectory));
        assertFalse(Files.exists(conflictDirectory.resolve("rss-to-webhook.json")));
        assertEquals("different state", Files.readString(conflictDirectory.resolve("state.json")));
    }
}
