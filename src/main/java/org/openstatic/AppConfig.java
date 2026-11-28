package org.openstatic;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** {@code publicUrl} is the externally reachable admin URL ending in "/", or "" when unset. */
record AppConfig(List<Feed> feeds, List<Webhook> webhooks, String publicUrl)
{
    static final int DEFAULT_INTERVAL = 900;
    record Feed(String url, String name, int intervalSeconds, boolean enabled)
    {
        Feed(String url, int intervalSeconds, boolean enabled)
        {
            this(url, "", intervalSeconds, enabled);
        }
    }

    record Webhook(String url, boolean enabled, List<String> feedUrls)
    {
        Webhook
        {
            if (feedUrls != null)
                feedUrls = List.copyOf(feedUrls);
        }

        Webhook(String url, boolean enabled)
        {
            this(url, enabled, null);
        }

        boolean receives(String feedUrl)
        {
            return feedUrls == null || feedUrls.contains(feedUrl);
        }
    }

    AppConfig
    {
        feeds = List.copyOf(feeds);
        webhooks = List.copyOf(webhooks);
        publicUrl = publicUrl == null ? "" : publicUrl;
    }

    AppConfig(List<Feed> feeds, List<Webhook> webhooks)
    {
        this(feeds, webhooks, "");
    }

    AppConfig withPublicUrl(String url)
    {
        return new AppConfig(feeds, webhooks, url);
    }

    static AppConfig empty()
    {
        return new AppConfig(List.of(), List.of());
    }

    static AppConfig parse(JsonNode root)
    {
        requireObject(root, "Configuration");
        rejectUnknown(root, Set.of("feeds", "webhooks", "publicUrl"));
        List<Feed> feeds = new ArrayList<>();
        Set<String> feedUrls = new HashSet<>();
        for (JsonNode feed : array(root, "feeds"))
        {
            requireObject(feed, "Feed");
            rejectUnknown(feed, Set.of("url", "name", "intervalSeconds", "enabled"));
            String url = url(feed);
            if (!feedUrls.add(url))
                throw new IllegalArgumentException("Duplicate feed URL: " + url);
            JsonNode name = feed.get("name");
            if (name != null && !name.isTextual())
                throw new IllegalArgumentException("Feed name must be a string");
            JsonNode interval = feed.get("intervalSeconds");
            if (interval != null && (!interval.isIntegralNumber() || !interval.canConvertToInt()))
                throw new IllegalArgumentException("intervalSeconds must be an integer");
            int seconds = interval == null ? DEFAULT_INTERVAL : interval.intValue();
            if (seconds < 60 || seconds > 86400)
                throw new IllegalArgumentException("Polling interval must be between 60 and 86400 seconds");
            feeds.add(new Feed(url, name == null ? "" : name.textValue().trim(), seconds, enabled(feed)));
        }
        List<Webhook> webhooks = new ArrayList<>();
        Set<String> webhookUrls = new HashSet<>();
        for (JsonNode webhook : array(root, "webhooks"))
        {
            requireObject(webhook, "Webhook");
            rejectUnknown(webhook, Set.of("url", "enabled", "feedUrls"));
            String url = url(webhook);
            if (!webhookUrls.add(url))
                throw new IllegalArgumentException("Duplicate webhook URL: " + url);
            webhooks.add(new Webhook(url, enabled(webhook), selectedFeeds(webhook, feedUrls)));
        }
        JsonNode publicUrl = root.get("publicUrl");
        if (publicUrl != null && !publicUrl.isTextual())
            throw new IllegalArgumentException("publicUrl must be a string");
        return new AppConfig(feeds, webhooks, publicUrl == null ? "" : validatePublicUrl(publicUrl.textValue()));
    }

    /** Validates a public mount URL and normalizes it to end with "/"; blank clears it. */
    static String validatePublicUrl(String value)
    {
        String url = value.trim();
        if (url.isEmpty())
            return "";
        validateUrl(url);
        if (URI.create(url).getRawQuery() != null)
            throw new IllegalArgumentException("Public URL must not include a query string: " + url);
        return url.endsWith("/") ? url : url + "/";
    }

    ObjectNode toJson()
    {
        ObjectNode root = JsonFiles.JSON.createObjectNode();
        if (!publicUrl.isEmpty())
            root.put("publicUrl", publicUrl);
        ArrayNode feedNodes = root.putArray("feeds");
        for (Feed feed : feeds)
            feedNodes.addObject().put("url", feed.url()).put("name", feed.name()).put("intervalSeconds", feed.intervalSeconds())
                .put("enabled", feed.enabled());
        ArrayNode webhookNodes = root.putArray("webhooks");
        for (Webhook webhook : webhooks)
        {
            ObjectNode node = webhookNodes.addObject().put("url", webhook.url()).put("enabled", webhook.enabled());
            if (webhook.feedUrls() != null)
            {
                ArrayNode selected = node.putArray("feedUrls");
                webhook.feedUrls().forEach(selected::add);
            }
        }
        return root;
    }

    private static List<String> selectedFeeds(JsonNode webhook, Set<String> feedUrls)
    {
        JsonNode selected = webhook.get("feedUrls");
        if (selected == null)
            return null;
        if (!selected.isArray())
            throw new IllegalArgumentException("feedUrls must be an array of configured feed URLs");
        List<String> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (JsonNode value : selected)
        {
            if (!value.isTextual())
                throw new IllegalArgumentException("feedUrls must contain strings");
            String url = value.textValue().trim();
            if (!feedUrls.contains(url))
                throw new IllegalArgumentException("Unknown feed URL in webhook: " + url);
            if (!seen.add(url))
                throw new IllegalArgumentException("Duplicate feed URL in webhook: " + url);
            result.add(url);
        }
        return result;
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
        return validateUrl(value.textValue());
    }

    static String validateUrl(String value)
    {
        String url = value.trim();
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
