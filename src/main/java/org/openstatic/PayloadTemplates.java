package org.openstatic;

import java.io.StringReader;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Renders webhook payload templates. {@code {{field}}} is replaced with the entry payload's field, escaped for the
 * template format: JSON string content, XML text/attribute content, or split CDATA inside an XML CDATA section.
 * Dotted paths reach nested values ({@code {{content.0.value}}}); missing or null values render as "".
 */
final class PayloadTemplates
{
    /** Top-level payload fields, in payload order; iconUrl is added at send time. */
    static final List<String> VARIABLES = List.of("feedUrl", "feedTitle", "id", "title", "link", "author",
        "publishedAt", "updatedAt", "summary", "content", "categories", "iconUrl");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{([^{}]*)\\}\\}");
    private static final Pattern PATH = Pattern.compile("[A-Za-z][A-Za-z0-9]*(\\.([A-Za-z][A-Za-z0-9]*|\\d+))*");
    private static final String SAMPLE = "Sample \"quoted\" <b>text</b> & 'more' \\ ]]> \u00e9\n\ttab";

    private PayloadTemplates()
    {
    }

    static String render(AppConfig.Template template, JsonNode payload)
    {
        String body = template.body();
        Matcher matcher = PLACEHOLDER.matcher(body);
        StringBuilder out = new StringBuilder(body.length() + 256);
        int last = 0;
        while (matcher.find())
        {
            out.append(body, last, matcher.start());
            String text = text(resolve(payload, matcher.group(1).trim()));
            if (template.format() == AppConfig.Format.JSON)
                out.append(jsonContent(text));
            else if (insideCdata(body, matcher.start()))
                out.append(xmlChars(text).replace("]]>", "]]]]><![CDATA[>"));
            else
                out.append(xmlContent(text));
            last = matcher.end();
        }
        return out.append(body, last, body.length()).toString();
    }

    /** Rejects unknown variables and templates that do not produce well-formed JSON/XML for any payload. */
    static void validate(AppConfig.Template template)
    {
        String body = template.body();
        if (body.isBlank())
            throw new IllegalArgumentException("the body is empty");
        Matcher matcher = PLACEHOLDER.matcher(body);
        while (matcher.find())
        {
            String path = matcher.group(1).trim();
            if (!PATH.matcher(path).matches() || !VARIABLES.contains(path.split("\\.", 2)[0]))
                throw new IllegalArgumentException("unknown variable {{" + path + "}}; use one of "
                    + String.join(", ", VARIABLES.stream().map(name -> "{{" + name + "}}").toList()));
        }
        if (PLACEHOLDER.matcher(body).replaceAll("").contains("{{"))
            throw new IllegalArgumentException("contains an unclosed or nested {{ placeholder");
        if (template.format() == AppConfig.Format.JSON)
            requireQuotedVariables(body);
        String rendered = render(template, sample());
        if (template.format() == AppConfig.Format.JSON)
        {
            try
            {
                if (JsonFiles.JSON.readTree(rendered) == null)
                    throw new IllegalArgumentException("the body is empty");
            }
            catch (JsonProcessingException e)
            {
                throw new IllegalArgumentException("not valid JSON: " + e.getOriginalMessage(), e);
            }
        }
        else
        {
            try
            {
                FeedReader.secureBuilder().build(new StringReader(rendered));
            }
            catch (Exception e)
            {
                throw new IllegalArgumentException("not well-formed XML: " + e.getMessage(), e);
            }
        }
    }

    /** A payload with every field set to text that needs escaping, for validation and previews. */
    static ObjectNode sample()
    {
        ObjectNode payload = JsonFiles.JSON.createObjectNode();
        for (String name : VARIABLES)
            payload.put(name, SAMPLE);
        payload.putArray("content").addObject().put("type", "text/html").put("value", SAMPLE);
        payload.putArray("categories").add(SAMPLE).add(SAMPLE);
        return payload;
    }

    /** Values are inserted as escaped string content, so each JSON placeholder must sit inside a quoted string. */
    private static void requireQuotedVariables(String body)
    {
        Matcher matcher = PLACEHOLDER.matcher(body);
        boolean inString = false;
        int position = 0;
        while (matcher.find())
        {
            for (; position < matcher.start(); position++)
            {
                char c = body.charAt(position);
                if (inString && c == '\\')
                    position++;
                else if (c == '"')
                    inString = !inString;
            }
            if (!inString)
                throw new IllegalArgumentException("{{" + matcher.group(1).trim()
                    + "}} must be inside a quoted string, for example \"title\": \"{{title}}\"");
            position = matcher.end();
        }
    }

    private static JsonNode resolve(JsonNode payload, String path)
    {
        JsonNode node = payload;
        for (String part : path.split("\\."))
        {
            if (node.isArray() && part.chars().allMatch(Character::isDigit))
                node = part.length() > 9 ? null : node.get(Integer.parseInt(part));
            else
                node = node.get(part);
            if (node == null)
                return null;
        }
        return node;
    }

    /** Scalars as text, arrays of scalars joined with ", ", other structures as compact JSON. */
    private static String text(JsonNode value)
    {
        if (value == null || value.isNull() || value.isMissingNode())
            return "";
        if (value.isValueNode())
            return value.asText();
        if (value.isArray())
        {
            boolean scalars = true;
            for (JsonNode item : value)
                scalars &= item.isValueNode() || item.isNull();
            if (scalars)
            {
                StringBuilder joined = new StringBuilder();
                for (JsonNode item : value)
                {
                    if (!joined.isEmpty())
                        joined.append(", ");
                    joined.append(text(item));
                }
                return joined.toString();
            }
        }
        return value.toString();
    }

    private static String jsonContent(String text)
    {
        try
        {
            String quoted = JsonFiles.JSON.writeValueAsString(text);
            return quoted.substring(1, quoted.length() - 1);
        }
        catch (JsonProcessingException e)
        {
            throw new IllegalStateException(e);
        }
    }

    private static boolean insideCdata(String body, int position)
    {
        String before = body.substring(0, position);
        return before.lastIndexOf("<![CDATA[") > before.lastIndexOf("]]>");
    }

    private static String xmlContent(String text)
    {
        String chars = xmlChars(text);
        StringBuilder out = new StringBuilder(chars.length() + 16);
        for (int i = 0; i < chars.length(); i++)
        {
            char c = chars.charAt(i);
            switch (c)
            {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&apos;");
                default -> out.append(c);
            }
        }
        return out.toString();
    }

    /** Drops characters that XML 1.0 cannot represent, such as most control characters. */
    private static String xmlChars(String text)
    {
        StringBuilder out = new StringBuilder(text.length());
        text.codePoints().forEach(c -> {
            if (c == 0x9 || c == 0xA || c == 0xD || (c >= 0x20 && c <= 0xD7FF) || (c >= 0xE000 && c <= 0xFFFD)
                || (c >= 0x10000 && c <= 0x10FFFF))
                out.appendCodePoint(c);
        });
        return out.toString();
    }
}
