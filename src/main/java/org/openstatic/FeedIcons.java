package org.openstatic;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import org.eclipse.jetty.client.ContentResponse;
import org.eclipse.jetty.client.HttpClient;
import org.eclipse.jetty.client.InputStreamResponseListener;
import org.eclipse.jetty.client.Request;
import org.eclipse.jetty.client.Response;
import org.eclipse.jetty.http.HttpHeader;

import com.fasterxml.jackson.databind.node.ObjectNode;

final class FeedIcons implements AutoCloseable
{
    static final int MAX_ICON_BYTES = 2 * 1024 * 1024;
    private static final int MAX_PAGE_BYTES = 512 * 1024;
    private static final int MAX_MANIFEST_BYTES = 256 * 1024;
    private static final int MAX_DOWNLOADS = 8;
    private static final long RETRY_MILLIS = TimeUnit.HOURS.toMillis(24);
    private final Path directory;
    private final HttpClient client;
    private final SiteLookup siteLookup;
    private final ExecutorService executor = Executors.newFixedThreadPool(2);
    private final Set<String> pending = ConcurrentHashMap.newKeySet();
    private final Map<String, Long> nextAttempt = new ConcurrentHashMap<>();
    private volatile boolean closed;

    /** Returns the website link declared by a feed, or null. */
    interface SiteLookup
    {
        String siteLink(String feedUrl) throws Exception;
    }

    FeedIcons(Path directory, HttpClient client, SiteLookup siteLookup)
    {
        this.directory = directory;
        this.client = client;
        this.siteLookup = siteLookup;
    }

    private Path iconPath(String feedUrl)
    {
        return directory.resolve(FeedReader.hash(feedUrl) + ".png");
    }

    void ensure(String feedUrl)
    {
        if (!needsIcon(feedUrl) || !pending.add(feedUrl))
            return;
        if (!needsIcon(feedUrl))
        {
            pending.remove(feedUrl);
            return;
        }
        try
        {
            executor.execute(() -> {
                try
                {
                    importIcon(feedUrl);
                    nextAttempt.remove(feedUrl);
                }
                catch (Exception e)
                {
                    if (e instanceof InterruptedException)
                        Thread.currentThread().interrupt();
                    if (!closed)
                    {
                        nextAttempt.put(feedUrl, System.currentTimeMillis() + RETRY_MILLIS);
                        System.err.println("Unable to import feed icon (" + feedUrl + "): "
                            + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
                    }
                }
                finally
                {
                    pending.remove(feedUrl);
                }
            });
        }
        catch (RejectedExecutionException e)
        {
            pending.remove(feedUrl);
            if (!closed)
                throw e;
        }
    }

    private boolean needsIcon(String feedUrl)
    {
        return !closed && !Files.isRegularFile(iconPath(feedUrl), LinkOption.NOFOLLOW_LINKS)
            && System.currentTimeMillis() >= nextAttempt.getOrDefault(feedUrl, 0L);
    }

    /** Returns the icon's path relative to the admin root, or null if it has not been imported. */
    String relativePath(String feedUrl)
    {
        Path icon = iconPath(feedUrl);
        return Files.isRegularFile(icon, LinkOption.NOFOLLOW_LINKS) ? "res/" + icon.getFileName() : null;
    }

    ObjectNode available(List<AppConfig.Feed> feeds)
    {
        ObjectNode result = JsonFiles.JSON.createObjectNode();
        for (AppConfig.Feed feed : feeds)
        {
            String path = relativePath(feed.url());
            if (path != null)
                result.put(feed.url(), path);
        }
        return result;
    }

    private void importIcon(String feedUrl) throws Exception
    {
        URI feed = URI.create(feedUrl);
        Attempt attempt = new Attempt(feedUrl);
        URI site = null;
        try
        {
            String link = siteLookup.siteLink(feedUrl);
            if (link != null && !link.isBlank())
                site = IconDiscovery.httpUri(URI.create(link.trim()));
        }
        catch (InterruptedException e)
        {
            throw e;
        }
        catch (Exception e)
        {
            attempt.failures.add("site link: " + message(e));
        }
        Set<URI> pages = new LinkedHashSet<>();
        if (site != null)
            pages.add(site);
        pages.add(IconDiscovery.httpUri(feed.resolve("/")));
        for (URI page : pages)
        {
            for (IconDiscovery.Candidate candidate : IconDiscovery.rank(discover(page, attempt)))
                if (attempt.tryCandidate(candidate))
                    return;
        }
        Set<URI> favicons = new LinkedHashSet<>(List.of(feed.resolve("favicon.ico"), feed.resolve("/favicon.ico")));
        if (site != null)
            favicons.add(site.resolve("/favicon.ico"));
        for (URI favicon : favicons)
            if (attempt.tryCandidate(new IconDiscovery.Candidate(favicon, null, -1, false, false)))
                return;
        throw new IOException(String.join("; ", attempt.failures));
    }

    /** Reads icon declarations from a page's HTML head and its web app manifest. */
    private List<IconDiscovery.Candidate> discover(URI page, Attempt attempt) throws InterruptedException
    {
        List<IconDiscovery.Candidate> candidates = new ArrayList<>();
        try
        {
            Fetched html = fetch(page, "text/html, application/xhtml+xml;q=0.9, */*;q=0.1", MAX_PAGE_BYTES, true);
            if (html.status() != 200)
                throw new IOException("HTTP " + html.status());
            IconDiscovery.Page parsed = IconDiscovery.fromHtml(html.uri(), html.text());
            candidates.addAll(parsed.icons());
            if (parsed.manifest() != null)
            {
                try
                {
                    Fetched manifest = fetch(parsed.manifest(), "application/manifest+json, application/json;q=0.9, */*;q=0.1",
                        MAX_MANIFEST_BYTES, false);
                    if (manifest.status() != 200)
                        throw new IOException("HTTP " + manifest.status());
                    candidates.addAll(IconDiscovery.fromManifest(manifest.uri(), JsonFiles.JSON.readTree(manifest.body())));
                }
                catch (InterruptedException e)
                {
                    throw e;
                }
                catch (Exception e)
                {
                    attempt.failures.add(parsed.manifest() + ": " + message(e));
                }
            }
        }
        catch (InterruptedException e)
        {
            throw e;
        }
        catch (Exception e)
        {
            attempt.failures.add(page + ": " + message(e));
        }
        return candidates;
    }

    private record Fetched(URI uri, int status, String contentType, byte[] body)
    {
        String text()
        {
            Charset charset = StandardCharsets.UTF_8;
            if (contentType != null)
            {
                for (String parameter : contentType.split(";"))
                {
                    String[] pair = parameter.trim().split("=", 2);
                    if (pair.length == 2 && pair[0].equalsIgnoreCase("charset"))
                    {
                        try
                        {
                            charset = Charset.forName(pair[1].trim().replace("\"", ""));
                        }
                        catch (IllegalArgumentException e)
                        {
                            // Fall back to UTF-8 for unknown charsets.
                        }
                    }
                }
            }
            return new String(body, charset);
        }
    }

    /** Fetches at most {@code limit} bytes, optionally stopping once the HTML head has ended. */
    private Fetched fetch(URI uri, String accept, int limit, boolean stopAfterHead) throws Exception
    {
        Request request = client.newRequest(uri).timeout(15, TimeUnit.SECONDS)
            .headers(headers -> headers.put(HttpHeader.ACCEPT, accept));
        InputStreamResponseListener listener = new InputStreamResponseListener();
        request.send(listener);
        Response response;
        try
        {
            response = listener.get(20, TimeUnit.SECONDS);
        }
        catch (Exception e)
        {
            request.abort(e);
            throw e;
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        try (InputStream input = listener.getInputStream())
        {
            if (response.getStatus() == 200)
            {
                byte[] buffer = new byte[8192];
                String carry = "";
                int read;
                while (body.size() < limit && (read = input.read(buffer, 0, Math.min(buffer.length, limit - body.size()))) != -1)
                {
                    body.write(buffer, 0, read);
                    if (stopAfterHead)
                    {
                        String window = (carry + new String(buffer, 0, read, StandardCharsets.ISO_8859_1)).toLowerCase(Locale.ROOT);
                        if (window.contains("</head") || window.contains("<body"))
                            break;
                        carry = window.substring(Math.max(0, window.length() - 6));
                    }
                }
            }
        }
        return new Fetched(response.getRequest().getURI(), response.getStatus(),
            response.getHeaders().get(HttpHeader.CONTENT_TYPE), body.toByteArray());
    }

    private final class Attempt
    {
        private final String feedUrl;
        private final Set<URI> tried = new HashSet<>();
        private final List<String> failures = new ArrayList<>();
        private int downloads;

        Attempt(String feedUrl)
        {
            this.feedUrl = feedUrl;
        }

        boolean tryCandidate(IconDiscovery.Candidate candidate) throws InterruptedException
        {
            String source = candidate.uri() == null ? "inline icon" : candidate.uri().toString();
            try
            {
                byte[] bytes = candidate.data();
                if (bytes == null)
                {
                    if (!tried.add(candidate.uri()))
                        return false;
                    if (downloads >= MAX_DOWNLOADS)
                    {
                        if (downloads++ == MAX_DOWNLOADS)
                            failures.add("stopped after " + MAX_DOWNLOADS + " icon downloads");
                        return false;
                    }
                    downloads++;
                    ContentResponse response = FeedPoller.send(client.newRequest(candidate.uri())
                        .timeout(10, TimeUnit.SECONDS), MAX_ICON_BYTES);
                    if (response.getStatus() != 200)
                        throw new IOException("HTTP " + response.getStatus());
                    bytes = response.getContent();
                }
                writeIcon(iconPath(feedUrl), IconRaster.decode(bytes));
                return true;
            }
            catch (InterruptedException e)
            {
                throw e;
            }
            catch (Exception e)
            {
                failures.add(source + ": " + message(e));
                return false;
            }
        }
    }

    private static String message(Exception e)
    {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }

    private static void writeIcon(Path target, IconRaster icon) throws IOException
    {
        Path temporary = Files.createTempFile(target.getParent(), ".feed-icon-", ".tmp");
        try
        {
            icon.writePng(temporary);
            try
            {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            }
            catch (AtomicMoveNotSupportedException e)
            {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        }
        finally
        {
            Files.deleteIfExists(temporary);
        }
    }

    @Override
    public void close() throws InterruptedException
    {
        closed = true;
        executor.shutdownNow();
        if (!executor.awaitTermination(15, TimeUnit.SECONDS))
            System.err.println("Feed icon workers did not stop within 15 seconds");
    }
}
