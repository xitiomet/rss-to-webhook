package org.openstatic;

import java.io.IOException;
import java.net.URI;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import org.eclipse.jetty.client.ContentResponse;
import org.eclipse.jetty.client.HttpClient;

import com.fasterxml.jackson.databind.node.ObjectNode;

final class FeedIcons implements AutoCloseable
{
    private static final int MAX_ICON_BYTES = 2 * 1024 * 1024;
    private static final long RETRY_MILLIS = TimeUnit.HOURS.toMillis(24);
    private final Path directory;
    private final HttpClient client;
    private final ExecutorService executor = Executors.newFixedThreadPool(2);
    private final Set<String> pending = ConcurrentHashMap.newKeySet();
    private final Map<String, Long> nextAttempt = new ConcurrentHashMap<>();
    private volatile boolean closed;

    FeedIcons(Path directory, HttpClient client)
    {
        this.directory = directory;
        this.client = client;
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

    ObjectNode available(List<AppConfig.Feed> feeds)
    {
        ObjectNode result = JsonFiles.JSON.createObjectNode();
        for (AppConfig.Feed feed : feeds)
        {
            Path icon = iconPath(feed.url());
            if (Files.isRegularFile(icon, LinkOption.NOFOLLOW_LINKS))
                result.put(feed.url(), "res/" + icon.getFileName());
        }
        return result;
    }

    private void importIcon(String feedUrl) throws Exception
    {
        URI feed = URI.create(feedUrl);
        URI nearby = feed.resolve("favicon.ico");
        URI root = feed.resolve("/favicon.ico");
        List<String> failures = new ArrayList<>();
        for (URI candidate : nearby.equals(root) ? List.of(nearby) : List.of(nearby, root))
        {
            try
            {
                ContentResponse response = FeedPoller.send(client.newRequest(candidate).timeout(10, TimeUnit.SECONDS),
                    MAX_ICON_BYTES);
                if (response.getStatus() != 200)
                    throw new IOException("HTTP " + response.getStatus());
                writeIcon(iconPath(feedUrl), IconRaster.decode(response.getContent()));
                return;
            }
            catch (InterruptedException e)
            {
                throw e;
            }
            catch (Exception e)
            {
                failures.add(candidate + ": " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            }
        }
        throw new IOException(String.join("; ", failures));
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
