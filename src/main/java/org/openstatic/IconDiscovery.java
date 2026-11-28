package org.openstatic;

import java.net.URI;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;

/** Finds favicon candidates declared by HTML link/meta tags and web app manifests. */
final class IconDiscovery
{
    static final int TARGET_SIZE = 128;
    private static final int UNKNOWN = -1;
    private static final Set<String> DECODABLE_TYPES = Set.of("image/png", "image/x-icon",
        "image/vnd.microsoft.icon", "image/ico", "image/icon", "image/svg+xml");
    private static final List<String> UNSUPPORTED_EXTENSIONS = List.of(".jpg", ".jpeg", ".gif", ".webp", ".avif", ".bmp");

    /** A declared icon; {@code data} is set for inline data: URIs instead of {@code uri}. */
    record Candidate(URI uri, byte[] data, int size, boolean maskable, boolean vector) {}

    record Page(List<Candidate> icons, URI manifest) {}

    private record Tag(String name, java.util.Map<String, String> attributes) {}

    private IconDiscovery() {}

    static Page fromHtml(URI page, String html)
    {
        URI base = page;
        URI manifest = null;
        List<Candidate> icons = new ArrayList<>();
        boolean baseSet = false;
        for (Tag tag : headTags(html))
        {
            var attributes = tag.attributes();
            if (tag.name().equals("base") && !baseSet && attributes.containsKey("href"))
            {
                URI resolved = resolve(page, attributes.get("href"));
                if (resolved != null && isHttp(resolved))
                    base = resolved;
                baseSet = true;
            }
            else if (tag.name().equals("link") && attributes.containsKey("href"))
            {
                Set<String> rel = Set.of(attributes.getOrDefault("rel", "").toLowerCase(Locale.ROOT).trim().split("\\s+"));
                if (rel.contains("manifest"))
                {
                    if (manifest == null)
                        manifest = httpUri(resolve(base, attributes.get("href")));
                    continue;
                }
                boolean touch = rel.contains("apple-touch-icon") || rel.contains("apple-touch-icon-precomposed");
                if (!touch && !rel.contains("icon"))
                    continue;
                int size = largestSize(attributes.get("sizes"));
                // Apple touch icons without sizes are conventionally 180x180.
                add(icons, base, attributes.get("href"), attributes.get("type"),
                    size == UNKNOWN && touch ? 180 : size, false);
            }
            else if (tag.name().equals("meta")
                && "msapplication-tileimage".equalsIgnoreCase(attributes.getOrDefault("name", ""))
                && attributes.containsKey("content"))
            {
                add(icons, base, attributes.get("content"), null, 144, false);
            }
        }
        return new Page(icons, manifest);
    }

    static List<Candidate> fromManifest(URI manifest, JsonNode root)
    {
        List<Candidate> icons = new ArrayList<>();
        for (JsonNode icon : root.path("icons"))
        {
            if (!icon.path("src").isTextual())
                continue;
            Set<String> purpose = Set.of(icon.path("purpose").asText("any").toLowerCase(Locale.ROOT).trim().split("\\s+"));
            boolean any = purpose.contains("any") || purpose.contains("");
            if (!any && !purpose.contains("maskable"))
                continue;
            add(icons, manifest, icon.get("src").asText(), icon.path("type").asText(null),
                largestSize(icon.path("sizes").asText(null)), !any);
        }
        return icons;
    }

    /**
     * Orders candidates: the smallest raster icon of at least 128px, then SVG icons, then unknown sizes, then the
     * largest smaller icons; maskable icons come last within each group.
     */
    static List<Candidate> rank(List<Candidate> candidates)
    {
        List<Candidate> ranked = new ArrayList<>(candidates);
        ranked.sort(Comparator.comparingInt(IconDiscovery::sizeGroup)
            .thenComparing(Candidate::maskable)
            .thenComparingInt(candidate -> candidate.size() >= TARGET_SIZE ? candidate.size() : -candidate.size()));
        return ranked;
    }

    private static int sizeGroup(Candidate candidate)
    {
        if (candidate.vector())
            return 1;
        return candidate.size() >= TARGET_SIZE ? 0 : candidate.size() == UNKNOWN ? 2 : 3;
    }

    private static void add(List<Candidate> icons, URI base, String href, String type, int size, boolean maskable)
    {
        String value = href.trim();
        if (value.regionMatches(true, 0, "data:", 0, 5))
        {
            byte[] data = dataUri(value);
            if (data != null)
                icons.add(new Candidate(null, data, size, maskable,
                    value.toLowerCase(Locale.ROOT).startsWith("data:image/svg+xml")));
            return;
        }
        String mediaType = type == null ? "" : type.toLowerCase(Locale.ROOT).split(";")[0].trim();
        if (!mediaType.isEmpty() && !DECODABLE_TYPES.contains(mediaType))
            return;
        URI uri = httpUri(resolve(base, value));
        if (uri == null)
            return;
        String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase(Locale.ROOT);
        if (UNSUPPORTED_EXTENSIONS.stream().anyMatch(path::endsWith))
            return;
        icons.add(new Candidate(uri, null, size, maskable,
            mediaType.equals("image/svg+xml") || path.endsWith(".svg") || path.endsWith(".svgz")));
    }

    private static byte[] dataUri(String value)
    {
        int comma = value.indexOf(',');
        if (comma < 0)
            return null;
        String header = value.substring(5, comma).toLowerCase(Locale.ROOT);
        String[] parts = header.split(";");
        String mediaType = parts[0].trim();
        if (!DECODABLE_TYPES.contains(mediaType))
            return null;
        if (!List.of(parts).contains("base64"))
            return mediaType.equals("image/svg+xml") ? percentDecode(value.substring(comma + 1)) : null;
        String encoded = value.substring(comma + 1).replaceAll("\\s+", "");
        // Base64 expands by 4/3; reject inline images larger than the download limit.
        if (encoded.length() > FeedIcons.MAX_ICON_BYTES / 3 * 4 + 4)
            return null;
        try
        {
            return Base64.getDecoder().decode(encoded);
        }
        catch (IllegalArgumentException e)
        {
            return null;
        }
    }

    private static byte[] percentDecode(String text)
    {
        if (text.length() > FeedIcons.MAX_ICON_BYTES)
            return null;
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream(text.length());
        for (int i = 0; i < text.length(); i++)
        {
            char c = text.charAt(i);
            if (c == '%' && i + 2 < text.length())
            {
                try
                {
                    bytes.write(Integer.parseInt(text.substring(i + 1, i + 3), 16));
                    i += 2;
                    continue;
                }
                catch (NumberFormatException e)
                {
                    // Keep a literal percent sign.
                }
            }
            byte[] encoded = String.valueOf(c).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            bytes.write(encoded, 0, encoded.length);
        }
        return bytes.toByteArray();
    }

    static int largestSize(String sizes)
    {
        int largest = UNKNOWN;
        if (sizes == null)
            return largest;
        for (String size : sizes.toLowerCase(Locale.ROOT).trim().split("\\s+"))
        {
            int x = size.indexOf('x');
            if (x <= 0 || x == size.length() - 1)
                continue;
            try
            {
                largest = Math.max(largest, Math.min(Integer.parseInt(size.substring(0, x)),
                    Integer.parseInt(size.substring(x + 1))));
            }
            catch (NumberFormatException e)
            {
                // Ignore malformed or "any" sizes.
            }
        }
        return largest;
    }

    private static URI resolve(URI base, String href)
    {
        try
        {
            return base.resolve(new URI(encode(href.trim())));
        }
        catch (Exception e)
        {
            return null;
        }
    }

    private static String encode(String href)
    {
        StringBuilder result = new StringBuilder(href.length());
        for (char c : href.toCharArray())
        {
            if (c == ' ')
                result.append("%20");
            else if (c > 0x7e || c < 0x20 || "\"<>\\^`{|}".indexOf(c) >= 0)
            {
                for (byte b : String.valueOf(c).getBytes(java.nio.charset.StandardCharsets.UTF_8))
                    result.append('%').append(String.format("%02X", b & 0xff));
            }
            else
                result.append(c);
        }
        return result.toString();
    }

    private static boolean isHttp(URI uri)
    {
        return uri.isAbsolute() && ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
            && uri.getHost() != null && uri.getRawUserInfo() == null;
    }

    static URI httpUri(URI uri)
    {
        if (uri == null || !isHttp(uri))
            return null;
        try
        {
            String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
            return new URI(uri.getScheme() + "://" + uri.getRawAuthority() + path
                + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery())).normalize();
        }
        catch (Exception e)
        {
            return null;
        }
    }

    /** Returns base, link, and meta tags before the body, skipping comments and raw-text elements. */
    private static List<Tag> headTags(String html)
    {
        List<Tag> tags = new ArrayList<>();
        int length = html.length();
        int i = 0;
        while (i < length)
        {
            int open = html.indexOf('<', i);
            if (open < 0 || open + 1 >= length)
                break;
            if (html.startsWith("<!--", open))
            {
                int end = html.indexOf("-->", open + 4);
                i = end < 0 ? length : end + 3;
                continue;
            }
            char first = html.charAt(open + 1);
            if (first == '/')
            {
                int nameEnd = nameEnd(html, open + 2);
                if (html.substring(open + 2, nameEnd).equalsIgnoreCase("head"))
                    break;
                i = Math.max(nameEnd, open + 2);
                continue;
            }
            if (!Character.isLetter(first))
            {
                int end = html.indexOf('>', open + 1);
                i = end < 0 ? length : end + 1;
                continue;
            }
            int nameEnd = nameEnd(html, open + 1);
            String name = html.substring(open + 1, nameEnd).toLowerCase(Locale.ROOT);
            if (name.equals("body"))
                break;
            var attributes = new java.util.HashMap<String, String>();
            i = attributes(html, nameEnd, attributes);
            if (name.equals("link") || name.equals("meta") || name.equals("base"))
                tags.add(new Tag(name, attributes));
            else if (Set.of("script", "style", "template", "textarea", "title", "noscript").contains(name))
            {
                int close = indexOfIgnoreCase(html, "</" + name, i);
                i = close < 0 ? length : close;
            }
        }
        return tags;
    }

    private static int nameEnd(String html, int start)
    {
        int i = start;
        while (i < html.length() && !Character.isWhitespace(html.charAt(i)) && html.charAt(i) != '>' && html.charAt(i) != '/')
            i++;
        return i;
    }

    private static int attributes(String html, int start, java.util.Map<String, String> attributes)
    {
        int length = html.length();
        int i = start;
        while (i < length)
        {
            char c = html.charAt(i);
            if (c == '>')
                return i + 1;
            if (Character.isWhitespace(c) || c == '/')
            {
                i++;
                continue;
            }
            int nameStart = i;
            while (i < length && !Character.isWhitespace(html.charAt(i)) && "=>/".indexOf(html.charAt(i)) < 0)
                i++;
            String name = html.substring(nameStart, i).toLowerCase(Locale.ROOT);
            while (i < length && Character.isWhitespace(html.charAt(i)))
                i++;
            String value = "";
            if (i < length && html.charAt(i) == '=')
            {
                i++;
                while (i < length && Character.isWhitespace(html.charAt(i)))
                    i++;
                if (i < length && (html.charAt(i) == '"' || html.charAt(i) == '\''))
                {
                    char quote = html.charAt(i);
                    int end = html.indexOf(quote, i + 1);
                    if (end < 0)
                        end = length;
                    value = html.substring(i + 1, end);
                    i = Math.min(length, end + 1);
                }
                else
                {
                    int valueStart = i;
                    while (i < length && !Character.isWhitespace(html.charAt(i)) && html.charAt(i) != '>')
                        i++;
                    value = html.substring(valueStart, i);
                }
            }
            if (!name.isEmpty())
                attributes.putIfAbsent(name, decodeEntities(value));
        }
        return length;
    }

    private static int indexOfIgnoreCase(String text, String needle, int from)
    {
        for (int i = from; i <= text.length() - needle.length(); i++)
            if (text.regionMatches(true, i, needle, 0, needle.length()))
                return i;
        return -1;
    }

    private static String decodeEntities(String value)
    {
        if (value.indexOf('&') < 0)
            return value;
        StringBuilder result = new StringBuilder(value.length());
        int i = 0;
        while (i < value.length())
        {
            char c = value.charAt(i);
            int semicolon = c == '&' ? value.indexOf(';', i) : -1;
            if (semicolon > i && semicolon - i <= 10)
            {
                String entity = value.substring(i + 1, semicolon);
                String decoded = switch (entity.toLowerCase(Locale.ROOT))
                {
                    case "amp" -> "&";
                    case "quot" -> "\"";
                    case "apos" -> "'";
                    case "lt" -> "<";
                    case "gt" -> ">";
                    default -> numericEntity(entity);
                };
                if (decoded != null)
                {
                    result.append(decoded);
                    i = semicolon + 1;
                    continue;
                }
            }
            result.append(c);
            i++;
        }
        return result.toString();
    }

    private static String numericEntity(String entity)
    {
        try
        {
            if (entity.startsWith("#x") || entity.startsWith("#X"))
                return Character.toString(Integer.parseInt(entity.substring(2), 16));
            if (entity.startsWith("#"))
                return Character.toString(Integer.parseInt(entity.substring(1)));
        }
        catch (IllegalArgumentException e)
        {
            // Leave malformed entities untouched.
        }
        return null;
    }
}
