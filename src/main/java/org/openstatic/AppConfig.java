package org.openstatic;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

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

    /** A static HTTP header sent with a template's requests. */
    record Header(String name, String value)
    {
    }

    /**
     * A named webhook request: {@code {{field}}} placeholders in the body are filled from the entry payload, and the
     * headers and optional basic authentication credentials are sent as-is. Empty credentials disable basic auth.
     */
    record Template(String name, Format format, String body, List<Header> headers, String username, String password)
    {
        Template
        {
            headers = headers == null ? List.of() : List.copyOf(headers);
            username = username == null ? "" : username;
            password = password == null ? "" : password;
        }

        Template(String name, Format format, String body)
        {
            this(name, format, body, List.of(), "", "");
        }

        boolean basicAuth()
        {
            return !username.isEmpty() || !password.isEmpty();
        }

        /** A Content-Type header overrides the format's media type. */
        String contentType()
        {
            return headers.stream().filter(header -> header.name().equalsIgnoreCase("Content-Type")).map(Header::value)
                .findFirst().orElse(format.contentType);
        }

        /** The Basic Authorization header value, or null without credentials. */
        String authorization()
        {
            if (!basicAuth())
                return null;
            return "Basic " + Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
        }
    }

    static final int MAX_TEMPLATE_HEADERS = 50;
    private static final Pattern HEADER_NAME = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]{1,100}");
    /** Headers managed by the HTTP client or this application. */
    private static final Set<String> RESERVED_HEADERS = Set.of("host", "content-length", "transfer-encoding", "connection",
        "keep-alive", "upgrade", "te", "trailer", "expect", "proxy-connection");

    static final int DEFAULT_INTERVAL = 900;
    record Feed(String url, String name, int intervalSeconds, boolean enabled)
    {
        Feed(String url, int intervalSeconds, boolean enabled)
        {
            this(url, "", intervalSeconds, enabled);
        }
    }

    /** {@code template} names a payload template, or is null for the default JSON payload. */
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

    /** The webhook's payload template, or null when it uses the default JSON payload. */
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
                Template parsed = parseTemplate(template);
                if (!templateNames.add(parsed.name()))
                    throw new IllegalArgumentException("Duplicate payload template name: " + parsed.name());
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
                throw new IllegalArgumentException("Unknown payload template for webhook " + url + ": " + templateName);
            webhooks.add(new Webhook(url, enabled(webhook), selectedFeeds(webhook, feedUrls), templateName));
        }
        JsonNode publicUrl = root.get("publicUrl");
        if (publicUrl != null && !publicUrl.isTextual())
            throw new IllegalArgumentException("publicUrl must be a string");
        return new AppConfig(feeds, webhooks, templates, publicUrl == null ? "" : validatePublicUrl(publicUrl.textValue()));
    }

    static Template parseTemplate(JsonNode node)
    {
        requireObject(node, "Payload template");
        rejectUnknown(node, Set.of("name", "format", "body", "headers", "username", "password"));
        JsonNode name = node.get("name");
        if (name == null || !name.isTextual() || name.textValue().isBlank())
            throw new IllegalArgumentException("Every payload template needs a name");
        String trimmed = name.textValue().trim();
        if (trimmed.length() > MAX_TEMPLATE_NAME)
            throw new IllegalArgumentException("Payload template names are limited to " + MAX_TEMPLATE_NAME + " characters");
        String prefix = "Payload template \"" + trimmed + "\": ";
        JsonNode format = node.get("format");
        if (format == null || !format.isTextual())
            throw new IllegalArgumentException(prefix + "needs a format of \"json\" or \"xml\"");
        JsonNode body = node.get("body");
        if (body == null || !body.isTextual())
            throw new IllegalArgumentException(prefix + "body must be a string");
        if (body.textValue().length() > MAX_TEMPLATE_BODY)
            throw new IllegalArgumentException(prefix + "body exceeds " + MAX_TEMPLATE_BODY + " characters");
        try
        {
            String username = credential(node, "username");
            String password = credential(node, "password");
            if (username.contains(":"))
                throw new IllegalArgumentException("basic auth usernames cannot contain \":\"");
            List<Header> headers = headers(node.get("headers"), !username.isEmpty() || !password.isEmpty());
            Template template = new Template(trimmed, Format.parse(format.textValue()), body.textValue(), headers, username, password);
            PayloadTemplates.validate(template);
            return template;
        }
        catch (IllegalArgumentException e)
        {
            throw new IllegalArgumentException(prefix + e.getMessage(), e);
        }
    }

    private static List<Header> headers(JsonNode node, boolean basicAuth)
    {
        if (node == null)
            return List.of();
        if (!node.isArray())
            throw new IllegalArgumentException("headers must be an array");
        if (node.size() > MAX_TEMPLATE_HEADERS)
            throw new IllegalArgumentException("headers are limited to " + MAX_TEMPLATE_HEADERS);
        List<Header> headers = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (JsonNode header : node)
        {
            requireObject(header, "Header");
            rejectUnknown(header, Set.of("name", "value"));
            if (!header.path("name").isTextual() || !header.path("value").isTextual())
                throw new IllegalArgumentException("each header needs a name and value string");
            String name = header.get("name").textValue().trim();
            String value = header.get("value").textValue().trim();
            String lower = name.toLowerCase(Locale.ROOT);
            if (!HEADER_NAME.matcher(name).matches())
                throw new IllegalArgumentException("invalid header name \"" + name + "\"");
            if (RESERVED_HEADERS.contains(lower) || lower.startsWith("x-rss-"))
                throw new IllegalArgumentException("the " + name + " header is set automatically");
            if (basicAuth && lower.equals("authorization"))
                throw new IllegalArgumentException("use either basic auth or an Authorization header, not both");
            if (!names.add(lower))
                throw new IllegalArgumentException("duplicate header " + name);
            if (value.isEmpty() || value.length() > 4096 || value.chars().anyMatch(c -> (c < 0x20 && c != '\t') || c == 0x7f))
                throw new IllegalArgumentException("the " + name + " header needs a single-line value of at most 4096 characters");
            headers.add(new Header(name, value));
        }
        return headers;
    }

    private static String credential(JsonNode node, String field)
    {
        JsonNode value = node.get(field);
        if (value == null || value.isNull())
            return "";
        if (!value.isTextual())
            throw new IllegalArgumentException(field + " must be a string");
        String text = value.textValue();
        if (text.length() > 1024 || text.chars().anyMatch(c -> c < 0x20 || c == 0x7f))
            throw new IllegalArgumentException("basic auth " + field + " must be a single line of at most 1024 characters");
        return text;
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
        {
            ObjectNode node = templateNodes.addObject().put("name", template.name()).put("format", template.format().id())
                .put("body", template.body());
            if (!template.headers().isEmpty())
            {
                ArrayNode headers = node.putArray("headers");
                template.headers().forEach(header -> headers.addObject().put("name", header.name()).put("value", header.value()));
            }
            if (!template.username().isEmpty())
                node.put("username", template.username());
            if (!template.password().isEmpty())
                node.put("password", template.password());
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
