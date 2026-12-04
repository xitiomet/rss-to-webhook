package org.openstatic;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** {@code publicUrl} is the externally reachable admin URL ending in "/", or "" when unset. */
record AppConfig(List<Feed> feeds, List<Webhook> webhooks, List<Template> templates, String publicUrl)
{
    static final int MAX_TEMPLATE_NAME = 100;
    static final int MAX_TEMPLATE_BODY = 64 * 1024;

    enum Format
    {
        JSON("application/json"), XML("application/xml");

        final String contentType;

        Format(String contentType)
        {
            this.contentType = contentType;
        }

        String id()
        {
            return name().toLowerCase(Locale.ROOT);
        }

        static Format parse(String id)
        {
            for (Format format : values())
                if (format.id().equals(id))
                    return format;
            throw new IllegalArgumentException("Template format must be \"json\" or \"xml\"");
        }
    }

    /** A named webhook body; {@code {{field}}} placeholders are filled from the entry payload. */
    record Template(String name, Format format, String body)
    {
    }

    static final int DEFAULT_INTERVAL = 900;
    record Feed(String url, String name, int intervalSeconds, boolean enabled)
    {
        Feed(String url, int intervalSeconds, boolean enabled)
        {
            this(url, "", intervalSeconds, enabled);
        }
    }

    /** {@code template} names a body template, or is null for the default JSON payload. */
    record Webhook(String url, boolean enabled, List<String> feedUrls, String template)
    {
        Webhook
        {
            if (feedUrls != null)
                feedUrls = List.copyOf(feedUrls);
        }

        Webhook(String url, boolean enabled, List<String> feedUrls)
        {
            this(url, enabled, feedUrls, null);
        }

        Webhook(String url, boolean enabled)
        {
            this(url, enabled, null, null);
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
        templates = List.copyOf(templates);
        publicUrl = publicUrl == null ? "" : publicUrl;
    }

    AppConfig(List<Feed> feeds, List<Webhook> webhooks, String publicUrl)
    {
        this(feeds, webhooks, List.of(), publicUrl);
    }

    AppConfig(List<Feed> feeds, List<Webhook> webhooks)
    {
        this(feeds, webhooks, List.of(), "");
    }

    AppConfig withPublicUrl(String url)
    {
        return new AppConfig(feeds, webhooks, templates, url);
    }

    /** The webhook's body template, or null when it uses the default JSON payload. */
    Template templateFor(Webhook webhook)
    {
        if (webhook.template() == null)
            return null;
        return templates.stream().filter(template -> template.name().equals(webhook.template())).findFirst().orElse(null);
    }

    static AppConfig empty()
    {
        return new AppConfig(List.of(), List.of());
    }

    static AppConfig parse(JsonNode root)
    {
        requireObject(root, "Configuration");
        rejectUnknown(root, Set.of("feeds", "webhooks", "templates", "publicUrl"));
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
        List<Template> templates = new ArrayList<>();
        Set<String> templateNames = new HashSet<>();
        if (root.has("templates"))
        {
            for (JsonNode template : array(root, "templates"))
            {
                Template parsed = template(template);
                if (!templateNames.add(parsed.name()))
                    throw new IllegalArgumentException("Duplicate body template name: " + parsed.name());
                templates.add(parsed);
            }
        }
        List<Webhook> webhooks = new ArrayList<>();
        Set<String> webhookUrls = new HashSet<>();
        for (JsonNode webhook : array(root, "webhooks"))
        {
            requireObject(webhook, "Webhook");
            rejectUnknown(webhook, Set.of("url", "enabled", "feedUrls", "template"));
            String url = url(webhook);
            if (!webhookUrls.add(url))
                throw new IllegalArgumentException("Duplicate webhook URL: " + url);
            JsonNode template = webhook.get("template");
            if (template != null && !template.isNull() && !template.isTextual())
                throw new IllegalArgumentException("Webhook template must be a string");
            String templateName = template == null || template.isNull() ? null : template.textValue().trim();
            if (templateName != null && !templateNames.contains(templateName))
                throw new IllegalArgumentException("Unknown body template for webhook " + url + ": " + templateName);
            webhooks.add(new Webhook(url, enabled(webhook), selectedFeeds(webhook, feedUrls), templateName));
        }
        JsonNode publicUrl = root.get("publicUrl");
        if (publicUrl != null && !publicUrl.isTextual())
            throw new IllegalArgumentException("publicUrl must be a string");
        return new AppConfig(feeds, webhooks, templates, publicUrl == null ? "" : validatePublicUrl(publicUrl.textValue()));
    }

    private static Template template(JsonNode node)
    {
        requireObject(node, "Body template");
        rejectUnknown(node, Set.of("name", "format", "body"));
        JsonNode name = node.get("name");
        if (name == null || !name.isTextual() || name.textValue().isBlank())
            throw new IllegalArgumentException("Every body template needs a name");
        String trimmed = name.textValue().trim();
        if (trimmed.length() > MAX_TEMPLATE_NAME)
            throw new IllegalArgumentException("Body template names are limited to " + MAX_TEMPLATE_NAME + " characters");
        JsonNode format = node.get("format");
        if (format == null || !format.isTextual())
            throw new IllegalArgumentException("Body template \"" + trimmed + "\" needs a format of \"json\" or \"xml\"");
        JsonNode body = node.get("body");
        if (body == null || !body.isTextual())
            throw new IllegalArgumentException("Body template \"" + trimmed + "\" body must be a string");
        if (body.textValue().length() > MAX_TEMPLATE_BODY)
            throw new IllegalArgumentException("Body template \"" + trimmed + "\" exceeds " + MAX_TEMPLATE_BODY + " characters");
        Template template = new Template(trimmed, Format.parse(format.textValue()), body.textValue());
        try
        {
            BodyTemplates.validate(template);
        }
        catch (IllegalArgumentException e)
        {
            throw new IllegalArgumentException("Body template \"" + trimmed + "\": " + e.getMessage(), e);
        }
        return template;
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
            if (webhook.template() != null)
                node.put("template", webhook.template());
        }
        ArrayNode templateNodes = root.putArray("templates");
        for (Template template : templates)
            templateNodes.addObject().put("name", template.name()).put("format", template.format().id()).put("body", template.body());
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
