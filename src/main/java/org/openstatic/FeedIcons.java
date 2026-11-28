package org.openstatic;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

import org.eclipse.jetty.client.ContentResponse;
import org.eclipse.jetty.client.HttpClient;

import com.fasterxml.jackson.databind.node.ObjectNode;

final class FeedIcons implements AutoCloseable
{
    private static final int ICON_SIZE = 128;
    private static final int MAX_ICON_BYTES = 2 * 1024 * 1024;
    private static final long RETRY_MILLIS = TimeUnit.HOURS.toMillis(24);
    private record Frame(int index, int penalty, int distance) {}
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
        if (closed || Files.isRegularFile(iconPath(feedUrl), LinkOption.NOFOLLOW_LINKS)
            || System.currentTimeMillis() < nextAttempt.getOrDefault(feedUrl, 0L) || !pending.add(feedUrl))
            return;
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
                writeIcon(iconPath(feedUrl), decode(response.getContent()));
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

    private static BufferedImage decode(byte[] bytes) throws IOException
    {
        try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes)))
        {
            if (input == null)
                throw new IOException("Cannot read icon");
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext())
                throw new IOException("Unsupported icon format");
            ImageReader reader = readers.next();
            try
            {
                reader.setInput(input);
                int count = reader.getNumImages(true);
                if (count < 1 || count > 256)
                    throw new IOException("Invalid icon image count");
                List<Frame> frames = new ArrayList<>();
                for (int i = 0; i < count; i++)
                {
                    try
                    {
                        int width = reader.getWidth(i);
                        int height = reader.getHeight(i);
                        if (!validDimensions(width, height) || !safeEmbeddedPng(bytes, i))
                        {
                            System.err.println("Skipping invalid or oversized icon frame");
                            continue;
                        }
                        int penalty = width < ICON_SIZE || height < ICON_SIZE ? 1 : 0;
                        int distance = Math.abs(width - ICON_SIZE) + Math.abs(height - ICON_SIZE);
                        frames.add(new Frame(i, penalty, distance));
                    }
                    catch (IOException | RuntimeException e)
                    {
                        System.err.println("Skipping invalid icon frame: " + e.getMessage());
                    }
                }
                if (frames.isEmpty())
                    throw new IOException("Icon dimensions are invalid or too large");
                frames.sort(Comparator.comparingInt(Frame::penalty).thenComparingInt(Frame::distance));
                BufferedImage source = null;
                for (Frame frame : frames)
                {
                    try
                    {
                        source = reader.read(frame.index());
                        if (source != null)
                            break;
                    }
                    catch (IOException | RuntimeException e)
                    {
                        System.err.println("Unable to decode icon frame: " + e.getMessage());
                    }
                }
                if (source == null)
                    throw new IOException("Cannot decode icon");
                BufferedImage result = new BufferedImage(ICON_SIZE, ICON_SIZE, BufferedImage.TYPE_INT_ARGB);
                double scale = Math.min((double) ICON_SIZE / source.getWidth(), (double) ICON_SIZE / source.getHeight());
                int width = Math.max(1, (int) Math.round(source.getWidth() * scale));
                int height = Math.max(1, (int) Math.round(source.getHeight() * scale));
                Graphics2D graphics = result.createGraphics();
                try
                {
                    graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                    graphics.drawImage(source, (ICON_SIZE - width) / 2, (ICON_SIZE - height) / 2, width, height, null);
                }
                finally
                {
                    graphics.dispose();
                }
                return result;
            }
            finally
            {
                reader.dispose();
            }
        }
    }

    private static boolean validDimensions(int width, int height)
    {
        return width > 0 && height > 0 && width <= 4096 && height <= 4096 && (long) width * height <= 16_000_000;
    }

    private static boolean safeEmbeddedPng(byte[] bytes, int index)
    {
        if (bytes.length < 6 || bytes[0] != 0 || bytes[1] != 0
            || (bytes[2] != 1 && bytes[2] != 2) || bytes[3] != 0)
            return true;
        int entry = 6 + index * 16;
        if (entry + 16 > bytes.length)
            return false;
        ByteBuffer data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        long length = Integer.toUnsignedLong(data.getInt(entry + 8));
        long offset = Integer.toUnsignedLong(data.getInt(entry + 12));
        if (offset > bytes.length || length > bytes.length - offset)
            return false;
        int start = (int) offset;
        if (length < 8 || data.getLong(start) != 0x0a1a0a0d474e5089L)
            return true;
        if (length < 24)
            return false;
        data.order(ByteOrder.BIG_ENDIAN);
        return data.getInt(start + 8) == 13 && data.getInt(start + 12) == 0x49484452
            && validDimensions(data.getInt(start + 16), data.getInt(start + 20));
    }

    private static void writeIcon(Path target, BufferedImage icon) throws IOException
    {
        Path temporary = Files.createTempFile(target.getParent(), ".feed-icon-", ".tmp");
        try
        {
            if (!ImageIO.write(icon, "png", temporary.toFile()))
                throw new IOException("PNG writer is unavailable");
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
