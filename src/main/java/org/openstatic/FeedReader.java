package org.openstatic;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

import org.jdom2.input.SAXBuilder;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.rometools.rome.feed.synd.SyndContent;
import com.rometools.rome.feed.synd.SyndEntry;
import com.rometools.rome.feed.synd.SyndFeed;
import com.rometools.rome.io.SyndFeedInput;

final class FeedReader
{
    record Entry(String key, ObjectNode payload) {}

    record Document(String link, List<Entry> entries) {}

    static List<Entry> parse(String url, byte[] xml) throws Exception
    {
        return read(url, xml).entries();
    }

    static Document read(String url, byte[] xml) throws Exception
    {
        SyndFeed feed = readFeed(xml);
        List<Entry> entries = new ArrayList<>();
        for (SyndEntry entry : feed.getEntries())
        {
            ObjectNode payload = JsonFiles.JSON.createObjectNode();
            payload.put("feedUrl", url);
            payload.put("feedTitle", feed.getTitle());
            String id = entry.getUri();
            if (id == null || id.isBlank())
                id = entry.getLink();
            if (id == null || id.isBlank())
            {
                StringBuilder fingerprint = new StringBuilder().append(entry.getTitle()).append('\n')
                    .append(entry.getPublishedDate() == null ? "" : entry.getPublishedDate().toInstant()).append('\n')
                    .append(entry.getDescription() == null ? "" : entry.getDescription().getValue());
                for (SyndContent content : entry.getContents())
                    fingerprint.append('\n').append(content.getValue());
                id = hash(fingerprint.toString());
            }
            payload.put("id", id);
            payload.put("title", entry.getTitle());
            payload.put("link", entry.getLink());
            payload.put("author", entry.getAuthor());
            payload.put("publishedAt", entry.getPublishedDate() == null ? null : entry.getPublishedDate().toInstant().toString());
            payload.put("updatedAt", entry.getUpdatedDate() == null ? null : entry.getUpdatedDate().toInstant().toString());
            payload.put("summary", entry.getDescription() == null ? null : entry.getDescription().getValue());
            ArrayNode contents = payload.putArray("content");
            for (SyndContent content : entry.getContents())
                contents.addObject().put("type", content.getType()).put("value", content.getValue());
            ArrayNode categories = payload.putArray("categories");
            entry.getCategories().forEach(category -> categories.add(category.getName()));
            entries.add(new Entry(hash(id), payload));
        }
        return new Document(feed.getLink(), entries);
    }

    static String title(byte[] xml) throws Exception
    {
        return readFeed(xml).getTitle();
    }


    private static SyndFeed readFeed(byte[] xml) throws Exception
    {
        return new SyndFeedInput().build(secureBuilder().build(new ByteArrayInputStream(xml)));
    }

    /** A parser that rejects DOCTYPEs and never resolves external entities. */
    static SAXBuilder secureBuilder() throws Exception
    {
        SAXBuilder builder = new SAXBuilder();
        builder.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        builder.setFeature("http://xml.org/sax/features/external-general-entities", false);
        builder.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        builder.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        builder.setExpandEntities(false);
        return builder;
    }

    static String hash(String value)
    {
        try
        {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
        }
        catch (NoSuchAlgorithmException e)
        {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
