package org.openstatic;

import static org.junit.jupiter.api.Assertions.*;

import java.awt.image.BufferedImage;
import java.awt.image.IndexColorModel;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.CRC32;
import java.util.zip.DeflaterOutputStream;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

class FeedPollerTest
{
    @TempDir Path directory;

    static final class TestClock extends Clock
    {
        private long millis = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli();
        void advance(int seconds) { millis += seconds * 1000L; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.ofEpochMilli(millis); }
        @Override public long millis() { return millis; }
    }

    static final class Fixtures implements AutoCloseable
    {
        final HttpServer server;
        int version = 1;
        int flakyStatus = 503;
        int feedStatus = 200;
        int feedRequests;
        String etagReceived;
        String modifiedReceived;
        String retryAfter;
        final List<JsonNode> good = new ArrayList<>();
        final List<JsonNode> flaky = new ArrayList<>();
        final List<String> ids = new ArrayList<>();
        final List<String> goodIds = new ArrayList<>();
        final List<String> testFlags = new ArrayList<>();
        final List<String> goodAuth = new ArrayList<>();

        Fixtures() throws IOException
        {
            server = HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/feed", exchange -> {
                feedRequests++;
                etagReceived = exchange.getRequestHeaders().getFirst("If-None-Match");
                modifiedReceived = exchange.getRequestHeaders().getFirst("If-Modified-Since");
                if (retryAfter != null) exchange.getResponseHeaders().set("Retry-After", retryAfter);
                if (feedStatus != 200)
                {
                    respond(exchange, feedStatus, "");
                    return;
                }
                String etag = "\"v" + version + "\"";
                exchange.getResponseHeaders().set("ETag", etag);
                exchange.getResponseHeaders().set("Last-Modified", "Thu, 01 Jan 2026 00:00:00 GMT");
                if (etag.equals(etagReceived))
                {
                    respond(exchange, 304, "");
                    return;
                }
                String entries = "";
                for (int i = version; i >= 1; i--)
                    entries += "<item><guid>story-" + i + "</guid><title>Story " + i
                        + "</title><link>https://example.org/" + i + "</link><description><![CDATA[<p>News &amp; updates</p>]]>"
                        + "</description><pubDate>Thu, 01 Jan 2026 00:00:00 GMT</pubDate></item>";
                respond(exchange, 200, "<rss version=\"2.0\"><channel><title>News</title><link>" + url("/") + "</link>"
                    + "<description>News feed</description>" + entries + "</channel></rss>");
            });
            server.createContext("/good", exchange -> {
                assertEquals("POST", exchange.getRequestMethod());
                assertTrue(exchange.getRequestHeaders().getFirst("Content-Type").startsWith("application/json"));
                good.add(JsonFiles.JSON.readTree(exchange.getRequestBody()));
                goodIds.add(exchange.getRequestHeaders().getFirst("X-RSS-Delivery-ID"));
                testFlags.add(exchange.getRequestHeaders().getFirst("X-RSS-Test"));
                goodAuth.add(exchange.getRequestHeaders().getFirst("Authorization"));
                respond(exchange, 204, "");
            });
            server.createContext("/flaky", exchange -> {
                flaky.add(JsonFiles.JSON.readTree(exchange.getRequestBody()));
                ids.add(exchange.getRequestHeaders().getFirst("X-RSS-Delivery-ID"));
                if (retryAfter != null) exchange.getResponseHeaders().set("Retry-After", retryAfter);
                respond(exchange, flakyStatus, "");
            });
            server.start();
        }

        String url(String path)
        {
            return "http://127.0.0.1:" + server.getAddress().getPort() + path;
        }

        static void respond(HttpExchange exchange, int status, String text) throws IOException
        {
            respondBytes(exchange, status, text.getBytes(StandardCharsets.UTF_8));
        }

        static void respondBytes(HttpExchange exchange, int status, byte[] bytes) throws IOException
        {
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) exchange.getResponseBody().write(bytes);
            exchange.close();
        }

        @Override public void close() { server.stop(0); }
    }

    private ConfigStore config(Fixtures fixtures, boolean includeFlaky) throws IOException
    {
        ConfigStore config = new ConfigStore(directory.resolve("config.json"));
        List<AppConfig.Webhook> webhooks = new ArrayList<>();
        webhooks.add(new AppConfig.Webhook(fixtures.url("/good"), true));
        if (includeFlaky) webhooks.add(new AppConfig.Webhook(fixtures.url("/flaky"), true));
        config.save(new AppConfig(List.of(new AppConfig.Feed(fixtures.url("/feed"), 60, true)), webhooks));
        return config;
    }

    @Test
    void importedEntriesAcrossFeedsAreNewestFirstByEntryDate() throws Exception
    {
        try (Fixtures fixtures = new Fixtures())
        {
            fixtures.server.createContext("/a", exchange -> Fixtures.respond(exchange, 200,
                "<rss version=\"2.0\"><channel><title>A</title><link>" + fixtures.url("/") + "</link><description>A</description>"
                    + "<item><guid>a-mar</guid><title>A March</title><pubDate>Sun, 01 Mar 2026 00:00:00 GMT</pubDate></item>"
                    + "<item><guid>a-dec</guid><title>A December</title><pubDate>Mon, 15 Dec 2025 00:00:00 GMT</pubDate></item>"
                    + "<item><guid>a-undated</guid><title>A undated</title></item></channel></rss>"));
            fixtures.server.createContext("/b", exchange -> Fixtures.respond(exchange, 200,
                "<feed xmlns=\"http://www.w3.org/2005/Atom\"><title>B</title><id>urn:b</id><updated>2026-04-01T00:00:00Z</updated>"
                    + "<entry><id>b-apr</id><title>B April</title><updated>2026-04-01T00:00:00Z</updated></entry>"
                    + "<entry><id>b-feb</id><title>B February</title><published>2026-02-01T00:00:00Z</published>"
                    + "<updated>2026-05-01T00:00:00Z</updated></entry></feed>"));
            ConfigStore config = new ConfigStore(directory.resolve("order.json"));
            config.save(new AppConfig(List.of(new AppConfig.Feed(fixtures.url("/a"), 60, true)), List.of()));
            TestClock clock = new TestClock();
            try (FeedPoller poller = new FeedPoller(config, clock))
            {
                poller.tick();
                clock.advance(60);
                // Feed B is imported later, but its entries must still interleave by date.
                config.save(new AppConfig(List.of(new AppConfig.Feed(fixtures.url("/a"), 60, true),
                    new AppConfig.Feed(fixtures.url("/b"), 60, true)), List.of()));
                poller.tick();
                List<String> titles = new ArrayList<>();
                poller.entries(0, 20, null).get("entries").forEach(entry -> titles.add(entry.get("payload").get("title").asText()));
                assertEquals(List.of("B April", "A March", "B February", "A undated", "A December"), titles.subList(0, 5),
                    "Published date wins over updated; undated entries use their import time");
            }
        }
    }

    @Test
    void webhookBodiesIncludeIconUrlOnlyWithPublicUrlAndIcon() throws Exception
    {
        try (Fixtures fixtures = new Fixtures())
        {
            String feed = fixtures.url("/feed");
            ConfigStore config = new ConfigStore(directory.resolve("icon-url.json"));
            config.save(new AppConfig(List.of(new AppConfig.Feed(feed, 60, true)),
                List.of(new AppConfig.Webhook(fixtures.url("/good"), true)), "https://example.org/rsstowebhook/"));
            String icon = "res/" + FeedReader.hash(feed) + ".png";
            Files.write(config.resourceDirectory().resolve(icon.substring(4)), solidPng(4, 0xff00ff00));
            TestClock clock = new TestClock();
            try (FeedPoller poller = new FeedPoller(config, clock))
            {
                poller.tick();
                clock.advance(60);
                fixtures.version = 2;
                poller.tick();
                assertEquals("https://example.org/rsstowebhook/" + icon, fixtures.good.getFirst().get("iconUrl").asText());
                String entryId = poller.entries(0, 1, feed).get("entries").get(0).get("id").asText();
                assertFalse(poller.entries(0, 1, feed).get("entries").get(0).get("payload").has("iconUrl"),
                    "Stored entries are not modified");
                poller.testSend(entryId, fixtures.url("/good"));
                assertEquals("https://example.org/rsstowebhook/" + icon, fixtures.good.getLast().get("iconUrl").asText());
                config.save(config.get().withPublicUrl(""));
                poller.testSend(entryId, fixtures.url("/good"));
                assertFalse(fixtures.good.getLast().has("iconUrl"), "No iconUrl without a public URL");
                config.save(config.get().withPublicUrl("https://example.org/rsstowebhook/"));
                Files.delete(config.resourceDirectory().resolve(icon.substring(4)));
                poller.testSend(entryId, fixtures.url("/good"));
                assertFalse(fixtures.good.getLast().has("iconUrl"), "No iconUrl before the icon is imported");
            }
        }
    }

    @Test
    void bodyTemplatesAreRenderedAndEscapedForDeliveriesAndTestSends() throws Exception
    {
        try (Fixtures fixtures = new Fixtures())
        {
            List<String> xmlBodies = new CopyOnWriteArrayList<>();
            List<String> xmlTypes = new CopyOnWriteArrayList<>();
            List<String> xmlAuth = new CopyOnWriteArrayList<>();
            List<String> xmlKeys = new CopyOnWriteArrayList<>();
            fixtures.server.createContext("/xml", exchange -> {
                xmlTypes.add(exchange.getRequestHeaders().getFirst("Content-Type"));
                xmlAuth.add(exchange.getRequestHeaders().getFirst("Authorization"));
                xmlKeys.add(exchange.getRequestHeaders().getFirst("X-Api-Key"));
                xmlBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                Fixtures.respond(exchange, 204, "");
            });
            String feed = fixtures.url("/feed");
            AppConfig.Template chat = new AppConfig.Template("Chat", AppConfig.Format.JSON,
                "{\"text\": \"caf\u00e9 {{title}}: {{summary}}\", \"missing\": \"{{content.0.value}}\"}");
            AppConfig.Template atom = new AppConfig.Template("Atom", AppConfig.Format.XML,
                "<entry title=\"{{title}}\"><summary>{{summary}}</summary><raw><![CDATA[{{summary}}]]></raw></entry>",
                List.of(new AppConfig.Header("X-Api-Key", "secret-key"), new AppConfig.Header("Content-Type", "text/xml")),
                "user", "p\u00e4ss:word");
            ConfigStore config = new ConfigStore(directory.resolve("templates.json"));
            config.save(new AppConfig(List.of(new AppConfig.Feed(feed, 60, true)),
                List.of(new AppConfig.Webhook(fixtures.url("/good"), true, null, "Chat"),
                    new AppConfig.Webhook(fixtures.url("/xml"), true, null, "Atom")),
                List.of(chat, atom), ""));
            TestClock clock = new TestClock();
            try (FeedPoller poller = new FeedPoller(config, clock))
            {
                poller.tick();
                clock.advance(60);
                fixtures.version = 2;
                poller.tick();
                // The feed's CDATA description keeps its literal "&amp;", so it is escaped again in XML text.
                String summary = "<p>News &amp; updates</p>";
                JsonNode body = fixtures.good.getFirst();
                assertEquals("caf\u00e9 Story 2: " + summary, body.get("text").asText());
                assertEquals("", body.get("missing").asText(), "Missing values render as empty strings");
                assertEquals(2, body.size(), "Only the template's fields are sent");
                assertTrue(xmlTypes.getFirst().startsWith("text/xml"), "A Content-Type header overrides the format: " + xmlTypes.getFirst());
                assertEquals("secret-key", xmlKeys.getFirst());
                assertEquals("Basic " + java.util.Base64.getEncoder().encodeToString("user:p\u00e4ss:word".getBytes(StandardCharsets.UTF_8)),
                    xmlAuth.getFirst());
                assertNull(fixtures.goodAuth.getFirst(), "Templates without credentials send no Authorization header");
                assertEquals("<entry title=\"Story 2\"><summary>&lt;p&gt;News &amp;amp; updates&lt;/p&gt;</summary>"
                    + "<raw><![CDATA[" + summary + "]]></raw></entry>", xmlBodies.getFirst());
                String entryId = poller.entries(0, 1, feed).get("entries").get(0).get("id").asText();
                poller.testSend(entryId, fixtures.url("/xml"));
                assertEquals(xmlBodies.getFirst(), xmlBodies.getLast(), "Test sends use the endpoint's template");
                assertEquals(xmlAuth.getFirst(), xmlAuth.getLast(), "Test sends use the template's credentials");
                JsonNode shown = poller.entryRequest(entryId, fixtures.url("/xml"));
                assertEquals("Atom", shown.get("template").asText());
                assertEquals(xmlBodies.getLast(), shown.get("body").asText(), "The entry view shows the body a test send posts");
                assertFalse(shown.toString().contains("p\u00e4ss"), "Rendered entry requests never reveal the password");
                JsonNode plain = poller.entryRequest(entryId, fixtures.url("/good"));
                assertEquals(fixtures.good.getFirst(), JsonFiles.JSON.readTree(plain.get("body").asText()));
                assertEquals("Story 2", poller.deliveries(0, 1, fixtures.url("/xml"), false)
                    .get("deliveries").get(0).get("title").asText(), "The log still shows the entry title");
            }
        }
    }

    @Test
    void baselineConditionalFetchAndDurableIndependentRetries() throws Exception
    {
        try (Fixtures fixtures = new Fixtures())
        {
            ConfigStore config = config(fixtures, true);
            TestClock clock = new TestClock();
            try (FeedPoller poller = new FeedPoller(config, clock))
            {
                poller.tick();
                assertTrue(fixtures.good.isEmpty(), "Baseline must not send historical entries");
                poller.tick();
                assertEquals(1, fixtures.feedRequests, "No polling before interval expires");
                clock.advance(60);
                fixtures.version = 2;
                poller.tick();
                assertEquals("\"v1\"", fixtures.etagReceived);
                assertEquals("Thu, 01 Jan 2026 00:00:00 GMT", fixtures.modifiedReceived);
                assertEquals(1, fixtures.good.size());
                JsonNode payload = fixtures.good.getFirst();
                assertEquals("story-2", payload.get("id").asText());
                assertEquals("News", payload.get("feedTitle").asText());
                assertEquals("<p>News &amp; updates</p>", payload.get("summary").asText());
                assertEquals("2026-01-01T00:00:00Z", payload.get("publishedAt").asText());
                assertTrue(payload.get("content").isArray());
                assertEquals(1, poller.status().get("pendingCount").asInt());
                clock.advance(29);
                poller.tick();
                assertEquals(1, fixtures.flaky.size(), "Retry should honor backoff");
            }
            ConfigStore reloaded = new ConfigStore(directory.resolve("config.json"));
            assertEquals(config.get(), reloaded.get());
            try (FeedPoller restarted = new FeedPoller(reloaded, clock))
            {
                fixtures.flakyStatus = 200;
                clock.advance(1);
                restarted.tick();
                assertEquals(1, fixtures.good.size(), "Successful endpoint must not receive the retry");
                assertEquals(2, fixtures.flaky.size());
                assertEquals(fixtures.ids.get(0), fixtures.ids.get(1), "Retry ID must be stable across restart");
                assertEquals(0, restarted.status().get("pendingCount").asInt());
                JsonNode log = restarted.deliveries(0, 10, null, false);
                assertEquals(3, log.get("total").asInt(), "Log must persist across restart");
                JsonNode retried = log.get("deliveries").get(0);
                assertTrue(retried.get("success").asBoolean());
                assertEquals(2, retried.get("attempt").asInt());
                assertEquals(fixtures.url("/flaky"), retried.get("webhookUrl").asText());
                assertFalse(retried.get("test").asBoolean());
                JsonNode failed = restarted.deliveries(0, 10, fixtures.url("/flaky"), true).get("deliveries");
                assertEquals(1, failed.size());
                assertEquals(503, failed.get(0).get("statusCode").asInt());
                assertTrue(failed.get(0).get("error").asText().contains("503"));
                clock.advance(30);
                restarted.tick();
                assertEquals("\"v2\"", fixtures.etagReceived);
                assertEquals(1, fixtures.good.size(), "304 and restart must not cause duplicates");
                assertFalse(restarted.status().get("feeds").get(fixtures.url("/feed")).has("error"));
            }
        }
    }

    @Test
    void disabledEndpointsPausePendingAndRemovalDiscardsThem() throws Exception
    {
        try (Fixtures fixtures = new Fixtures())
        {
            ConfigStore config = config(fixtures, true);
            TestClock clock = new TestClock();
            try (FeedPoller poller = new FeedPoller(config, clock))
            {
                poller.tick();
                fixtures.version = 2;
                clock.advance(60);
                poller.tick();
                config.save(new AppConfig(config.get().feeds(), List.of(
                    new AppConfig.Webhook(fixtures.url("/good"), true),
                    new AppConfig.Webhook(fixtures.url("/flaky"), false))));
                clock.advance(60);
                poller.tick();
                assertEquals(1, fixtures.flaky.size());
                assertEquals(1, poller.status().get("pendingCount").asInt());
                config.save(new AppConfig(config.get().feeds(), List.of(new AppConfig.Webhook(fixtures.url("/good"), true))));
                poller.tick();
                assertEquals(0, poller.status().get("pendingCount").asInt());
            }
        }
    }

    @Test
    void webhookSelectionsRouteOnlyChosenFeedsAndLegacyWebhooksReceiveNewFeeds() throws Exception
    {
        try (Fixtures fixtures = new Fixtures())
        {
            String first = fixtures.url("/feed?source=first");
            String second = fixtures.url("/feed?source=second");
            String third = fixtures.url("/feed?source=third");
            ConfigStore config = new ConfigStore(directory.resolve("routing.json"));
            config.save(new AppConfig(List.of(new AppConfig.Feed(first, "First", 60, true),
                    new AppConfig.Feed(second, "Second", 60, true)),
                List.of(new AppConfig.Webhook(fixtures.url("/good"), true, List.of(first)),
                    new AppConfig.Webhook(fixtures.url("/flaky"), true))));
            TestClock clock = new TestClock();
            fixtures.flakyStatus = 204;
            try (FeedPoller poller = new FeedPoller(config, clock))
            {
                poller.tick();
                fixtures.version = 2;
                clock.advance(60);
                poller.tick();
                assertEquals(List.of(first), fixtures.good.stream().map(item -> item.get("feedUrl").asText()).toList());
                assertEquals(List.of(first, second),
                    fixtures.flaky.stream().map(item -> item.get("feedUrl").asText()).toList());

                config.save(new AppConfig(List.of(new AppConfig.Feed(first, "Renamed", 60, true),
                        new AppConfig.Feed(second, "Second", 60, true), new AppConfig.Feed(third, "Third", 60, true)),
                    config.get().webhooks()));
                poller.tick(); // Establish the new feed's baseline without sending it.
                fixtures.version = 3;
                clock.advance(60);
                poller.tick();
                assertEquals(List.of(first, first), fixtures.good.stream().map(item -> item.get("feedUrl").asText()).toList());
                assertEquals(List.of(first, second, first, second, third),
                    fixtures.flaky.stream().map(item -> item.get("feedUrl").asText()).toList());

                config.save(new AppConfig(config.get().feeds(), List.of(
                    new AppConfig.Webhook(fixtures.url("/good"), true, List.of(second)),
                    new AppConfig.Webhook(fixtures.url("/flaky"), true, List.of()))));
                assertEquals(config.get(), new ConfigStore(directory.resolve("routing.json")).get());
                fixtures.version = 4;
                clock.advance(60);
                poller.tick();
                assertEquals(List.of(first, first, second),
                    fixtures.good.stream().map(item -> item.get("feedUrl").asText()).toList());
                assertEquals(5, fixtures.flaky.size(), "An empty selection receives no automatic deliveries");

                String firstEntry = poller.entries(0, 1, first).get("entries").get(0).get("id").asText();
                poller.testSend(firstEntry, fixtures.url("/good"));
                assertEquals(first, fixtures.good.getLast().get("feedUrl").asText(),
                    "Explicit test sends remain available for unselected feeds");
                assertEquals("true", fixtures.testFlags.getLast());
            }
        }
    }

    @Test
    void deselectingFeedPausesQueuedRetriesUntilReselected() throws Exception
    {
        try (Fixtures fixtures = new Fixtures())
        {
            String feed = fixtures.url("/feed");
            ConfigStore config = new ConfigStore(directory.resolve("paused-routing.json"));
            config.save(new AppConfig(List.of(new AppConfig.Feed(feed, "News", 60, true)),
                List.of(new AppConfig.Webhook(fixtures.url("/flaky"), true, List.of(feed)))));
            TestClock clock = new TestClock();
            try (FeedPoller poller = new FeedPoller(config, clock))
            {
                poller.tick();
                fixtures.version = 2;
                clock.advance(60);
                poller.tick();
                assertEquals(1, fixtures.flaky.size());
                assertEquals(1, poller.status().get("pendingCount").asInt());

                config.save(new AppConfig(config.get().feeds(),
                    List.of(new AppConfig.Webhook(fixtures.url("/flaky"), true, List.of()))));
                clock.advance(30);
                poller.tick();
                assertEquals(1, fixtures.flaky.size(), "A deselected feed must not be retried");
                assertEquals(1, poller.status().get("pendingCount").asInt(), "The queued delivery remains paused");

                fixtures.flakyStatus = 204;
                config.save(new AppConfig(config.get().feeds(),
                    List.of(new AppConfig.Webhook(fixtures.url("/flaky"), true, List.of(feed)))));
                poller.tick();
                assertEquals(2, fixtures.flaky.size());
                assertEquals(fixtures.ids.get(0), fixtures.ids.get(1));
                assertEquals(0, poller.status().get("pendingCount").asInt());
            }
        }
    }

    @Test
    void failedFeedDoesNotInitializeAndRetryAfterDelaysScans() throws Exception
    {
        try (Fixtures fixtures = new Fixtures())
        {
            ConfigStore config = config(fixtures, false);
            TestClock clock = new TestClock();
            fixtures.feedStatus = 503;
            fixtures.retryAfter = "180";
            try (FeedPoller poller = new FeedPoller(config, clock))
            {
                poller.tick();
                JsonNode feed = poller.status().get("feeds").get(fixtures.url("/feed"));
                assertFalse(feed.get("initialized").asBoolean());
                assertTrue(feed.get("error").asText().contains("503"));
                clock.advance(60);
                poller.tick();
                assertEquals(1, fixtures.feedRequests);
                clock.advance(120);
                fixtures.feedStatus = 200;
                poller.tick();
                assertTrue(fixtures.good.isEmpty());
                fixtures.version = 2;
                clock.advance(60);
                poller.tick();
                assertEquals(1, fixtures.good.size());
            }
        }
    }

    @Test
    void webhookRetryAfterOverridesShorterBackoff() throws Exception
    {
        try (Fixtures fixtures = new Fixtures())
        {
            ConfigStore config = config(fixtures, true);
            TestClock clock = new TestClock();
            try (FeedPoller poller = new FeedPoller(config, clock))
            {
                poller.tick();
                fixtures.version = 2;
                fixtures.retryAfter = "180";
                clock.advance(60);
                poller.tick();
                clock.advance(30);
                poller.tick();
                assertEquals(1, fixtures.flaky.size());
                clock.advance(150);
                fixtures.flakyStatus = 204;
                poller.tick();
                assertEquals(2, fixtures.flaky.size());
                assertEquals(0, poller.status().get("pendingCount").asInt());
            }
        }
    }

    @Test
    void atomAndXmlSafety() throws Exception
    {
        String atom = """
            <feed xmlns="http://www.w3.org/2005/Atom"><title>Atom news</title><id>urn:feed</id>
            <updated>2026-01-01T00:00:00Z</updated><entry><id>urn:entry:1</id><title>New story</title>
            <link href="https://example.org/story"/><updated>2026-01-02T00:00:00Z</updated>
            <author><name>Alice</name></author><summary type="text">Summary &amp; more</summary>
            <content type="html">&lt;p&gt;Full story&lt;/p&gt;</content><category term="tech"/>
            </entry></feed>
            """;
        List<FeedReader.Entry> entries = FeedReader.parse("https://example.org/atom", atom.getBytes(StandardCharsets.UTF_8));
        JsonNode payload = entries.getFirst().payload();
        assertEquals("urn:entry:1", payload.get("id").asText());
        assertEquals("https://example.org/story", payload.get("link").asText());
        assertEquals("Alice", payload.get("author").asText());
        assertEquals("Summary & more", payload.get("summary").asText());
        assertEquals("<p>Full story</p>", payload.get("content").get(0).get("value").asText());
        assertEquals("tech", payload.get("categories").get(0).asText());
        assertEquals("2026-01-02T00:00:00Z", payload.get("updatedAt").asText());
        assertThrows(Exception.class, () -> FeedReader.parse("https://example.org",
            "<!DOCTYPE rss [<!ENTITY bad SYSTEM 'file:///does-not-exist'>]><rss>&bad;</rss>".getBytes(StandardCharsets.UTF_8)));
        assertThrows(Exception.class, () -> FeedReader.parse("https://example.org", "<html/>".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void feedTitleLookupUsesTheFeedResponseSizeLimit() throws Exception
    {
        try (Fixtures fixtures = new Fixtures())
        {
            String start = "<rss version=\"2.0\"><channel><title>At the limit</title>"
                + "<link>https://example.org/</link><description>News</description>";
            String end = "</channel></rss>";
            String atLimit = start + " ".repeat(5 * 1024 * 1024 - start.length() - end.length()) + end;
            fixtures.server.createContext("/at-limit", exchange -> Fixtures.respond(exchange, 200, atLimit));
            fixtures.server.createContext("/over-limit", exchange -> Fixtures.respond(exchange, 200, atLimit + " "));
            ConfigStore config = new ConfigStore(directory.resolve("title-limit.json"));
            try (FeedPoller poller = new FeedPoller(config))
            {
                assertEquals("At the limit", poller.feedTitle(fixtures.url("/at-limit")));
                assertThrows(Exception.class, () -> poller.feedTitle(fixtures.url("/over-limit")));
            }
        }
    }

    @Test
    void feedIconsPreferNearbyAndFallBackToRootWithBestAvailableSize() throws Exception
    {
        try (Fixtures fixtures = new Fixtures())
        {
            byte[] nearby = ico(0xffff0000, 0xff00ff00);
            byte[] root = ico(0xff0000ff, 0xff0000ff);
            byte[] damaged = nearby.clone();
            byte[] oversized = java.util.Arrays.copyOf(nearby, 2 * 1024 * 1024 + 1);
            int damagedOffset = ByteBuffer.wrap(damaged).order(ByteOrder.LITTLE_ENDIAN).getInt(34);
            int pngLength = ByteBuffer.wrap(damaged).order(ByteOrder.LITTLE_ENDIAN).getInt(30);
            byte[] directPng = java.util.Arrays.copyOfRange(nearby, damagedOffset, damagedOffset + pngLength);
            damaged[damagedOffset] ^= 0x7f;
            byte[] oversizedFrame = nearby.clone();
            ByteBuffer pngHeader = ByteBuffer.wrap(oversizedFrame).order(ByteOrder.BIG_ENDIAN);
            pngHeader.putInt(damagedOffset + 16, 5000).putInt(damagedOffset + 20, 5000);
            java.util.zip.CRC32 crc = new java.util.zip.CRC32();
            crc.update(oversizedFrame, damagedOffset + 12, 17);
            pngHeader.putInt(damagedOffset + 29, (int) crc.getValue());
            List<String> requests = new CopyOnWriteArrayList<>();
            fixtures.server.createContext("/near/favicon.ico", exchange -> {
                requests.add(exchange.getRequestURI().getPath());
                Fixtures.respondBytes(exchange, 200, nearby);
            });
            fixtures.server.createContext("/missing/favicon.ico", exchange -> {
                requests.add(exchange.getRequestURI().getPath());
                Fixtures.respond(exchange, 404, "");
            });
            fixtures.server.createContext("/invalid/favicon.ico", exchange -> {
                requests.add(exchange.getRequestURI().getPath());
                Fixtures.respond(exchange, 200, "not an icon");
            });
            fixtures.server.createContext("/damaged/favicon.ico", exchange -> {
                requests.add(exchange.getRequestURI().getPath());
                Fixtures.respondBytes(exchange, 200, damaged);
            });
            fixtures.server.createContext("/large/favicon.ico", exchange -> {
                requests.add(exchange.getRequestURI().getPath());
                try
                {
                    Fixtures.respondBytes(exchange, 200, oversized);
                }
                catch (IOException e)
                {
                    exchange.close();
                }
            });
            fixtures.server.createContext("/large-frame/favicon.ico", exchange -> {
                requests.add(exchange.getRequestURI().getPath());
                Fixtures.respondBytes(exchange, 200, oversizedFrame);
            });
            fixtures.server.createContext("/png/favicon.ico", exchange -> {
                requests.add(exchange.getRequestURI().getPath());
                Fixtures.respondBytes(exchange, 200, directPng);
            });
            fixtures.server.createContext("/favicon.ico", exchange -> {
                requests.add(exchange.getRequestURI().getPath());
                Fixtures.respondBytes(exchange, 200, root);
            });
            String near = fixtures.url("/near/feed.xml?format=rss");
            String missing = fixtures.url("/missing/feed.xml");
            String invalid = fixtures.url("/invalid/feed.xml");
            String damagedFeed = fixtures.url("/damaged/feed.xml");
            String largeFeed = fixtures.url("/large/feed.xml");
            String largeFrameFeed = fixtures.url("/large-frame/feed.xml");
            String pngFeed = fixtures.url("/png/feed.xml");
            String rootFeed = fixtures.url("/root-feed");
            List<AppConfig.Feed> feeds = List.of(new AppConfig.Feed(near, "Near", 60, false),
                new AppConfig.Feed(missing, "Missing", 60, false),
                new AppConfig.Feed(invalid, "Invalid", 60, false),
                new AppConfig.Feed(damagedFeed, "Damaged", 60, false),
                new AppConfig.Feed(largeFeed, "Large", 60, false),
                new AppConfig.Feed(largeFrameFeed, "Large frame", 60, false),
                new AppConfig.Feed(pngFeed, "PNG", 60, false),
                new AppConfig.Feed(rootFeed, "Root", 60, false));
            ConfigStore config = new ConfigStore(directory.resolve("icons.json"));
            config.save(new AppConfig(feeds, List.of()));
            try (FeedPoller poller = new FeedPoller(config))
            {
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
                do
                {
                    poller.tick();
                    if (poller.status().get("feedIcons").size() == feeds.size())
                        break;
                    Thread.sleep(25);
                }
                while (System.nanoTime() < deadline);
                JsonNode icons = poller.status().get("feedIcons");
                assertEquals(feeds.size(), icons.size(), requests.toString());
                for (String url : List.of(near, missing, invalid, damagedFeed, largeFeed, largeFrameFeed, pngFeed, rootFeed))
                {
                    String relative = icons.get(url).asText();
                    assertEquals("res/" + FeedReader.hash(url) + ".png", relative);
                    BufferedImage image = ImageIO.read(config.resourceDirectory().resolve(relative.substring(4)).toFile());
                    assertEquals(128, image.getWidth());
                    assertEquals(128, image.getHeight());
                    assertEquals(url.equals(near) || url.equals(pngFeed) ? 0xff00ff00
                        : url.equals(damagedFeed) || url.equals(largeFrameFeed) ? 0xffff0000 : 0xff0000ff,
                        image.getRGB(64, 64));
                }
                assertEquals(1, requests.stream().filter("/near/favicon.ico"::equals).count());
                assertEquals(1, requests.stream().filter("/missing/favicon.ico"::equals).count());
                assertEquals(1, requests.stream().filter("/invalid/favicon.ico"::equals).count());
                assertEquals(1, requests.stream().filter("/damaged/favicon.ico"::equals).count());
                assertEquals(1, requests.stream().filter("/large/favicon.ico"::equals).count());
                assertEquals(1, requests.stream().filter("/large-frame/favicon.ico"::equals).count());
                assertEquals(1, requests.stream().filter("/png/favicon.ico"::equals).count());
                assertEquals(4, requests.stream().filter("/favicon.ico"::equals).count(),
                    "Root-level feeds should request the root favicon only once");
            }
        }
    }

    @Test
    void bitmapAndTransparentPngIconsAreConvertedSafely() throws Exception
    {
        byte[] bitmap;
        try (var resource = FeedPollerTest.class.getResourceAsStream("/rss-to-webhook.ico"))
        {
            assertNotNull(resource);
            bitmap = resource.readAllBytes();
        }
        ByteBuffer data = ByteBuffer.wrap(bitmap).order(ByteOrder.LITTLE_ENDIAN);
        int entry = -1;
        for (int i = 0; i < Short.toUnsignedInt(data.getShort(4)); i++)
        {
            if (Byte.toUnsignedInt(data.get(6 + i * 16)) == 128)
                entry = 6 + i * 16;
        }
        assertTrue(entry >= 0);
        data.putInt(data.getInt(entry + 12) + 32, Integer.MAX_VALUE);

        BufferedImage transparent = new BufferedImage(16, 8, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 8; y++)
            for (int x = 0; x < 8; x++)
                transparent.setRGB(x, y, 0xffff0000);
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(transparent, "png", png));
        byte[] image = pngWithCompressedProfile(png.toByteArray());
        ByteBuffer wrapped = ByteBuffer.allocate(22 + image.length).order(ByteOrder.LITTLE_ENDIAN);
        wrapped.putShort((short) 0).putShort((short) 1).putShort((short) 1);
        wrapped.put((byte) 16).put((byte) 8).put((byte) 0).put((byte) 0);
        wrapped.putShort((short) 1).putShort((short) 32).putInt(image.length).putInt(22).put(image);

        try (Fixtures fixtures = new Fixtures())
        {
            List<String> requests = new CopyOnWriteArrayList<>();
            fixtures.server.createContext("/bitmap/favicon.ico", exchange -> {
                requests.add(exchange.getRequestURI().getPath());
                Fixtures.respondBytes(exchange, 200, bitmap);
            });
            fixtures.server.createContext("/alpha/favicon.ico", exchange -> {
                requests.add(exchange.getRequestURI().getPath());
                Fixtures.respondBytes(exchange, 200, image);
            });
            fixtures.server.createContext("/wrapped/favicon.ico", exchange -> {
                requests.add(exchange.getRequestURI().getPath());
                Fixtures.respondBytes(exchange, 200, wrapped.array());
            });
            fixtures.server.createContext("/favicon.ico", exchange -> {
                requests.add(exchange.getRequestURI().getPath());
                Fixtures.respondBytes(exchange, 404, new byte[0]);
            });
            String bitmapFeed = fixtures.url("/bitmap/feed.xml");
            String alphaFeed = fixtures.url("/alpha/feed.xml");
            String wrappedFeed = fixtures.url("/wrapped/feed.xml");
            ConfigStore config = new ConfigStore(directory.resolve("transparent.json"));
            config.save(new AppConfig(List.of(
                new AppConfig.Feed(bitmapFeed, "Bitmap", 60, false),
                new AppConfig.Feed(alphaFeed, "Transparent", 60, false),
                new AppConfig.Feed(wrappedFeed, "Wrapped", 60, false)), List.of()));
            try (FeedPoller poller = new FeedPoller(config, new TestClock()))
            {
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(12);
                do
                {
                    poller.tick();
                    if (poller.status().get("feedIcons").size() == 3)
                        break;
                    Thread.sleep(25);
                }
                while (System.nanoTime() < deadline);
                JsonNode icons = poller.status().get("feedIcons");
                assertEquals(3, icons.size(), requests.toString());
                for (String url : List.of(alphaFeed, wrappedFeed))
                {
                    BufferedImage icon = ImageIO.read(config.resourceDirectory()
                        .resolve(icons.get(url).asText().substring(4)).toFile());
                    assertEquals(128, icon.getWidth());
                    assertEquals(128, icon.getHeight());
                    assertEquals(0, icon.getRGB(32, 16));
                    assertEquals(0xffff0000, icon.getRGB(32, 64));
                    assertEquals(0, icon.getRGB(96, 64));
                    int edge = icon.getRGB(63, 64);
                    assertTrue((edge >>> 24) > 0 && (edge >>> 24) < 255);
                    assertEquals(0x00ff0000, edge & 0x00ffffff);
                }
                assertFalse(requests.contains("/favicon.ico"), "A valid smaller frame should avoid root fallback");
            }
        }
    }

    @Test
    void bitmapIconsUseThe128PixelV4AndV5FramesIncludingAlpha() throws Exception
    {
        byte[] pngIcon = ico(0xffff0000, 0xffff0000);
        ByteBuffer pngDirectory = ByteBuffer.wrap(pngIcon).order(ByteOrder.LITTLE_ENDIAN);
        int smallOffset = pngDirectory.getInt(18);
        int smallLength = pngDirectory.getInt(14);
        byte[] small = java.util.Arrays.copyOfRange(pngIcon, smallOffset, smallOffset + smallLength);
        for (int headerSize : new int[] { 108, 124 })
        {
            ByteBuffer bitmap = ByteBuffer.allocate(headerSize + 128 * 128 * 4 + 128 * 16).order(ByteOrder.LITTLE_ENDIAN);
            bitmap.putInt(headerSize).putInt(128).putInt(256).putShort((short) 1).putShort((short) 32)
                .putInt(3).putInt(128 * 128 * 4);
            bitmap.putInt(40, 0x00ff0000).putInt(44, 0x0000ff00).putInt(48, 0x000000ff).putInt(52, 0xff000000);
            for (int i = 0; i < 128 * 128; i++)
                bitmap.putInt(headerSize + i * 4, 0xff00ff00);
            bitmap.putInt(headerSize + 127 * 128 * 4, 0x80ff0000);
            bitmap.putInt(headerSize + (127 * 128 + 1) * 4, 0);

            IconRaster image = IconRaster.decode(iconFrames(new byte[][] { small, bitmap.array() },
                new int[] { 16, 128 }, new int[] { 16, 128 }));
            assertEquals(128, image.width());
            assertEquals(128, image.height());
            assertEquals(0xff00ff00, image.pixels()[64 * 128 + 64]);
            assertEquals(0x80ff0000, image.pixels()[0]);
            assertEquals(0, image.pixels()[1]);
        }
    }

    @Test
    void indexedBitmapMasksAndPngTransparencyArePreserved() throws Exception
    {
        ByteBuffer bitmap = ByteBuffer.allocate(40 + 8 + 8 + 8).order(ByteOrder.LITTLE_ENDIAN);
        bitmap.putInt(40).putInt(2).putInt(4).putShort((short) 1).putShort((short) 8)
            .putInt(0).putInt(8).putInt(0).putInt(0).putInt(2).putInt(0);
        bitmap.putInt(0x000000ff).putInt(0x00ff0000);
        bitmap.put(new byte[] { 0, 1, 0, 0, 1, 0, 0, 0 });
        bitmap.put(new byte[] { 0x40, 0, 0, 0, (byte) 0x80, 0, 0, 0 });
        IconRaster dib = IconRaster.decode(iconFrames(new byte[][] { bitmap.array() }, new int[] { 2 }, new int[] { 2 }));
        assertEquals(0x00ff0000, dib.pixels()[0]);
        assertEquals(0xff0000ff, dib.pixels()[1]);
        assertEquals(0xff0000ff, dib.pixels()[2]);
        assertEquals(0x00ff0000, dib.pixels()[3]);

        IndexColorModel palette = new IndexColorModel(1, 2, new byte[] { (byte) 255, 0 },
            new byte[] { 0, 0 }, new byte[] { 0, (byte) 255 }, new byte[] { (byte) 255, 0 });
        BufferedImage indexed = new BufferedImage(2, 1, BufferedImage.TYPE_BYTE_INDEXED, palette);
        indexed.getRaster().setSample(0, 0, 0, 0);
        indexed.getRaster().setSample(1, 0, 0, 1);
        ByteArrayOutputStream indexedBytes = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(indexed, "png", indexedBytes));
        IconRaster indexedPng = IconRaster.decode(indexedBytes.toByteArray());
        assertEquals(0xffff0000, indexedPng.pixels()[0]);
        assertEquals(0, indexedPng.pixels()[1] >>> 24);

        var grayInfo = new ar.com.hjg.pngj.ImageInfo(2, 1, 16, false, true, false);
        ByteArrayOutputStream grayBytes = new ByteArrayOutputStream();
        var writer = new ar.com.hjg.pngj.PngWriter(grayBytes, grayInfo);
        var transparency = new ar.com.hjg.pngj.chunks.PngChunkTRNS(grayInfo);
        transparency.setGray(0x1234);
        writer.queueChunk(transparency);
        writer.writeRowInt(new int[] { 0x1234, 0xffff });
        writer.end();
        IconRaster grayPng = IconRaster.decode(grayBytes.toByteArray());
        assertEquals(0, grayPng.pixels()[0] >>> 24);
        assertEquals(0xffffffff, grayPng.pixels()[1]);

        var rgbInfo = new ar.com.hjg.pngj.ImageInfo(2, 1, 8, false);
        ByteArrayOutputStream rgbBytes = new ByteArrayOutputStream();
        var rgbWriter = new ar.com.hjg.pngj.PngWriter(rgbBytes, rgbInfo);
        rgbWriter.writeRowInt(new int[] { 1, 2, 3, 200, 100, 50 });
        rgbWriter.end();
        IconRaster rgbPng = IconRaster.decode(pngWithChunk(rgbBytes.toByteArray(), "tRNS",
            new byte[] { 0, 1, 0, 2, 0, 3 }));
        assertEquals(0, rgbPng.pixels()[0] >>> 24);
        assertEquals(0xffc86432, rgbPng.pixels()[1]);
    }

    @Test
    void interlacedPngIconsPreservePixels() throws Exception
    {
        BufferedImage source = new BufferedImage(9, 9, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 9; y++)
            for (int x = 0; x < 9; x++)
                source.setRGB(x, y, 0xff000000 | x * 25 << 16 | y * 25 << 8 | (x + y) * 10);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        var writer = ImageIO.getImageWritersByFormatName("png").next();
        try (var output = ImageIO.createImageOutputStream(bytes))
        {
            writer.setOutput(output);
            var options = writer.getDefaultWriteParam();
            options.setProgressiveMode(javax.imageio.ImageWriteParam.MODE_DEFAULT);
            writer.write(null, new javax.imageio.IIOImage(source, null, null), options);
        }
        finally
        {
            writer.dispose();
        }
        assertEquals(1, bytes.toByteArray()[28], "The fixture must use PNG interlacing");
        IconRaster image = IconRaster.decode(bytes.toByteArray());
        assertArrayEquals(source.getRGB(0, 0, 9, 9, null, 0, 9), image.pixels());
    }

    @Test
    void htmlAndManifestIconsAreDiscoveredAndRanked() throws Exception
    {
        byte[] touch = solidPng(180, 0xffff0000);
        byte[] manifestIcon = solidPng(192, 0xff00ff00);
        try (Fixtures fixtures = new Fixtures())
        {
            List<String> requests = new CopyOnWriteArrayList<>();
            fixtures.server.createContext("/", exchange -> {
                String path = exchange.getRequestURI().getPath();
                requests.add(exchange.getRequestURI().toString());
                switch (path)
                {
                    case "/site-feed" -> Fixtures.respond(exchange, 200, "<rss version=\"2.0\"><channel><title>Blog</title><link>"
                        + fixtures.url("/blog") + "</link><description>Blog</description></channel></rss>");
                    case "/blog" -> {
                        exchange.getResponseHeaders().set("Location", "/blog/home/");
                        Fixtures.respond(exchange, 302, "");
                    }
                    case "/blog/home/" -> {
                        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
                        Fixtures.respond(exchange, 200, """
                            <!doctype html><HTML><head>
                            <!-- <link rel="icon" sizes="128x128" href="/commented.png"> -->
                            <script>var x = '<link rel="icon" sizes="128x128" href="/script.png">';</script>
                            <base href="assets/">
                            <link rel="icon" type="image/svg+xml" href="icon.svg">
                            <link rel="mask-icon" href="mask.png">
                            <link rel="icon" sizes="16x16" href="small.png">
                            <LINK REL=apple-touch-icon HREF="touch.png?v=1&amp;x=2">
                            <link rel="manifest" href="/blog/site.webmanifest">
                            </head><body><link rel="icon" sizes="128x128" href="/body.png"></body></HTML>
                            """);
                    }
                    case "/blog/site.webmanifest" -> Fixtures.respond(exchange, 200, """
                        {"icons":[{"src":"m-mask.png","sizes":"144x144","type":"image/png","purpose":"maskable"},
                                  {"src":"m-192.png","sizes":"192x192","type":"image/png"},
                                  {"src":"m-mono.png","sizes":"128x128","purpose":"monochrome"}]}
                        """);
                    case "/blog/home/assets/touch.png" -> Fixtures.respondBytes(exchange, 404, new byte[0]);
                    case "/blog/m-192.png" -> Fixtures.respondBytes(exchange, 200, manifestIcon);
                    default -> Fixtures.respondBytes(exchange, path.endsWith(".png") ? 200 : 404, touch);
                }
            });
            String feed = fixtures.url("/site-feed");
            ConfigStore config = new ConfigStore(directory.resolve("discovery.json"));
            config.save(new AppConfig(List.of(new AppConfig.Feed(feed, "Blog", 60, true)), List.of()));
            try (FeedPoller poller = new FeedPoller(config, new TestClock()))
            {
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
                do
                {
                    poller.tick();
                    if (poller.status().get("feedIcons").size() == 1)
                        break;
                    Thread.sleep(25);
                }
                while (System.nanoTime() < deadline);
                JsonNode icons = poller.status().get("feedIcons");
                assertEquals(1, icons.size(), requests.toString());
                BufferedImage icon = ImageIO.read(config.resourceDirectory().resolve(icons.get(feed).asText().substring(4)).toFile());
                assertEquals(0xff00ff00, icon.getRGB(64, 64), "The 192px manifest icon follows the missing 180px touch icon");
            }
            assertTrue(requests.contains("/blog/home/assets/touch.png?v=1&x=2"), requests.toString());
            for (String unused : List.of("/commented.png", "/script.png", "/body.png", "/blog/home/assets/icon.svg",
                "/blog/home/assets/mask.png", "/blog/home/assets/small.png", "/blog/m-mask.png", "/blog/m-mono.png", "/favicon.ico"))
                assertFalse(requests.stream().anyMatch(request -> request.startsWith(unused)), unused + " " + requests);
        }
    }

    @Test
    void htmlParsingHandlesDataUrisEntitiesAndTileImages() throws Exception
    {
        byte[] png = solidPng(4, 0xff0000ff);
        URI page = URI.create("https://example.org/news/index.html");
        IconDiscovery.Page parsed = IconDiscovery.fromHtml(page, "<head><meta name=msapplication-TileImage content=/tile.png>"
            + "<link rel='shortcut icon' href='data:image/png;base64," + java.util.Base64.getEncoder().encodeToString(png) + "'>"
            + "<link rel=icon href=\"data:image/svg+xml;base64,PHN2Zy8+\">"
            + "<link rel=\"icon\" sizes=\"32x32 64x64\" href=\"../img/fav&#x69;con.png\">"
            + "<link rel=\"icon\" type=\"image/webp\" href=\"/icon.webp-endpoint\">"
            + "<link rel=\"icon\" href=\"ftp://example.org/icon.png\"></head>");
        List<IconDiscovery.Candidate> icons = parsed.icons();
        assertEquals(4, icons.size(), icons.toString());
        assertEquals(URI.create("https://example.org/tile.png"), icons.get(0).uri());
        assertEquals(144, icons.get(0).size());
        assertArrayEquals(png, icons.get(1).data());
        assertEquals("<svg/>", new String(icons.get(2).data(), StandardCharsets.UTF_8));
        assertTrue(icons.get(2).vector());
        assertEquals(URI.create("https://example.org/img/favicon.png"), icons.get(3).uri());
        assertEquals(64, icons.get(3).size());
        assertNull(parsed.manifest());
        assertEquals(List.of(icons.get(0), icons.get(2), icons.get(1), icons.get(3)), IconDiscovery.rank(icons));
        IconDiscovery.Page encoded = IconDiscovery.fromHtml(page,
            "<link rel=icon href=\"data:image/svg+xml,%3Csvg%20xmlns='http://www.w3.org/2000/svg'/%3E\">");
        assertEquals("<svg xmlns='http://www.w3.org/2000/svg'/>", new String(encoded.icons().get(0).data(), StandardCharsets.UTF_8));
    }

    static final String MESHTASTIC_LOGO = """
        <?xml version="1.0" encoding="UTF-8" standalone="no"?>
        <!DOCTYPE svg PUBLIC "-//W3C//DTD SVG 1.1//EN" "http://www.w3.org/Graphics/SVG/1.1/DTD/svg11.dtd">
        <svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" version="1.1"
          width="512" height="512" viewBox="0 0 512 512" xml:space="preserve">
          <defs><clipPath id="roundedCorners"><rect x="0" y="0" width="512" height="512" rx="64" ry="64"/></clipPath></defs>
          <g clip-path="url(#roundedCorners)">
            <g transform="matrix(1 0 0 1 256 256)">
              <path style="fill: rgb(103, 234, 148); fill-rule: nonzero; opacity: 1" transform=" translate(-256, -256)"
                d="M 0 0 L 512 0 L 512 512 L 0 512 z"/>
            </g>
            <g transform="matrix(1.79 0 0 1.79 313.74 258.36)">
              <path style="stroke: none; fill: rgb(44, 45, 60); fill-rule: evenodd; opacity: 1" transform=" translate(-250.97, -362.41)"
                d="M 250.908 330.267 L 193.126 415.005 L 180.938 406.694 L 244.802 313.037 C 246.174 311.024 248.453 309.819 250.889 309.816 C 253.326 309.814 255.606 311.015 256.982 313.026 L 320.994 406.536 L 308.821 414.869 L 250.908 330.267 Z"/>
            </g>
            <g transform="matrix(1.81 0 0 1.81 145 256.15)">
              <path style="stroke: none; fill: rgb(44, 45, 60); fill-rule: evenodd; opacity: 1" transform=" translate(-115.14, -528.06)"
                d="M 87.642 581.398 L 154.757 482.977 L 142.638 474.713 L 75.523 573.134 L 87.642 581.398 Z"/>
            </g>
          </g>
        </svg>
        """;

    @Test
    void svgIconsRenderWithoutAwt() throws Exception
    {
        IconRaster logo = IconRaster.decode(MESHTASTIC_LOGO.getBytes(StandardCharsets.UTF_8));
        assertEquals(128, logo.width());
        assertEquals(128, logo.height());
        assertEquals(0, logo.pixels()[0], "Rounded-corner clip path");
        assertEquals(0xff67ea94, logo.pixels()[10 * 128 + 64]);
        assertEquals(0xff2c2d3c, logo.pixels()[42 * 128 + 78], "Right chevron");
        assertEquals(0xff2c2d3c, logo.pixels()[64 * 128 + 36], "Left stroke");

        IconRaster features = IconRaster.decode("""
            <svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" viewBox="0 0 100 100">
             <style>/* icon */ .blue{fill:#0000ff} #big .x { fill: red } @media (min-width: 1px) { .blue { fill: green } }</style>
             <defs>
              <linearGradient id="g" x1="0" x2="1"><stop offset="0" stop-color="black"/><stop offset="100%" style="stop-color:white"/></linearGradient>
              <rect id="r" width="10" height="10"/>
             </defs>
             <rect x="0" y="0" width="100" height="20" fill="url(#g)"/>
             <circle class="blue x" cx="25" cy="50" r="15"/>
             <path d="M60 35h30v30h-30z M70 45h10v10h-10z" fill="lime" fill-rule="evenodd"/>
             <line x1="0" y1="90" x2="100" y2="90" stroke="red" stroke-width="4"/>
             <use xlink:href="#r" x="5" y="75" fill="orange"/>
             <g transform="rotate(45 50 50)" opacity="0.5"><rect x="45" y="45" width="10" height="10" fill="black"/></g>
            </svg>
            """.getBytes(StandardCharsets.UTF_8));
        int[] pixels = features.pixels();
        assertTrue((pixels[12 * 128 + 2] & 0xff) < 16, "Gradient starts dark");
        assertTrue((pixels[12 * 128 + 125] & 0xff) > 240, "Gradient ends light");
        assertEquals(0xff0000ff, pixels[64 * 128 + 32], "Class selector; combinator and @media rules are ignored");
        assertEquals(0xff00ff00, pixels[48 * 128 + 80]);
        assertEquals(0, pixels[64 * 128 + 96], "Even-odd hole");
        assertEquals(0xffff0000, pixels[115 * 128 + 64], "Stroke");
        assertEquals(0xffffa500, pixels[102 * 128 + 12], "use inherits fill");
        assertEquals(0x80000000, pixels[64 * 128 + 64], "Rotated group with opacity");

        java.io.ByteArrayOutputStream compressed = new java.io.ByteArrayOutputStream();
        try (var gzip = new java.util.zip.GZIPOutputStream(compressed))
        {
            gzip.write("<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 2 1'><rect width='2' height='1' fill='#123456'/></svg>"
                .getBytes(StandardCharsets.UTF_8));
        }
        IconRaster wide = IconRaster.decode(compressed.toByteArray());
        assertEquals(128, wide.width());
        assertEquals(64, wide.height());
        assertEquals(0xff123456, wide.pixels()[32 * 128 + 64]);

        assertThrows(IOException.class, () -> IconRaster.decode(
            "<!DOCTYPE svg [<!ENTITY a \"aaaa\">]><svg xmlns='http://www.w3.org/2000/svg'>&a;</svg>".getBytes(StandardCharsets.UTF_8)));
        assertThrows(IOException.class, () -> IconRaster.decode("<html><svg></svg></html>".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void svgOnlySitesUseTheirSvgIcon() throws Exception
    {
        try (Fixtures fixtures = new Fixtures())
        {
            List<String> requests = new CopyOnWriteArrayList<>();
            fixtures.server.createContext("/", exchange -> {
                String path = exchange.getRequestURI().getPath();
                requests.add(path);
                switch (path)
                {
                    case "/blog/rss.xml" -> Fixtures.respond(exchange, 200, "<rss version=\"2.0\"><channel><title>Blog</title><link>"
                        + fixtures.url("/blog/") + "</link><description>Blog</description></channel></rss>");
                    case "/blog/", "/" -> Fixtures.respond(exchange, 200,
                        "<html><head><link data-rh=true rel=icon href=/img/logo.svg /></head><body></body></html>");
                    case "/img/logo.svg" -> {
                        exchange.getResponseHeaders().set("Content-Type", "image/svg+xml");
                        Fixtures.respond(exchange, 200, MESHTASTIC_LOGO);
                    }
                    default -> Fixtures.respond(exchange, 404, "");
                }
            });
            String feed = fixtures.url("/blog/rss.xml");
            ConfigStore config = new ConfigStore(directory.resolve("svg-only.json"));
            config.save(new AppConfig(List.of(new AppConfig.Feed(feed, "Blog", 60, true)), List.of()));
            try (FeedPoller poller = new FeedPoller(config, new TestClock()))
            {
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
                do
                {
                    poller.tick();
                    if (poller.status().get("feedIcons").size() == 1)
                        break;
                    Thread.sleep(25);
                }
                while (System.nanoTime() < deadline);
                JsonNode icons = poller.status().get("feedIcons");
                assertEquals(1, icons.size(), requests.toString());
                BufferedImage icon = ImageIO.read(config.resourceDirectory().resolve(icons.get(feed).asText().substring(4)).toFile());
                assertEquals(0xff67ea94, icon.getRGB(64, 10));
                assertEquals(0, icon.getRGB(0, 0) >>> 24);
            }
            assertFalse(requests.contains("/favicon.ico"), requests.toString());
        }
    }

    private static byte[] solidPng(int size, int color) throws IOException
    {
        BufferedImage image = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < size; y++)
            for (int x = 0; x < size; x++)
                image.setRGB(x, y, color);
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(image, "png", png));
        return png.toByteArray();
    }

    @Test
    void slowIconLookupDoesNotBlockFeedPolling() throws Exception
    {
        var iconStarted = new java.util.concurrent.CountDownLatch(1);
        var releaseIcon = new java.util.concurrent.CountDownLatch(1);
        var serverThreads = java.util.concurrent.Executors.newFixedThreadPool(2);
        var tickThread = java.util.concurrent.Executors.newSingleThreadExecutor();
        HttpServer server = HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(serverThreads);
        server.createContext("/favicon.ico", exchange -> {
            iconStarted.countDown();
            try
            {
                if (!releaseIcon.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    throw new IOException("Timed out waiting to release favicon");
                Fixtures.respond(exchange, 404, "");
            }
            catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            }
        });
        server.createContext("/feed", exchange -> Fixtures.respond(exchange, 200,
            "<rss version=\"2.0\"><channel><title>News</title><link>http://127.0.0.1:"
                + server.getAddress().getPort() + "/</link>"
                + "<description>News</description></channel></rss>"));
        server.start();
        try
        {
            String feed = "http://127.0.0.1:" + server.getAddress().getPort() + "/feed";
            ConfigStore config = new ConfigStore(directory.resolve("slow-icon.json"));
            config.save(new AppConfig(List.of(new AppConfig.Feed(feed, 60, true)), List.of()));
            try (FeedPoller poller = new FeedPoller(config))
            {
                try
                {
                    var tick = tickThread.submit(poller::tick);
                    assertTrue(iconStarted.await(5, java.util.concurrent.TimeUnit.SECONDS));
                    tick.get(5, java.util.concurrent.TimeUnit.SECONDS);
                    assertTrue(poller.status().get("feeds").get(feed).get("initialized").asBoolean());
                }
                finally
                {
                    releaseIcon.countDown();
                }
            }
        }
        finally
        {
            releaseIcon.countDown();
            server.stop(0);
            tickThread.shutdownNow();
            serverThreads.shutdownNow();
        }
    }

    private static byte[] iconFrames(byte[][] frames, int[] widths, int[] heights)
    {
        int offset = 6 + 16 * frames.length;
        int length = offset;
        for (byte[] frame : frames)
            length += frame.length;
        ByteBuffer data = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
        data.putShort((short) 0).putShort((short) 1).putShort((short) frames.length);
        for (int i = 0; i < frames.length; i++)
        {
            data.put((byte) widths[i]).put((byte) heights[i]).put((byte) 0).put((byte) 0)
                .putShort((short) 1).putShort((short) 32).putInt(frames[i].length).putInt(offset);
            offset += frames[i].length;
        }
        for (byte[] frame : frames)
            data.put(frame);
        return data.array();
    }

    private static byte[] ico(int smallColor, int largeColor) throws IOException
    {
        List<byte[]> images = new ArrayList<>();
        for (int[] sample : new int[][] { { 16, smallColor }, { 128, largeColor } })
        {
            BufferedImage image = new BufferedImage(sample[0], sample[0], BufferedImage.TYPE_INT_ARGB);
            for (int y = 0; y < sample[0]; y++)
                for (int x = 0; x < sample[0]; x++)
                    image.setRGB(x, y, sample[1]);
            ByteArrayOutputStream png = new ByteArrayOutputStream();
            assertTrue(ImageIO.write(image, "png", png));
            images.add(png.toByteArray());
        }

        int offset = 6 + 16 * images.size();
        ByteBuffer data = ByteBuffer.allocate(offset + images.stream().mapToInt(image -> image.length).sum())
            .order(ByteOrder.LITTLE_ENDIAN);
        data.putShort((short) 0).putShort((short) 1).putShort((short) images.size());
        for (int i = 0; i < images.size(); i++)
        {
            int size = i == 0 ? 16 : 128;
            data.put((byte) size).put((byte) size).put((byte) 0).put((byte) 0)
                .putShort((short) 1).putShort((short) 32).putInt(images.get(i).length).putInt(offset);
            offset += images.get(i).length;
        }
        images.forEach(data::put);
        return data.array();
    }

    private static byte[] pngWithCompressedProfile(byte[] png) throws IOException
    {
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (DeflaterOutputStream deflater = new DeflaterOutputStream(compressed))
        {
            deflater.write(new byte[128 * 1024]);
        }
        ByteArrayOutputStream profile = new ByteArrayOutputStream();
        profile.write("profile".getBytes(StandardCharsets.US_ASCII));
        profile.write(0);
        profile.write(0);
        profile.write(compressed.toByteArray());
        return pngWithChunk(png, "iCCP", profile.toByteArray());
    }

    private static byte[] pngWithChunk(byte[] png, String chunkType, byte[] contents) throws IOException
    {
        byte[] type = chunkType.getBytes(StandardCharsets.US_ASCII);
        CRC32 crc = new CRC32();
        crc.update(type);
        crc.update(contents);
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        result.write(png, 0, 33);
        DataOutputStream chunk = new DataOutputStream(result);
        chunk.writeInt(contents.length);
        chunk.write(type);
        chunk.write(contents);
        chunk.writeInt((int) crc.getValue());
        result.write(png, 33, png.length - 33);
        return result.toByteArray();
    }

    @Test
    void importedBaselineEntriesPersistAndManualTestsDoNotChangeAutomaticState() throws Exception
    {
        try (Fixtures fixtures = new Fixtures())
        {
            ConfigStore config = config(fixtures, true);
            config.save(new AppConfig(config.get().feeds(), List.of(
                new AppConfig.Webhook(fixtures.url("/good"), false),
                new AppConfig.Webhook(fixtures.url("/flaky"), false))));
            TestClock clock = new TestClock();
            try (FeedPoller poller = new FeedPoller(config, clock))
            {
                poller.tick();
                JsonNode page = poller.entries(0, 20, null);
                assertEquals(1, page.get("total").asInt(), "Baseline entries must be browsable");
                JsonNode entry = page.get("entries").get(0);
                assertEquals("story-1", entry.get("payload").get("id").asText());
                assertEquals(clock.millis(), entry.get("importedAt").asLong());
                String id = entry.get("id").asText();
                JsonNode before = poller.status();
                JsonNode sent = poller.testSend(id, fixtures.url("/good"));
                assertEquals(204, sent.get("statusCode").asInt());
                poller.testSend(id, fixtures.url("/good"));
                assertEquals(2, fixtures.good.size(), "Disabled endpoints should still allow explicit tests");
                assertEquals(entry.get("payload"), fixtures.good.getFirst());
                assertEquals(List.of("true", "true"), fixtures.testFlags);
                assertNotEquals(fixtures.goodIds.get(0), fixtures.goodIds.get(1), "Each test is a separate delivery");
                assertEquals(before, poller.status(), "Tests must not alter the queue or deduplication");
                assertThrows(IOException.class, () -> poller.testSend(id, fixtures.url("/flaky")));
                assertThrows(IllegalArgumentException.class, () -> poller.testSend("missing", fixtures.url("/good")));
                assertThrows(IllegalArgumentException.class, () -> poller.testSend(id, fixtures.url("/unconfigured")));
                assertEquals(0, poller.status().get("pendingCount").asInt(), "Failed tests must not enqueue a retry");
                fixtures.version = 2;
                clock.advance(60);
                poller.tick();
                assertEquals(2, poller.entries(0, 1, null).get("total").asInt());
                assertEquals("story-2", poller.entries(0, 1, null).get("entries").get(0).get("payload").get("id").asText());
                assertEquals("story-1", poller.entries(1, 1, null).get("entries").get(0).get("payload").get("id").asText());
                assertEquals(0, poller.entries(0, 20, "https://other.example/feed").get("total").asInt());
                assertTrue(poller.entries(Integer.MAX_VALUE, 100, null).get("entries").isEmpty());
                assertThrows(IllegalArgumentException.class, () -> poller.entries(-1, 20, null));
                assertThrows(IllegalArgumentException.class, () -> poller.entries(0, 101, null));
            }
            try (FeedPoller restarted = new FeedPoller(config, clock))
            {
                assertEquals(2, restarted.entries(0, 20, fixtures.url("/feed")).get("total").asInt());
            }
        }
    }

    @Test
    void legacyStateImportsVisibleHistoryWithoutReplayingSeenEntries() throws Exception
    {
        try (Fixtures fixtures = new Fixtures())
        {
            ConfigStore config = config(fixtures, false);
            TestClock clock = new TestClock();
            try (FeedPoller poller = new FeedPoller(config, clock))
            {
                poller.tick();
            }
            // Simulate state from a version that did not save imported entries.
            var state = (com.fasterxml.jackson.databind.node.ObjectNode) JsonFiles.read(config.statePath());
            ((com.fasterxml.jackson.databind.node.ObjectNode) state.get("feeds").get(fixtures.url("/feed"))).remove("archived");
            JsonFiles.write(config.statePath(), state);
            try (var files = Files.list(config.entriesDirectory()))
            {
                for (Path file : files.toList())
                    Files.delete(file);
            }
            clock.advance(60);
            try (FeedPoller upgraded = new FeedPoller(config, clock))
            {
                upgraded.tick();
                assertNull(fixtures.etagReceived, "Legacy state must fetch XML once to populate history");
                assertEquals(1, upgraded.entries(0, 20, null).get("total").asInt());
                assertTrue(fixtures.good.isEmpty(), "History migration must not resend seen entries");
            }
        }
    }

    @Test
    void entriesAreStoredAsFilesAndOldStateFilesAreMigrated() throws Exception
    {
        try (Fixtures fixtures = new Fixtures())
        {
            ConfigStore config = config(fixtures, false);
            String feed = fixtures.url("/feed");
            TestClock clock = new TestClock();
            try (FeedPoller poller = new FeedPoller(config, clock))
            {
                poller.tick();
                String id = poller.entries(0, 1, null).get("entries").get(0).get("id").asText();
                JsonNode file = JsonFiles.read(config.entriesDirectory().resolve(id + ".json"));
                assertEquals(feed, file.get("feedUrl").asText());
                assertEquals("story-1", file.get("payload").get("id").asText());
                assertEquals(directory.resolve("state.json"), config.statePath());
                assertFalse(JsonFiles.read(config.statePath()).get("feeds").get(feed).has("entries"));
            }

            // Rebuild the pre-upgrade layout: rss-to-webhook.json.state.json with entries embedded per feed.
            var state = (com.fasterxml.jackson.databind.node.ObjectNode) JsonFiles.read(config.statePath());
            var saved = (com.fasterxml.jackson.databind.node.ObjectNode) state.get("feeds").get(feed);
            saved.remove("archived");
            var embedded = saved.putObject("entries");
            try (var files = Files.list(config.entriesDirectory()))
            {
                for (Path path : files.toList())
                {
                    JsonNode record = JsonFiles.read(path);
                    embedded.putObject(record.get("key").asText()).put("importedAt", record.get("importedAt").asLong())
                        .set("payload", record.get("payload"));
                    Files.delete(path);
                }
            }
            JsonFiles.write(config.legacyStatePath(), state);
            Files.delete(config.statePath());
            Files.writeString(config.entriesDirectory().resolve("not-an-entry.json"), "{}");

            clock.advance(60);
            fixtures.version = 2;
            try (FeedPoller upgraded = new FeedPoller(config, clock))
            {
                assertFalse(Files.exists(config.legacyStatePath()), "The old state file is replaced by state.json");
                assertFalse(JsonFiles.read(config.statePath()).get("feeds").get(feed).has("entries"));
                assertEquals(1, upgraded.entries(0, 20, null).get("total").asInt(), "Embedded entries are moved to files");
                upgraded.tick();
                assertEquals("\"v1\"", fixtures.etagReceived, "Migrated feeds keep conditional requests");
                assertEquals(1, fixtures.good.size(), "Only the new entry is delivered after migration");
                assertEquals(2, upgraded.entries(0, 20, null).get("total").asInt());

                config.save(new AppConfig(List.of(), config.get().webhooks()));
                upgraded.tick();
                assertEquals(0, upgraded.entries(0, 20, null).get("total").asInt());
                try (var files = Files.list(config.entriesDirectory()))
                {
                    assertEquals(List.of("not-an-entry.json"), files.map(path -> path.getFileName().toString()).toList(),
                        "Removing a feed deletes its entry files");
                }
            }
        }
    }

    @Test
    void oldWebhookLogFileIsRenamedToLogJson() throws Exception
    {
        ConfigStore config = new ConfigStore(directory.resolve("rss-to-webhook.json"));
        JsonFiles.write(config.legacyLogPath(), JsonFiles.JSON.readTree(
            "[{\"at\":1,\"webhookUrl\":\"https://example.org/hook\",\"success\":true}]"));
        try (FeedPoller poller = new FeedPoller(config))
        {
            assertEquals(directory.resolve("log.json"), config.logPath());
            assertFalse(Files.exists(config.legacyLogPath()));
            assertEquals(1, poller.deliveries(0, 10, null, false).get("total").asInt());
        }
    }

    @Test
    void corruptStateIsRejectedRatherThanReplayingHistory() throws Exception
    {
        ConfigStore config = new ConfigStore(directory.resolve("config.json"));
        JsonFiles.write(config.statePath(), JsonFiles.JSON.createObjectNode().put("feeds", "invalid"));
        assertThrows(IOException.class, () -> new FeedPoller(config));
    }
}
