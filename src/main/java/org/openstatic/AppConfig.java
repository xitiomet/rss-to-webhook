package org.openstatic;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

record AppConfig(List<Feed> feeds, List<Webhook> webhooks)
{
    static final int DEFAULT_INTERVAL = 900;
    record Feed(String url, int intervalSeconds, boolean enabled) {}
    record Webhook(String url, boolean enabled) {}

    AppConfig
    {
        feeds = List.copyOf(feeds);
        webhooks = List.copyOf(webhooks);
    }

    static AppConfig empty()
    {
        return new AppConfig(List.of(), List.of());
    }

    static AppConfig parse(JsonNode root)
    {
        requireObject(root, "Configuration");
        rejectUnknown(root, Set.of("feeds", "webhooks"));
        List<Feed> feeds = new ArrayList<>();
        Set<String> feedUrls = new HashSet<>();
        for (JsonNode feed : array(root, "feeds"))
        {
            requireObject(feed, "Feed");
            rejectUnknown(feed, Set.of("url", "intervalSeconds", "enabled"));
            String url = url(feed);
            if (!feedUrls.add(url))
                throw new IllegalArgumentException("Duplicate feed URL: " + url);
            JsonNode interval = feed.get("intervalSeconds");
            if (interval != null && (!interval.isIntegralNumber() || !interval.canConvertToInt()))
                throw new IllegalArgumentException("intervalSeconds must be an integer");
            int seconds = interval == null ? DEFAULT_INTERVAL : interval.intValue();
            if (seconds < 60 || seconds > 86400)
                throw new IllegalArgumentException("Polling interval must be between 60 and 86400 seconds");
            feeds.add(new Feed(url, seconds, enabled(feed)));
        }
        List<Webhook> webhooks = new ArrayList<>();
        Set<String> webhookUrls = new HashSet<>();
        for (JsonNode webhook : array(root, "webhooks"))
        {
            requireObject(webhook, "Webhook");
            rejectUnknown(webhook, Set.of("url", "enabled"));
            String url = url(webhook);
            if (!webhookUrls.add(url))
                throw new IllegalArgumentException("Duplicate webhook URL: " + url);
            webhooks.add(new Webhook(url, enabled(webhook)));
        }
        return new AppConfig(feeds, webhooks);
    }

    ObjectNode toJson()
    {
        ObjectNode root = JsonFiles.JSON.createObjectNode();
        ArrayNode feedNodes = root.putArray("feeds");
        for (Feed feed : feeds)
            feedNodes.addObject().put("url", feed.url()).put("intervalSeconds", feed.intervalSeconds())
                .put("enabled", feed.enabled());
        ArrayNode webhookNodes = root.putArray("webhooks");
        for (Webhook webhook : webhooks)
            webhookNodes.addObject().put("url", webhook.url()).put("enabled", webhook.enabled());
        return root;
    }

    private static JsonNode array(JsonNode root, String name)
    {
        JsonNode value = root.get(name);
        if (value == null || !value.isArray())
            throw new IllegalArgumentException(name + " must be an array");
        return value;
    }

    private static void requireObject(JsonNode value, String name)
    {
        if (value == null || !value.isObject())
            throw new IllegalArgumentException(name + " must be a JSON object");
    }

    private static void rejectUnknown(JsonNode root, Set<String> allowed)
    {
        root.fieldNames().forEachRemaining(name -> {
            if (!allowed.contains(name))
                throw new IllegalArgumentException("Unknown configuration field: " + name);
        });
    }

    private static String url(JsonNode node)
    {
        JsonNode value = node.get("url");
        if (value == null || !value.isTextual())
            throw new IllegalArgumentException("url must be a string");
        String url = value.textValue().trim();
        URI uri;
        try
        {
            uri = URI.create(url);
        }
        catch (IllegalArgumentException e)
        {
            throw new IllegalArgumentException("Invalid URL: " + url, e);
        }
        if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
            || uri.getHost() == null || uri.getRawUserInfo() != null || uri.getFragment() != null
            || uri.getPort() > 65535 || uri.getPort() == 0)
            throw new IllegalArgumentException("Use an absolute HTTP(S) URL without credentials or a fragment: " + url);
        return url;
    }

    private static boolean enabled(JsonNode node)
    {
        JsonNode value = node.get("enabled");
        if (value != null && !value.isBoolean())
            throw new IllegalArgumentException("enabled must be a boolean");
        return value == null || value.booleanValue();
    }
}
