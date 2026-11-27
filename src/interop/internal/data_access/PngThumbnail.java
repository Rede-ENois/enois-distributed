package internal.data_access;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.CRC32;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;

final class PngThumbnail {
    private static final byte[] SIGNATURE = {(byte) 137, 80, 78, 71, 13, 10, 26, 10};
    private static final int INPUT_LIMIT = 64 * 1024;
    private static final int SOURCE_EDGE = 1024;
    private static final int THUMBNAIL_EDGE = 96;

    private PngThumbnail() {}

    static void validate(byte[] source) {
        BufferedImage image = decode(source);
        image.flush();
    }

    static byte[] render(byte[] source) {
        BufferedImage image = decode(source);
        int width = image.getWidth();
        int height = image.getHeight();
        int edge = Math.max(width, height);
        if (edge > THUMBNAIL_EDGE) {
            width = Math.max(1, width * THUMBNAIL_EDGE / edge);
            height = Math.max(1, height * THUMBNAIL_EDGE / edge);
        }
        BufferedImage thumbnail;
        try {
            thumbnail = downsample(image, width, height);
        } finally {
            image.flush();
        }
        var encoded = new ByteArrayOutputStream();
        try (var output = new MemoryCacheImageOutputStream(encoded)) {
            if (!ImageIO.write(thumbnail, "png", output)) throw invalid();
        } catch (IOException failure) {
            throw invalid();
        } finally {
            thumbnail.flush();
        }
        byte[] result = encoded.toByteArray();
        if (result.length > INPUT_LIMIT) throw invalid();
        return result;
    }

    private static BufferedImage downsample(BufferedImage image, int width, int height) {
        int sourceWidth = image.getWidth();
        int sourceHeight = image.getHeight();
        int[] source = image.getRGB(0, 0, sourceWidth, sourceHeight, null, 0, sourceWidth);
        var thumbnail = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < height; y++) {
            int top = y * sourceHeight / height;
            int bottom = (y + 1) * sourceHeight / height;
            for (int x = 0; x < width; x++) {
                int left = x * sourceWidth / width;
                int right = (x + 1) * sourceWidth / width;
                thumbnail.setRGB(x, y, average(source, sourceWidth, left, right, top, bottom));
            }
        }
        return thumbnail;
    }

    private static int average(int[] source, int width, int left, int right, int top, int bottom) {
        int alpha = 0;
        int red = 0;
        int green = 0;
        int blue = 0;
        for (int y = top; y < bottom; y++) {
            for (int x = left; x < right; x++) {
                int pixel = source[y * width + x];
                int weight = pixel >>> 24;
                alpha += weight;
                red += ((pixel >>> 16) & 255) * weight;
                green += ((pixel >>> 8) & 255) * weight;
                blue += (pixel & 255) * weight;
            }
        }
        int outputAlpha = alpha / ((right - left) * (bottom - top));
        if (outputAlpha == 0) return 0;
        return (outputAlpha << 24) | ((red / alpha) << 16) | ((green / alpha) << 8) | (blue / alpha);
    }

    private static BufferedImage decode(byte[] source) {
        byte[] stripped = stripMetadata(source);
        var readers = ImageIO.getImageReadersByFormatName("png");
        if (!readers.hasNext()) throw invalid();
        var reader = readers.next();
        try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(stripped))) {
            reader.setInput(stream, true, true);
            return reader.read(0);
        } catch (IOException | IllegalArgumentException failure) {
            throw invalid();
        } finally {
            reader.dispose();
        }
    }

    private static byte[] stripMetadata(byte[] source) {
        if (source.length < 45 || source.length > INPUT_LIMIT
                || !Arrays.equals(source, 0, SIGNATURE.length, SIGNATURE, 0, SIGNATURE.length)) throw invalid();
        var bytes = ByteBuffer.wrap(source);
        bytes.position(SIGNATURE.length);
        var clean = new ByteArrayOutputStream(source.length);
        clean.writeBytes(SIGNATURE);
        boolean imageData = false;
        while (bytes.remaining() >= 12) {
            int chunk = bytes.position();
            int length = bytes.getInt();
            if (length < 0 || length > bytes.remaining() - 8) throw invalid();
            int typeOffset = bytes.position();
            String type = new String(source, typeOffset, 4, StandardCharsets.US_ASCII);
            int payload = typeOffset + 4;
            int checksum = payload + length;
            var crc = new CRC32();
            crc.update(source, typeOffset, 4 + length);
            if ((int) crc.getValue() != bytes.getInt(checksum)) throw invalid();
            bytes.position(checksum + 4);
            boolean first = chunk == SIGNATURE.length;
            if (first != type.equals("IHDR")) throw invalid();
            if (first) {
                if (length != 13) throw invalid();
                int width = bytes.getInt(payload);
                int height = bytes.getInt(payload + 4);
                if (width < 1 || height < 1 || width > SOURCE_EDGE || height > SOURCE_EDGE) throw invalid();
            }
            switch (type) {
                case "IHDR", "PLTE", "tRNS" -> clean.write(source, chunk, length + 12);
                case "IDAT" -> {
                    clean.write(source, chunk, length + 12);
                    imageData = true;
                }
                case "IEND" -> {
                    if (!imageData || length != 0 || bytes.hasRemaining()) throw invalid();
                    clean.write(source, chunk, 12);
                    return clean.toByteArray();
                }
                case "acTL", "fcTL", "fdAT" -> throw invalid();
                default -> {
                    if ((source[typeOffset] & 0x20) == 0) throw invalid();
                }
            }
        }
        throw invalid();
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("DATA_INPUT: invalid PNG or thumbnail bounds exceeded");
    }
}
