package org.openstatic;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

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
                respond(exchange, 200, "<rss version=\"2.0\"><channel><title>News</title><link>https://example.org</link>"
                    + "<description>News feed</description>" + entries + "</channel></rss>");
            });
            server.createContext("/good", exchange -> {
                assertEquals("POST", exchange.getRequestMethod());
                assertTrue(exchange.getRequestHeaders().getFirst("Content-Type").startsWith("application/json"));
                good.add(JsonFiles.JSON.readTree(exchange.getRequestBody()));
                goodIds.add(exchange.getRequestHeaders().getFirst("X-RSS-Delivery-ID"));
                testFlags.add(exchange.getRequestHeaders().getFirst("X-RSS-Test"));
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
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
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
            var state = (com.fasterxml.jackson.databind.node.ObjectNode) JsonFiles.read(config.statePath());
            ((com.fasterxml.jackson.databind.node.ObjectNode) state.get("feeds").get(fixtures.url("/feed"))).remove("entries");
            JsonFiles.write(config.statePath(), state);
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
    void corruptStateIsRejectedRatherThanReplayingHistory() throws Exception
    {
        ConfigStore config = new ConfigStore(directory.resolve("config.json"));
        JsonFiles.write(config.statePath(), JsonFiles.JSON.createObjectNode().put("feeds", "invalid"));
        assertThrows(IOException.class, () -> new FeedPoller(config));
    }
}
