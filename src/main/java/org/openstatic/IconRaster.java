package org.openstatic;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

import ar.com.hjg.pngj.ImageInfo;
import ar.com.hjg.pngj.ImageLineInt;
import ar.com.hjg.pngj.PngReader;
import ar.com.hjg.pngj.PngWriter;
import ar.com.hjg.pngj.PngjException;
import ar.com.hjg.pngj.chunks.PngChunkPLTE;
import ar.com.hjg.pngj.chunks.PngChunkTRNS;

record IconRaster(int width, int height, int[] pixels)
{
    private static final int ICON_SIZE = 128;
    private static final int MAX_SVG_BYTES = 4 * 1024 * 1024;
    private record Frame(int offset, int length, int width, int height, boolean png) {}

    static IconRaster decode(byte[] bytes) throws IOException
    {
        if (isPng(bytes, 0, bytes.length))
            return readPng(bytes);
        if (bytes.length >= 6 && bytes[0] == 0 && bytes[1] == 0
            && (bytes[2] == 1 || bytes[2] == 2) && bytes[3] == 0)
            return readIcon(bytes);
        byte[] document = bytes.length >= 2 && (bytes[0] & 0xff) == 0x1f && (bytes[1] & 0xff) == 0x8b ? gunzip(bytes) : bytes;
        if (SvgRenderer.looksLikeSvg(document))
            return SvgRenderer.render(document, ICON_SIZE);
        throw new IOException("Unsupported favicon format; expected ICO, PNG, or SVG");
    }

    private static byte[] gunzip(byte[] bytes) throws IOException
    {
        try (var input = new java.util.zip.GZIPInputStream(new ByteArrayInputStream(bytes)))
        {
            byte[] result = input.readNBytes(MAX_SVG_BYTES + 1);
            if (result.length > MAX_SVG_BYTES)
                throw new IOException("Compressed SVG is too large");
            return result;
        }
    }

    private static IconRaster readIcon(byte[] bytes) throws IOException
    {
        ByteBuffer data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int count = Short.toUnsignedInt(data.getShort(4));
        if (count < 1 || count > 256 || 6 + count * 16 > bytes.length)
            throw new IOException("Invalid icon image count");
        List<Frame> frames = new ArrayList<>();
        for (int i = 0; i < count; i++)
        {
            int entry = 6 + i * 16;
            long length = Integer.toUnsignedLong(data.getInt(entry + 8));
            long offset = Integer.toUnsignedLong(data.getInt(entry + 12));
            if (offset > bytes.length || length > bytes.length - offset || length < 16)
            {
                System.err.println("Skipping invalid icon frame");
                continue;
            }
            int start = (int) offset;
            boolean png = isPng(bytes, start, (int) length);
            int width;
            int height;
            if (png)
            {
                ByteBuffer header = data.duplicate().order(ByteOrder.BIG_ENDIAN);
                if (length < 24 || header.getInt(start + 8) != 13 || header.getInt(start + 12) != 0x49484452)
                {
                    System.err.println("Skipping invalid PNG icon frame");
                    continue;
                }
                width = header.getInt(start + 16);
                height = header.getInt(start + 20);
            }
            else
            {
                int headerSize = data.getInt(start);
                if (headerSize == 12 && length >= 12)
                {
                    width = Short.toUnsignedInt(data.getShort(start + 4));
                    int bitmapHeight = Short.toUnsignedInt(data.getShort(start + 6));
                    height = bitmapHeight % 2 == 0 ? bitmapHeight / 2 : 0;
                }
                else if (List.of(40, 52, 56, 108, 124).contains(headerSize) && headerSize <= length)
                {
                    width = data.getInt(start + 4);
                    int bitmapHeight = data.getInt(start + 8);
                    height = bitmapHeight > 0 && bitmapHeight % 2 == 0 ? bitmapHeight / 2 : 0;
                }
                else
                {
                    System.err.println("Skipping unsupported bitmap icon frame");
                    continue;
                }
            }
            if (!validDimensions(width, height))
            {
                System.err.println("Skipping invalid or oversized icon frame");
                continue;
            }
            frames.add(new Frame(start, (int) length, width, height, png));
        }
        frames.sort(Comparator
            .comparingInt((Frame frame) -> frame.width() < ICON_SIZE || frame.height() < ICON_SIZE ? 1 : 0)
            .thenComparingInt(frame -> Math.abs(frame.width() - ICON_SIZE) + Math.abs(frame.height() - ICON_SIZE)));
        for (Frame frame : frames)
        {
            try
            {
                return frame.png()
                    ? readPng(Arrays.copyOfRange(bytes, frame.offset(), frame.offset() + frame.length()))
                    : readBitmap(data, frame);
            }
            catch (IOException | RuntimeException e)
            {
                System.err.println("Unable to decode icon frame: " + e.getMessage());
            }
        }
        throw new IOException("Cannot decode icon");
    }

    private static boolean isPng(byte[] bytes, int offset, int length)
    {
        return length >= 8 && ByteBuffer.wrap(bytes).getLong(offset) == 0x89504e470d0a1a0aL;
    }

    private static IconRaster readPng(byte[] bytes) throws IOException
    {
        if (bytes.length < 24)
            throw new IOException("Incomplete PNG header");
        ByteBuffer header = ByteBuffer.wrap(bytes);
        int width = header.getInt(16);
        int height = header.getInt(20);
        if (header.getInt(8) != 13 || header.getInt(12) != 0x49484452 || !validDimensions(width, height))
            throw new IOException("PNG dimensions are invalid or too large");
        PngReader reader = null;
        try
        {
            reader = new PngReader(new ByteArrayInputStream(bytes));
            reader.setMaxTotalBytesRead(bytes.length);
            reader.setMaxBytesMetadata(bytes.length);
            reader.setChunksToSkip("iCCP", "zTXt", "iTXt");
            ImageInfo info = reader.imgInfo;
            PngChunkPLTE palette = reader.getMetadata().getPLTE();
            PngChunkTRNS transparency = reader.getMetadata().getTRNS();
            int[] paletteAlpha = info.indexed && transparency != null ? transparency.getPalletteAlpha() : null;
            int[] transparentRgb = !info.indexed && !info.greyscale && transparency != null ? transparency.getRGB() : null;
            int[] pixels = new int[width * height];
            int maxSample = (1 << info.bitDepth) - 1;
            for (int y = 0; y < height; y++)
            {
                int[] row = ((ImageLineInt) reader.readRow(y)).getScanline();
                for (int x = 0; x < width; x++)
                {
                    int sample = x * info.channels;
                    int color;
                    int alpha;
                    if (info.indexed)
                    {
                        int index = row[sample];
                        if (palette == null || index >= palette.getNentries())
                            throw new IOException("Invalid PNG palette index");
                        color = palette.getEntry(index);
                        alpha = paletteAlpha != null && index < paletteAlpha.length ? paletteAlpha[index] : 255;
                    }
                    else if (info.greyscale)
                    {
                        int gray = row[sample] * 255 / maxSample;
                        color = gray << 16 | gray << 8 | gray;
                        alpha = info.alpha ? row[sample + 1] * 255 / maxSample
                            : transparency != null && row[sample] == transparency.getGray() ? 0 : 255;
                    }
                    else
                    {
                        int red = row[sample];
                        int green = row[sample + 1];
                        int blue = row[sample + 2];
                        color = red * 255 / maxSample << 16 | green * 255 / maxSample << 8 | blue * 255 / maxSample;
                        alpha = info.alpha ? row[sample + 3] * 255 / maxSample
                            : transparentRgb != null && red == transparentRgb[0] && green == transparentRgb[1]
                                && blue == transparentRgb[2] ? 0 : 255;
                    }
                    pixels[y * width + x] = alpha << 24 | color;
                }
            }
            reader.end();
            return new IconRaster(width, height, pixels);
        }
        catch (PngjException e)
        {
            throw new IOException("Invalid PNG icon: " + e.getMessage(), e);
        }
        finally
        {
            if (reader != null)
                reader.close();
        }
    }

    private static IconRaster readBitmap(ByteBuffer data, Frame frame) throws IOException
    {
        int start = frame.offset();
        int end = start + frame.length();
        int headerSize = data.getInt(start);
        boolean core = headerSize == 12;
        int bits = Short.toUnsignedInt(data.getShort(start + (core ? 10 : 14)));
        int planes = Short.toUnsignedInt(data.getShort(start + (core ? 8 : 12)));
        int compression = core ? 0 : data.getInt(start + 16);
        long colorsUsed = core ? 0 : Integer.toUnsignedLong(data.getInt(start + 32));
        if (planes != 1 || !List.of(1, 4, 8, 16, 24, 32).contains(bits)
            || (compression != 0 && compression != 3 && compression != 6) || colorsUsed > 256)
            throw new IOException("Unsupported bitmap icon format");
        if ((compression == 3 || compression == 6) && bits != 16 && bits != 32)
            throw new IOException("Invalid bitmap channel masks");

        int position = start + headerSize;
        int redMask = bits == 16 ? 0x7c00 : 0x00ff0000;
        int greenMask = bits == 16 ? 0x03e0 : 0x0000ff00;
        int blueMask = bits == 16 ? 0x001f : 0x000000ff;
        int alphaMask = bits == 32 && compression == 0 ? 0xff000000 : 0;
        if (compression == 3 || compression == 6)
        {
            if (headerSize == 52 && compression == 6)
                throw new IOException("Incomplete bitmap alpha mask");
            int maskPosition = headerSize >= 52 ? start + 40 : position;
            int maskCount = compression == 6 || headerSize >= 56 ? 4 : 3;
            if (maskPosition > end - maskCount * 4)
                throw new IOException("Incomplete bitmap channel masks");
            redMask = data.getInt(maskPosition);
            greenMask = data.getInt(maskPosition + 4);
            blueMask = data.getInt(maskPosition + 8);
            alphaMask = maskCount == 4 ? data.getInt(maskPosition + 12) : 0;
            if (headerSize < 52)
                position += maskCount * 4;
            if (!validMasks(redMask, greenMask, blueMask, alphaMask, bits))
                throw new IOException("Invalid bitmap channel masks");
        }
        int colors = colorsUsed != 0 ? (int) colorsUsed : bits <= 8 ? 1 << bits : 0;
        int paletteEntrySize = core ? 3 : 4;
        if (position > end - colors * paletteEntrySize)
            throw new IOException("Incomplete bitmap palette");
        int[] palette = new int[colors];
        for (int i = 0; i < colors; i++)
        {
            int blue = Byte.toUnsignedInt(data.get(position++));
            int green = Byte.toUnsignedInt(data.get(position++));
            int red = Byte.toUnsignedInt(data.get(position++));
            if (!core)
                position++;
            palette[i] = red << 16 | green << 8 | blue;
        }

        int width = frame.width();
        int height = frame.height();
        long rowSize = ((long) width * bits + 31) / 32 * 4;
        long bitmapEnd = position + rowSize * height;
        if (bitmapEnd > end)
            throw new IOException("Incomplete bitmap pixels");
        int[] pixels = new int[width * height];
        boolean anyAlpha = false;
        for (int y = 0; y < height; y++)
        {
            int row = position + (int) rowSize * (height - 1 - y);
            for (int x = 0; x < width; x++)
            {
                int color;
                int alpha = 255;
                if (bits <= 8)
                {
                    int value = Byte.toUnsignedInt(data.get(row + x * bits / 8));
                    int index = bits == 8 ? value : value >> (8 - bits - x * bits % 8) & (1 << bits) - 1;
                    if (index >= palette.length)
                        throw new IOException("Invalid bitmap palette index");
                    color = palette[index];
                }
                else if (bits == 24)
                {
                    int p = row + x * 3;
                    color = Byte.toUnsignedInt(data.get(p + 2)) << 16 | Byte.toUnsignedInt(data.get(p + 1)) << 8
                        | Byte.toUnsignedInt(data.get(p));
                }
                else
                {
                    int value = bits == 16 ? Short.toUnsignedInt(data.getShort(row + x * 2)) : data.getInt(row + x * 4);
                    color = component(value, redMask) << 16 | component(value, greenMask) << 8 | component(value, blueMask);
                    if (alphaMask != 0)
                        alpha = component(value, alphaMask);
                }
                anyAlpha |= alphaMask != 0 && alpha != 0;
                pixels[y * width + x] = alpha << 24 | color;
            }
        }
        if (alphaMask == 0 || !anyAlpha)
        {
            int maskRowSize = (int) (((long) width + 31) / 32 * 4);
            boolean hasMask = bitmapEnd + (long) maskRowSize * height <= end;
            if (!hasMask && bits < 32)
                throw new IOException("Incomplete bitmap transparency mask");
            for (int y = 0; y < height; y++)
            {
                int row = (int) bitmapEnd + maskRowSize * (height - 1 - y);
                for (int x = 0; x < width; x++)
                {
                    boolean transparent = hasMask && (data.get(row + x / 8) & (0x80 >> x % 8)) != 0;
                    pixels[y * width + x] = (transparent ? 0 : 0xff000000) | pixels[y * width + x] & 0x00ffffff;
                }
            }
        }
        return new IconRaster(width, height, pixels);
    }

    private static boolean validMasks(int red, int green, int blue, int alpha, int bits)
    {
        long allowed = bits == 32 ? 0xffffffffL : (1L << bits) - 1;
        long r = Integer.toUnsignedLong(red);
        long g = Integer.toUnsignedLong(green);
        long b = Integer.toUnsignedLong(blue);
        long a = Integer.toUnsignedLong(alpha);
        return contiguous(r) && contiguous(g) && contiguous(b) && (a == 0 || contiguous(a))
            && ((r | g | b | a) & ~allowed) == 0 && (r & g) == 0 && (r & b) == 0
            && (g & b) == 0 && (a & (r | g | b)) == 0;
    }

    private static boolean contiguous(long mask)
    {
        if (mask == 0)
            return false;
        long normalized = mask >>> Long.numberOfTrailingZeros(mask);
        return (normalized & (normalized + 1)) == 0;
    }

    private static int component(int pixel, int mask)
    {
        long unsignedMask = Integer.toUnsignedLong(mask);
        int shift = Long.numberOfTrailingZeros(unsignedMask);
        long max = unsignedMask >>> shift;
        long value = (Integer.toUnsignedLong(pixel) & unsignedMask) >>> shift;
        return (int) ((value * 255 + max / 2) / max);
    }

    private static boolean validDimensions(int width, int height)
    {
        return width > 0 && height > 0 && width <= 4096 && height <= 4096 && (long) width * height <= 16_000_000;
    }

    void writePng(Path path) throws IOException
    {
        double scale = Math.min((double) ICON_SIZE / width, (double) ICON_SIZE / height);
        int scaledWidth = Math.max(1, (int) Math.round(width * scale));
        int scaledHeight = Math.max(1, (int) Math.round(height * scale));
        int left = (ICON_SIZE - scaledWidth) / 2;
        int top = (ICON_SIZE - scaledHeight) / 2;
        int[] result = new int[ICON_SIZE * ICON_SIZE];
        for (int y = 0; y < scaledHeight; y++)
        {
            double sourceY = Math.max(0, Math.min(height - 1, (y + 0.5) * height / scaledHeight - 0.5));
            int y0 = (int) sourceY;
            int y1 = Math.min(y0 + 1, height - 1);
            for (int x = 0; x < scaledWidth; x++)
            {
                double sourceX = Math.max(0, Math.min(width - 1, (x + 0.5) * width / scaledWidth - 0.5));
                int x0 = (int) sourceX;
                int x1 = Math.min(x0 + 1, width - 1);
                result[(top + y) * ICON_SIZE + left + x] = interpolate(
                    pixels[y0 * width + x0], pixels[y0 * width + x1], pixels[y1 * width + x0],
                    pixels[y1 * width + x1], sourceX - x0, sourceY - y0);
            }
        }
        try (OutputStream output = Files.newOutputStream(path))
        {
            PngWriter writer = new PngWriter(output, new ImageInfo(ICON_SIZE, ICON_SIZE, 8, true));
            try
            {
                int[] row = new int[ICON_SIZE * 4];
                for (int y = 0; y < ICON_SIZE; y++)
                {
                    for (int x = 0; x < ICON_SIZE; x++)
                    {
                        int pixel = result[y * ICON_SIZE + x];
                        row[x * 4] = pixel >> 16 & 255;
                        row[x * 4 + 1] = pixel >> 8 & 255;
                        row[x * 4 + 2] = pixel & 255;
                        row[x * 4 + 3] = pixel >>> 24;
                    }
                    writer.writeRowInt(row);
                }
                writer.end();
            }
            finally
            {
                writer.close();
            }
        }
        catch (PngjException e)
        {
            throw new IOException("Cannot write PNG icon: " + e.getMessage(), e);
        }
    }

    private static int interpolate(int a, int b, int c, int d, double x, double y)
    {
        double wa = (1 - x) * (1 - y) * (a >>> 24);
        double wb = x * (1 - y) * (b >>> 24);
        double wc = (1 - x) * y * (c >>> 24);
        double wd = x * y * (d >>> 24);
        double alpha = wa + wb + wc + wd;
        if (alpha == 0)
            return 0;
        int red = (int) Math.round((wa * (a >> 16 & 255) + wb * (b >> 16 & 255)
            + wc * (c >> 16 & 255) + wd * (d >> 16 & 255)) / alpha);
        int green = (int) Math.round((wa * (a >> 8 & 255) + wb * (b >> 8 & 255)
            + wc * (c >> 8 & 255) + wd * (d >> 8 & 255)) / alpha);
        int blue = (int) Math.round((wa * (a & 255) + wb * (b & 255)
            + wc * (c & 255) + wd * (d & 255)) / alpha);
        return (int) Math.round(alpha) << 24 | red << 16 | green << 8 | blue;
    }
}
