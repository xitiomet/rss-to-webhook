package org.openstatic;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.eclipse.jetty.client.ContentResponse;
import org.eclipse.jetty.client.HttpClient;
import org.eclipse.jetty.client.FutureResponseListener;
import org.eclipse.jetty.client.Request;
import org.eclipse.jetty.client.StringRequestContent;
import org.eclipse.jetty.http.HttpHeader;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

final class FeedPoller implements AutoCloseable
{
    private static final int MAX_FEED_BYTES = 5 * 1024 * 1024;
    private final ConfigStore configs;
    private final Path path;
    private final Clock clock;
    private final HttpClient client = new HttpClient();
    private final FeedIcons icons;
    private final Map<String, String> siteLinks = new java.util.concurrent.ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private final AtomicBoolean closed = new AtomicBoolean();
    private ObjectNode state;
    private volatile ObjectNode status = JsonFiles.JSON.createObjectNode();
    private volatile List<ObjectNode> history = List.of();
    private static final java.util.regex.Pattern ENTRY_FILE = java.util.regex.Pattern.compile("[0-9a-f]{64}\\.json");
    private final Path entriesDirectory;
    /** Imported entries by id, mirroring entries/<id>.json; only touched while holding this poller's lock. */
    private final Map<String, ObjectNode> archive = new HashMap<>();
    private boolean historyDirty = true;
    private AppConfig archivedFor;
    static final int LOG_LIMIT = 500;
    private final Path logPath;
    private final ArrayDeque<ObjectNode> log = new ArrayDeque<>();

    FeedPoller(ConfigStore configs) throws Exception
    {
        this(configs, Clock.systemUTC());
    }

    FeedPoller(ConfigStore configs, Clock clock) throws Exception
    {
        this.configs = configs;
        this.path = configs.statePath();
        this.entriesDirectory = configs.entriesDirectory();
        this.clock = clock;
        loadArchive();
        Path legacy = configs.legacyStatePath();
        boolean fromLegacy = !Files.exists(path) && Files.exists(legacy);
        if (Files.exists(path) || fromLegacy)
        {
            JsonNode loaded = JsonFiles.read(fromLegacy ? legacy : path);
            validateState(loaded);
            state = (ObjectNode) loaded;
            if (migrateEntries() || fromLegacy)
                JsonFiles.write(path, state);
            if (fromLegacy)
            {
                Files.delete(legacy);
                System.out.println("Moved delivery state from " + legacy.getFileName() + " to " + path.getFileName());
            }
        }
        else
        {
            state = JsonFiles.JSON.createObjectNode();
            state.putObject("feeds");
            state.putArray("pending");
            JsonFiles.write(path, state);
        }
        this.logPath = configs.logPath();
        Path legacyLog = configs.legacyLogPath();
        if (!Files.exists(logPath) && Files.exists(legacyLog))
        {
            try
            {
                Files.move(legacyLog, logPath, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            }
            catch (java.nio.file.AtomicMoveNotSupportedException e)
            {
                Files.move(legacyLog, logPath);
            }
            System.out.println("Moved webhook log from " + legacyLog.getFileName() + " to " + logPath.getFileName());
        }
        loadLog();
        client.setUserAgentField(new org.eclipse.jetty.http.HttpField(HttpHeader.USER_AGENT, "RSS-to-Webhook/1.0"));
        client.setConnectTimeout(10000);
        client.start();
        state.get("feeds").properties().forEach(feed -> {
            if (feed.getValue().path("siteUrl").isTextual())
                siteLinks.put(feed.getKey(), feed.getValue().get("siteUrl").asText());
        });
        icons = new FeedIcons(configs.resourceDirectory(), client, siteLinks::get);
        publishStatus(null);
    }

    void start()
    {
        scheduler.scheduleWithFixedDelay(this::tick, 0, 1, TimeUnit.SECONDS);
    }

    synchronized void tick()
    {
        try
        {
            AppConfig config = configs.get();
            ObjectNode next = state.deepCopy();
            reconcile(next, config);
            if (config != archivedFor)
            {
                removeEntriesOfDeletedFeeds(config);
                archivedFor = config;
            }
            long now = clock.millis();
            ObjectNode feeds = (ObjectNode) next.get("feeds");
            for (AppConfig.Feed feed : config.feeds())
            {
                if (!feed.enabled())
                    continue;
                ObjectNode saved = (ObjectNode) feeds.get(feed.url());
                if (saved == null)
                {
                    saved = feeds.putObject(feed.url());
                    saved.put("initialized", false);
                    saved.putObject("seen");
                    saved.put("archived", true);
                }
                if (now >= saved.path("nextPollAt").asLong())
                    poll(feed, saved, (ArrayNode) next.get("pending"), config, now);
            }
            // After polling, so newly added feeds can use their declared website for icon discovery.
            config.feeds().forEach(feed -> icons.ensure(feed.url()));
            if (!next.equals(state))
            {
                // Persist discovery before any POST, so a crash cannot silently lose a queued entry.
                JsonFiles.write(path, next);
                state = next;
            }
            deliver(config, now);
            publishStatus(null);
        }
        catch (Exception e)
        {
            if (e instanceof InterruptedException)
                Thread.currentThread().interrupt();
            System.err.println("Polling/state error: " + e.getMessage());
            publishStatus("Polling/state error: " + e.getMessage());
        }
    }

    private void poll(AppConfig.Feed feed, ObjectNode saved, ArrayNode pending, AppConfig config, long now)
    {
        saved.put("lastCheckedAt", now);
        saved.put("nextPollAt", now + feed.intervalSeconds() * 1000L);
        try
        {
            Request request = feedRequest(feed.url());
            // Feeds from versions without saved entries are fetched in full once to populate entries/.
            boolean archived = saved.path("archived").asBoolean();
            if (archived && saved.hasNonNull("etag"))
                request.headers(headers -> headers.put(HttpHeader.IF_NONE_MATCH, saved.get("etag").asText()));
            if (archived && saved.hasNonNull("lastModified"))
                request.headers(headers -> headers.put(HttpHeader.IF_MODIFIED_SINCE, saved.get("lastModified").asText()));
            ContentResponse response = send(request, MAX_FEED_BYTES);
            if (response.getStatus() == 304 && saved.path("initialized").asBoolean())
            {
                saved.put("lastSuccessAt", now);
                saved.remove("error");
                return;
            }
            if (response.getStatus() != 200)
            {
                if (response.getStatus() == 429 || response.getStatus() == 503)
                    saved.put("nextPollAt", Math.max(saved.get("nextPollAt").asLong(), retryAfter(response, now)));
                throw new IOException("Feed returned HTTP " + response.getStatus());
            }
            FeedReader.Document document = FeedReader.read(feed.url(), response.getContent());
            List<FeedReader.Entry> entries = document.entries();
            String siteUrl = document.link() == null ? "" : document.link().trim();
            saved.put("siteUrl", siteUrl);
            siteLinks.put(feed.url(), siteUrl);
            ObjectNode seen = (ObjectNode) saved.get("seen");
            boolean initialized = saved.path("initialized").asBoolean();
            // Feed documents are usually newest-first; enqueue older new entries first.
            for (int i = entries.size() - 1; i >= 0; i--)
            {
                FeedReader.Entry entry = entries.get(i);
                if (!archive.containsKey(entryId(feed.url(), entry.key())))
                    writeEntry(feed.url(), entry.key(), entry.payload(), now);
                if (seen.has(entry.key()))
                    continue;
                seen.put(entry.key(), true);
                if (initialized)
                {
                    for (AppConfig.Webhook webhook : config.webhooks())
                    {
                        if (!webhook.enabled() || !webhook.receives(feed.url()))
                            continue;
                        ObjectNode delivery = pending.addObject();
                        delivery.put("feedUrl", feed.url());
                        delivery.put("webhookUrl", webhook.url());
                        delivery.put("deliveryId", FeedReader.hash(feed.url() + "\n" + entry.key() + "\n" + webhook.url()));
                        delivery.set("payload", entry.payload());
                        delivery.put("attempts", 0);
                        delivery.put("nextAttemptAt", now);
                    }
                }
            }
            saved.put("initialized", true);
            saved.put("archived", true);
            saved.put("etag", response.getHeaders().get(HttpHeader.ETAG));
            saved.put("lastModified", response.getHeaders().get(HttpHeader.LAST_MODIFIED));
            saved.put("lastSuccessAt", now);
            saved.remove("error");
        }
        catch (Exception e)
        {
            if (e instanceof InterruptedException)
                Thread.currentThread().interrupt();
            saved.put("error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            System.err.println("Feed fetch failed (" + feed.url() + "): " + saved.get("error").asText());
        }
    }

    String feedTitle(String url) throws Exception
    {
        ContentResponse response = send(feedRequest(url), MAX_FEED_BYTES);
        if (response.getStatus() != 200)
            throw new IOException("Feed returned HTTP " + response.getStatus());
        String title = FeedReader.title(response.getContent());
        return title == null ? "" : title.trim();
    }


    private Request feedRequest(String url)
    {
        return client.newRequest(url).timeout(30, TimeUnit.SECONDS)
            .headers(headers -> headers.put(HttpHeader.ACCEPT, "application/rss+xml, application/atom+xml, application/xml, text/xml;q=0.9"));
    }

    private void deliver(AppConfig config, long now) throws Exception
    {
        Set<String> activeFeeds = new HashSet<>();
        Map<String, AppConfig.Webhook> activeWebhooks = new HashMap<>();
        config.feeds().stream().filter(AppConfig.Feed::enabled).forEach(feed -> activeFeeds.add(feed.url()));
        config.webhooks().stream().filter(AppConfig.Webhook::enabled)
            .forEach(webhook -> activeWebhooks.put(webhook.url(), webhook));
        ArrayNode pending = (ArrayNode) state.get("pending");
        int attempted = 0;
        for (int i = 0; i < pending.size() && attempted < 20;)
        {
            ObjectNode delivery = (ObjectNode) pending.get(i);
            String feedUrl = delivery.get("feedUrl").asText();
            AppConfig.Webhook webhook = activeWebhooks.get(delivery.get("webhookUrl").asText());
            if (!activeFeeds.contains(feedUrl) || webhook == null || !webhook.receives(feedUrl)
                || now < delivery.get("nextAttemptAt").asLong())
            {
                i++;
                continue;
            }
            attempted++;
            boolean success = false;
            long retryAt = 0;
            long startedAt = clock.millis();
            long started = System.nanoTime();
            Integer statusCode = null;
            String error = null;
            JsonNode body = outgoing(delivery.get("payload"), config, feedUrl);
            try
            {
                Request request = withPayload(client.newRequest(delivery.get("webhookUrl").asText())
                    .method("POST").followRedirects(false).timeout(30, TimeUnit.SECONDS)
                    .headers(headers -> headers.put("X-RSS-Delivery-ID", delivery.get("deliveryId").asText())),
                    body, config.templateFor(webhook));
                ContentResponse response = send(request, 64 * 1024);
                statusCode = response.getStatus();
                if (response.getStatus() < 200 || response.getStatus() >= 300)
                {
                    if (response.getStatus() == 429 || response.getStatus() == 503)
                        retryAt = retryAfter(response, clock.millis());
                    throw new IOException("Webhook returned HTTP " + response.getStatus());
                }
                success = true;
            }
            catch (Exception e)
            {
                if (e instanceof InterruptedException)
                    Thread.currentThread().interrupt();
                int attempts = Math.min(30, delivery.get("attempts").asInt() + 1);
                long delay = Math.min(3600, 30L << Math.min(attempts - 1, 7));
                delivery.put("attempts", attempts);
                delivery.put("nextAttemptAt", Math.max(clock.millis() + delay * 1000, retryAt));
                error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                delivery.put("error", error);
                System.err.println("Webhook delivery failed (" + delivery.get("webhookUrl").asText() + "): " + error);
            }
            record(delivery.get("feedUrl").asText(), delivery.get("webhookUrl").asText(),
                delivery.get("deliveryId").asText(), body, false,
                success ? delivery.get("attempts").asInt() + 1 : delivery.get("attempts").asInt(),
                statusCode, error, startedAt, started);
            if (success)
                pending.remove(i);
            else
                i++;
            JsonFiles.write(path, state);
        }
    }

    static ContentResponse send(Request request, int maxBytes) throws Exception
    {
        FutureResponseListener listener = new FutureResponseListener(request, maxBytes);
        request.send(listener);
        try
        {
            return listener.get(35, TimeUnit.SECONDS);
        }
        catch (Exception e)
        {
            request.abort(e);
            throw e;
        }
    }

    private static long retryAfter(ContentResponse response, long now)
    {
        String value = response.getHeaders().get(HttpHeader.RETRY_AFTER);
        if (value == null)
            return now;
        try
        {
            long seconds = Long.parseLong(value.trim());
            return now + Math.min(86400, Math.max(0, seconds)) * 1000;
        }
        catch (NumberFormatException e)
        {
            try
            {
                long date = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli();
                return Math.min(now + 86400000L, Math.max(now, date));
            }
            catch (DateTimeParseException invalid)
            {
                System.err.println("Ignoring invalid Retry-After header: " + value);
                return now;
            }
        }
    }

    private static void reconcile(ObjectNode state, AppConfig config)
    {
        Set<String> feeds = new HashSet<>();
        Set<String> webhooks = new HashSet<>();
        config.feeds().forEach(feed -> feeds.add(feed.url()));
        config.webhooks().forEach(webhook -> webhooks.add(webhook.url()));
        Iterator<String> names = state.get("feeds").fieldNames();
        while (names.hasNext())
            if (!feeds.contains(names.next()))
                names.remove();
        ArrayNode pending = (ArrayNode) state.get("pending");
        for (int i = pending.size() - 1; i >= 0; i--)
            if (!feeds.contains(pending.get(i).get("feedUrl").asText())
                || !webhooks.contains(pending.get(i).get("webhookUrl").asText()))
                pending.remove(i);
    }

    ObjectNode status()
    {
        return status.deepCopy();
    }

    ObjectNode entries(int offset, int limit, String feedUrl)
    {
        if (offset < 0 || limit < 1 || limit > 100)
            throw new IllegalArgumentException("offset must be nonnegative and limit must be between 1 and 100");
        List<ObjectNode> filtered = history.stream()
            .filter(entry -> feedUrl == null || feedUrl.equals(entry.get("feedUrl").asText())).toList();
        ObjectNode result = JsonFiles.JSON.createObjectNode();
        result.put("total", filtered.size()).put("offset", offset).put("limit", limit);
        ArrayNode entries = result.putArray("entries");
        int end = (int) Math.min((long) offset + limit, filtered.size());
        for (int i = offset; i < end; i++)
            entries.add(filtered.get(i).deepCopy());
        return result;
    }

    /** Adds iconUrl to a webhook body when a public URL is configured and the feed's icon has been imported. */
    private JsonNode outgoing(JsonNode payload, AppConfig config, String feedUrl)
    {
        String icon = config.publicUrl().isEmpty() ? null : icons.relativePath(feedUrl);
        if (icon == null || !payload.isObject())
            return payload;
        ObjectNode body = ((ObjectNode) payload).deepCopy();
        body.put("iconUrl", config.publicUrl() + icon);
        return body;
    }

    /** Adds the webhook's template headers and rendered body to a request, or the payload itself as JSON. */
    private static Request withPayload(Request request, JsonNode payload, AppConfig.Template template) throws IOException
    {
        if (template == null)
            return request.body(new StringRequestContent("application/json", JsonFiles.JSON.writeValueAsString(payload)));
        request.headers(headers -> {
            for (AppConfig.Header header : template.headers())
                if (!header.name().equalsIgnoreCase("Content-Type"))
                    headers.put(header.name(), header.value());
            if (template.basicAuth())
                headers.put(HttpHeader.AUTHORIZATION, template.authorization());
        });
        return request.body(new StringRequestContent(template.contentType(), PayloadTemplates.render(template, payload)));
    }

    /** Renders an unsaved template with the newest imported entry, or sample values when none exist. */
    ObjectNode previewTemplate(AppConfig.Template template)
    {
        List<ObjectNode> entries = history;
        ObjectNode result = JsonFiles.JSON.createObjectNode();
        JsonNode payload;
        if (entries.isEmpty())
        {
            payload = PayloadTemplates.sample();
            result.put("sample", true);
        }
        else
        {
            ObjectNode entry = entries.getFirst();
            payload = outgoing(entry.get("payload"), configs.get(), entry.get("feedUrl").asText());
            result.put("sample", false).put("entryTitle", entry.get("payload").path("title").asText("(Untitled entry)"));
        }
        return describeRequest(result, template, payload);
    }

    /** Adds the Content-Type, effective headers (credentials redacted), and body that a request would send. */
    private static ObjectNode describeRequest(ObjectNode result, AppConfig.Template template, JsonNode payload)
    {
        if (template == null)
        {
            result.put("contentType", "application/json");
            result.putArray("headers").addObject().put("name", "Content-Type").put("value", "application/json");
            return result.put("body", payload.toPrettyString());
        }
        result.put("contentType", template.contentType());
        ArrayNode headers = result.putArray("headers");
        headers.addObject().put("name", "Content-Type").put("value", template.contentType());
        for (AppConfig.Header header : template.headers())
            if (!header.name().equalsIgnoreCase("Content-Type"))
                headers.addObject().put("name", header.name()).put("value", header.value());
        // The credentials are already in the admin form; keep them off the screen in previews.
        if (template.basicAuth())
            headers.addObject().put("name", "Authorization").put("value", "Basic (credentials for \"" + template.username() + "\")");
        return result.put("body", PayloadTemplates.render(template, payload));
    }

    /** The request a test send of an imported entry to a configured endpoint would make, using the saved template. */
    ObjectNode entryRequest(String entryId, String webhookUrl)
    {
        AppConfig config = configs.get();
        AppConfig.Webhook webhook = config.webhooks().stream().filter(candidate -> candidate.url().equals(webhookUrl))
            .findFirst().orElseThrow(() -> new IllegalArgumentException("Select a configured webhook endpoint"));
        ObjectNode imported = history.stream().filter(entry -> entry.get("id").asText().equals(entryId))
            .findFirst().orElseThrow(() -> new IllegalArgumentException("Imported entry not found"));
        AppConfig.Template template = config.templateFor(webhook);
        ObjectNode result = JsonFiles.JSON.createObjectNode().put("webhookUrl", webhookUrl);
        if (template == null)
            result.putNull("template");
        else
            result.put("template", template.name()).put("format", template.format().id());
        return describeRequest(result, template, outgoing(imported.get("payload"), config, imported.get("feedUrl").asText()));
    }

    ObjectNode testSend(String entryId, String webhookUrl) throws Exception
    {
        AppConfig config = configs.get();
        AppConfig.Webhook webhook = config.webhooks().stream().filter(candidate -> candidate.url().equals(webhookUrl))
            .findFirst().orElseThrow(() -> new IllegalArgumentException("Select a configured webhook endpoint"));
        ObjectNode imported = history.stream().filter(entry -> entry.get("id").asText().equals(entryId))
            .findFirst().orElseThrow(() -> new IllegalArgumentException("Imported entry not found"));
        String deliveryId = "test-" + UUID.randomUUID();
        JsonNode body = outgoing(imported.get("payload"), config, imported.get("feedUrl").asText());
        long startedAt = clock.millis();
        long started = System.nanoTime();
        Integer statusCode = null;
        try
        {
            Request request = withPayload(client.newRequest(webhookUrl).method("POST").followRedirects(false)
                .timeout(30, TimeUnit.SECONDS)
                .headers(headers -> headers.put("X-RSS-Delivery-ID", deliveryId).put("X-RSS-Test", "true")),
                body, config.templateFor(webhook));
            ContentResponse response = send(request, 64 * 1024);
            statusCode = response.getStatus();
            if (response.getStatus() < 200 || response.getStatus() >= 300)
                throw new IOException("Test webhook returned HTTP " + response.getStatus());
            record(imported.get("feedUrl").asText(), webhookUrl, deliveryId, body, true, 1,
                statusCode, null, startedAt, started);
        }
        catch (Exception e)
        {
            record(imported.get("feedUrl").asText(), webhookUrl, deliveryId, body, true, 1,
                statusCode, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(), startedAt, started);
            throw e;
        }
        return JsonFiles.JSON.createObjectNode().put("statusCode", statusCode)
            .put("entryId", entryId).put("webhookUrl", webhookUrl).put("deliveryId", deliveryId);
    }

    ObjectNode deliveries(int offset, int limit, String webhookUrl, boolean failedOnly)
    {
        if (offset < 0 || limit < 1 || limit > 100)
            throw new IllegalArgumentException("offset must be nonnegative and limit must be between 1 and 100");
        List<ObjectNode> filtered;
        synchronized (log)
        {
            filtered = log.stream()
                .filter(item -> webhookUrl == null || webhookUrl.equals(item.path("webhookUrl").asText()))
                .filter(item -> !failedOnly || !item.path("success").asBoolean()).toList();
        }
        ObjectNode result = JsonFiles.JSON.createObjectNode();
        result.put("total", filtered.size()).put("offset", offset).put("limit", limit);
        ArrayNode items = result.putArray("deliveries");
        int end = (int) Math.min((long) offset + limit, filtered.size());
        for (int i = offset; i < end; i++)
            items.add(filtered.get(i).deepCopy());
        return result;
    }

    private void record(String feedUrl, String webhookUrl, String deliveryId, JsonNode payload, boolean test,
        int attempt, Integer statusCode, String error, long startedAt, long startedNanos)
    {
        ObjectNode item = JsonFiles.JSON.createObjectNode();
        item.put("id", UUID.randomUUID().toString());
        item.put("at", startedAt);
        item.put("durationMs", (System.nanoTime() - startedNanos) / 1_000_000);
        item.put("feedUrl", feedUrl);
        item.put("webhookUrl", webhookUrl);
        item.put("deliveryId", deliveryId);
        item.put("title", payload.path("title").asText(""));
        item.put("link", payload.path("link").asText(""));
        item.put("test", test);
        item.put("attempt", attempt);
        item.put("success", error == null);
        if (statusCode != null)
            item.put("statusCode", statusCode);
        if (error != null)
            item.put("error", error);
        synchronized (log)
        {
            log.addFirst(item);
            while (log.size() > LOG_LIMIT)
                log.removeLast();
            try
            {
                ArrayNode array = JsonFiles.JSON.createArrayNode();
                log.forEach(array::add);
                JsonFiles.write(logPath, array);
            }
            catch (IOException e)
            {
                System.err.println("Unable to write webhook log: " + e.getMessage());
            }
        }
    }

    private void loadLog()
    {
        if (!Files.exists(logPath))
            return;
        try
        {
            JsonNode loaded = JsonFiles.read(logPath);
            if (!loaded.isArray())
                throw new IOException("expected a JSON array");
            for (JsonNode item : loaded)
                if (item.isObject() && item.path("at").canConvertToLong() && item.path("webhookUrl").isTextual()
                    && item.path("success").isBoolean() && log.size() < LOG_LIMIT)
                    log.addLast((ObjectNode) item);
        }
        catch (IOException e)
        {
            System.err.println("Ignoring unreadable webhook log " + logPath + ": " + e.getMessage());
        }
    }

    /** The entry's published date, else its updated date, else when it was imported (epoch millis). */
    private static long entryTime(ObjectNode entry)
    {
        for (String field : List.of("publishedAt", "updatedAt"))
        {
            JsonNode value = entry.path("payload").path(field);
            if (value.isTextual())
            {
                try
                {
                    return java.time.Instant.parse(value.asText()).toEpochMilli();
                }
                catch (java.time.format.DateTimeParseException e)
                {
                    // Try the next date.
                }
            }
        }
        return entry.get("importedAt").asLong();
    }

    private static String entryId(String feedUrl, String key)
    {
        return FeedReader.hash(feedUrl + "\n" + key);
    }

    private void writeEntry(String feedUrl, String key, JsonNode payload, long importedAt) throws IOException
    {
        String id = entryId(feedUrl, key);
        ObjectNode record = JsonFiles.JSON.createObjectNode();
        record.put("id", id).put("feedUrl", feedUrl).put("key", key).put("importedAt", importedAt);
        record.set("payload", payload);
        JsonFiles.write(entriesDirectory.resolve(id + ".json"), record);
        archive.put(id, record);
        historyDirty = true;
    }

    private void loadArchive() throws IOException
    {
        if (!Files.isDirectory(entriesDirectory))
            return;
        try (var files = Files.list(entriesDirectory))
        {
            for (Path file : (Iterable<Path>) files::iterator)
            {
                String name = file.getFileName().toString();
                if (name.startsWith(".") && name.endsWith(".tmp"))
                {
                    // Left behind by an interrupted atomic write.
                    Files.deleteIfExists(file);
                    continue;
                }
                if (!ENTRY_FILE.matcher(name).matches())
                    continue;
                try
                {
                    JsonNode record = JsonFiles.read(file);
                    String id = name.substring(0, name.length() - ".json".length());
                    if (!record.isObject() || !id.equals(record.path("id").asText()) || !record.path("feedUrl").isTextual()
                        || !record.path("key").isTextual() || !id.equals(entryId(record.get("feedUrl").asText(), record.get("key").asText()))
                        || !record.path("importedAt").isIntegralNumber() || !record.path("importedAt").canConvertToLong()
                        || !record.path("payload").isObject())
                        throw new IOException("not a valid imported entry");
                    archive.put(id, (ObjectNode) record);
                }
                catch (IOException e)
                {
                    System.err.println("Ignoring imported entry " + file + ": " + e.getMessage());
                }
            }
        }
    }

    /** Moves entries embedded in older state files into entries/; returns whether the state changed. */
    private boolean migrateEntries() throws IOException
    {
        boolean changed = false;
        for (var feed : state.get("feeds").properties())
        {
            ObjectNode saved = (ObjectNode) feed.getValue();
            if (!saved.has("entries"))
                continue;
            for (var entry : saved.get("entries").properties())
                if (!archive.containsKey(entryId(feed.getKey(), entry.getKey())))
                    writeEntry(feed.getKey(), entry.getKey(), entry.getValue().get("payload"), entry.getValue().get("importedAt").asLong());
            saved.remove("entries");
            saved.put("archived", true);
            changed = true;
        }
        return changed;
    }

    private void removeEntriesOfDeletedFeeds(AppConfig config) throws IOException
    {
        Set<String> feeds = new HashSet<>();
        config.feeds().forEach(feed -> feeds.add(feed.url()));
        for (Iterator<ObjectNode> records = archive.values().iterator(); records.hasNext();)
        {
            ObjectNode record = records.next();
            if (feeds.contains(record.get("feedUrl").asText()))
                continue;
            Files.deleteIfExists(entriesDirectory.resolve(record.get("id").asText() + ".json"));
            records.remove();
            historyDirty = true;
        }
    }

    private void publishStatus(String error)
    {
        ObjectNode view = JsonFiles.JSON.createObjectNode();
        view.set("feedIcons", icons.available(configs.get().feeds()));
        ObjectNode feeds = view.putObject("feeds");
        state.get("feeds").fields().forEachRemaining(entry -> {
            ObjectNode feed = ((ObjectNode) entry.getValue()).deepCopy();
            feed.remove(List.of("seen", "archived"));
            feed.put("seenCount", entry.getValue().get("seen").size());
            feeds.set(entry.getKey(), feed);
        });
        if (historyDirty)
        {
            List<ObjectNode> imported = new ArrayList<>(archive.size());
            for (ObjectNode record : archive.values())
            {
                ObjectNode item = record.deepCopy();
                item.remove("key");
                imported.add(item);
            }
            imported.sort(Comparator.<ObjectNode>comparingLong(FeedPoller::entryTime)
                .thenComparingLong(entry -> entry.get("importedAt").asLong())
                .thenComparing(entry -> entry.get("id").asText()).reversed());
            history = List.copyOf(imported);
            historyDirty = false;
        }
        view.put("pendingCount", state.get("pending").size());
        ArrayNode failures = view.putArray("failures");
        for (JsonNode delivery : state.get("pending"))
            if (delivery.has("error"))
                failures.addObject().put("webhookUrl", delivery.get("webhookUrl").asText())
                    .put("error", delivery.get("error").asText())
                    .put("nextAttemptAt", delivery.get("nextAttemptAt").asLong());
        if (error != null)
            view.put("error", error);
        status = view;
    }

    private static void validateState(JsonNode state) throws IOException
    {
        if (!state.isObject() || !state.path("feeds").isObject() || !state.path("pending").isArray())
            throw new IOException("Invalid delivery state file");
        for (JsonNode feed : state.get("feeds"))
        {
            if (!feed.isObject() || !feed.path("initialized").isBoolean() || !feed.path("seen").isObject())
                throw new IOException("Invalid feed state");
            for (String field : List.of("nextPollAt", "lastCheckedAt", "lastSuccessAt"))
                if (feed.has(field) && (!feed.get(field).isIntegralNumber() || !feed.get(field).canConvertToLong()))
                    throw new IOException("Invalid feed state timestamp");
            if (feed.has("archived") && !feed.get("archived").isBoolean())
                throw new IOException("Invalid feed state field: archived");
            for (String field : List.of("etag", "lastModified", "error", "siteUrl"))
                if (feed.hasNonNull(field) && !feed.get(field).isTextual())
                    throw new IOException("Invalid feed state field: " + field);
            // Older versions kept imported entries here; they are moved to entries/ on startup.
            if (feed.has("entries"))
            {
                if (!feed.get("entries").isObject())
                    throw new IOException("Invalid imported entry history");
                for (JsonNode entry : feed.get("entries"))
                    if (!entry.isObject() || !entry.path("payload").isObject()
                        || !entry.path("importedAt").isIntegralNumber() || !entry.path("importedAt").canConvertToLong())
                        throw new IOException("Invalid imported entry");
            }
        }
        for (JsonNode delivery : state.get("pending"))
        {
            if (!delivery.isObject() || !delivery.path("payload").isObject()
                || !delivery.path("feedUrl").isTextual() || !delivery.path("webhookUrl").isTextual()
                || !delivery.path("deliveryId").isTextual() || !delivery.path("attempts").isIntegralNumber()
                || !delivery.path("attempts").canConvertToInt() || delivery.path("attempts").asInt() < 0
                || delivery.path("attempts").asInt() > 30
                || !delivery.path("nextAttemptAt").isIntegralNumber()
                || !delivery.path("nextAttemptAt").canConvertToLong()
                || (delivery.has("error") && !delivery.get("error").isTextual()))
                throw new IOException("Invalid queued webhook state");
        }
    }

    @Override
    public void close() throws Exception
    {
        if (!closed.compareAndSet(false, true))
            return;
        scheduler.shutdownNow();
        if (!scheduler.awaitTermination(35, TimeUnit.SECONDS))
            System.err.println("Feed scheduler did not stop within 35 seconds");
        icons.close();
        client.stop();
    }
}
