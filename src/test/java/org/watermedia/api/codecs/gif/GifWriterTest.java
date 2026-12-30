package org.watermedia.api.codecs.gif;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.Encoding;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.IFrame;
import org.watermedia.api.codecs.ImageData;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.MediaMetadata;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.Resampler;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.api.codecs.common.gif.ColorTable;
import org.watermedia.api.codecs.common.gif.GraphicExtension;
import org.watermedia.api.codecs.common.gif.ImageDescriptor;
import org.watermedia.api.codecs.common.gif.ScreenDescriptor;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.test.support.PictureReader;
import org.watermedia.test.support.Recorded;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the house-made GIF writer by decoding what it writes: exact palettes in every accepted layout, one-bit
 * transparency including pixels that turn transparent, quantized gradients with and without dithering, delays, loop
 * counts, cropped frames, the same file as recorded, metadata, conversions and the contract of
 * {@link GifEncoder} and {@link GifMuxer}.
 */
@DisplayName("GIF writer")
public class GifWriterTest {
    private static final Recorded RECORDED = new Recorded("gif-writer.txt");
    private static final int FPS = 25;
    private static final long FRAME_MS = 1_000L / FPS;

    // UTILITY
    // ENCODES THE FRAMES AT THEIR TIMES, OR ONE AFTER ANOTHER WITHOUT THEM, AND COMPARES THE FILE WITH THE RECORDED ONE
    private static byte[] encode(final int width, final int height, final PixelFormat format, final int quality, final int repeat, final long[] timesMs, final byte[]... frames) throws IOException {
        return encode(width, height, FPS, format, quality, repeat, timesMs, frames);
    }

    private static byte[] encode(final int width, final int height, final int fps, final PixelFormat format, final int quality, final int repeat, final long[] timesMs, final byte[]... frames) throws IOException {
        final Frame[] pictures = new Frame[frames.length];
        for (int f = 0; f < frames.length; f++) pictures[f] = timesMs == null ? Frame.of(ByteBuffer.wrap(frames[f]), width, height, format) : at(frames[f], width, height, format, timesMs[f], 0L);
        final byte[] gif = write(width, height, fps, Encoding.DEFAULT.quality(quality).repeat(repeat), pictures);
        RECORDED.same(width + "x" + height + " " + fps + " fps " + format + " quality " + quality + " plays " + repeat + " times " + Arrays.toString(timesMs) + " pixels " + Recorded.hash(Arrays.stream(frames).map(ByteBuffer::wrap).map(Recorded::hash).toList()),
                List.of(gif.length + " bytes " + Recorded.hash(ByteBuffer.wrap(gif))));
        return gif;
    }

    // ENCODES THE PICTURES THROUGH THE ENCODER AND THE MUXER
    private static byte[] write(final int width, final int height, final float fps, final Encoding encoding, final IFrame... pictures) throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final GifMuxer muxer = new GifMuxer(out, encoding);
        try (final GifEncoder encoder = new GifEncoder(MediaInfo.Track.video(0, Codec.GIF, width, height, fps), encoding)) {
            muxer.begin(List.of(encoder.track()));
            for (int f = 0; f <= pictures.length; f++) {
                encoder.frame(f < pictures.length ? pictures[f] : null);
                for (Packet packet; (packet = encoder.packet()) != null; packet.close()) muxer.write(0, packet);
            }
        }
        muxer.finish();
        return out.toByteArray();
    }

    private static Frame at(final byte[] pixels, final int width, final int height, final PixelFormat format, final long timeMs, final long durationMs) {
        return new Frame(ByteBuffer.wrap(pixels), width, height, format, 8, Colorimetry.SRGB, timeMs, durationMs);
    }

    // DECODES THE GIF AND MATCHES EVERY COMPOSED FRAME AGAINST ITS SOURCE, THRESHOLDED TO ONE-BIT ALPHA
    private static ImageData assertComposition(final byte[] gif, final PixelFormat format, final byte[]... frames) throws IOException {
        final ImageData image = CodecsAPI.decode(gif);
        assertEquals(frames.length, image.frames().size(), "frame count");
        for (int f = 0; f < frames.length; f++) assertArrayEquals(argb(frames[f], format), pixels(image, f), "frame " + f);
        return image;
    }

    // TIMESTAMPS OF count FRAMES AT THE TEST RATE
    private static long[] steps(final int count) {
        final long[] pts = new long[count];
        for (int f = 0; f < count; f++) pts[f] = f * FRAME_MS;
        return pts;
    }

    // A TILED PICTURE OF 48 COLORS WITH A 10x8 PATCH MOVING EACH FRAME; ON ODD FRAMES THE PATCH IS TRANSPARENT WHEN THE
    // LAYOUT HAS ALPHA, AND EVERY ALPHA AND HIDDEN COLOR VARIES SO ONLY THE THRESHOLD DECIDES WHAT SHOWS
    private static byte[] picture(final int width, final int height, final PixelFormat format, final int frame) {
        final int channels = format.texelBytes(0, 8);
        final byte[] bytes = new byte[width * height * channels];
        for (int y = 0, p = 0; y < height; y++) {
            for (int x = 0; x < width; x++, p += channels) {
                final boolean patch = x >= frame * 4 % width && x < frame * 4 % width + 10 && y >= frame * 3 % height && y < frame * 3 % height + 8;
                final int k = patch ? 40 + frame % 8 : (x / 5 * 7 + y / 3 * 13) % 40;
                final int r = k * 37 & 0xFF, g = k * 91 & 0xFF, b = k * 53 & 0xFF;
                final boolean hidden = patch && (frame & 1) == 1;
                switch (format) {
                    case RGBA, BGRA -> {
                        bytes[p] = (byte) (format == PixelFormat.RGBA ? r : b);
                        bytes[p + 1] = (byte) g;
                        bytes[p + 2] = (byte) (format == PixelFormat.RGBA ? b : r);
                        bytes[p + 3] = (byte) (hidden ? (x + y) % 128 : 128 + (x * 7 + y) % 128);
                    }
                    case RGB -> {
                        bytes[p] = (byte) r;
                        bytes[p + 1] = (byte) g;
                        bytes[p + 2] = (byte) b;
                    }
                    default -> bytes[p] = (byte) (k * 6);
                }
            }
        }
        return bytes;
    }

    // BGRA BYTES OF A BACKGROUND WITH A 6x6 SQUARE AT (x, y); A ZERO COLOR IS TRANSPARENT AND CARRIES A STRAY COLOR AND
    // ALPHA BELOW 128 THAT THE ENCODER MUST IGNORE
    private static byte[] scene(final int width, final int height, final int background, final int square, final int x, final int y) {
        final ByteBuffer bytes = ByteBuffer.allocate(width * height * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int py = 0; py < height; py++) {
            for (int px = 0; px < width; px++) {
                final int color = px >= x && px < x + 6 && py >= y && py < y + 6 ? square : background;
                bytes.putInt(color != 0 ? color : (px * 0x01_03_05 + py * 0x07_0B_0D) & 0x7F_FF_FF_FF);
            }
        }
        return bytes.array();
    }

    // THE ARGB A DECODER SHOWS FOR A SOURCE FRAME: ALPHA BELOW 128 IS TRANSPARENT BLACK, ANYTHING ELSE IS OPAQUE
    private static int[] argb(final byte[] frame, final PixelFormat format) {
        final int channels = format.texelBytes(0, 8);
        final int[] pixels = new int[frame.length / channels];
        for (int i = 0, p = 0; i < pixels.length; i++, p += channels) {
            pixels[i] = switch (format) {
                case RGBA -> (frame[p + 3] & 0xFF) < 128 ? 0 : 0xFF000000 | (frame[p] & 0xFF) << 16 | (frame[p + 1] & 0xFF) << 8 | frame[p + 2] & 0xFF;
                case BGRA -> (frame[p + 3] & 0xFF) < 128 ? 0 : 0xFF000000 | (frame[p + 2] & 0xFF) << 16 | (frame[p + 1] & 0xFF) << 8 | frame[p] & 0xFF;
                case RGB -> 0xFF000000 | (frame[p] & 0xFF) << 16 | (frame[p + 1] & 0xFF) << 8 | frame[p + 2] & 0xFF;
                default -> 0xFF000000 | (frame[p] & 0xFF) * 0x01_01_01;
            };
        }
        return pixels;
    }

    // DECODED BGRA READ AS LITTLE-ENDIAN INTS, WHICH IS ARGB
    private static int[] pixels(final ImageData image, final int frame) {
        final int[] pixels = new int[image.width() * image.height()];
        image.frames().get(frame).pixels().duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(pixels);
        return pixels;
    }

    // MEAN AND MAX CHANNEL ERROR, THEN THE MEAN ERROR OF THE 8x8 BLOCK AVERAGES THAT DITHERING PRESERVES
    private static double[] error(final int[] expected, final int[] actual, final int width) {
        long total = 0L;
        int max = 0;
        for (int i = 0; i < expected.length; i++) {
            for (int shift = 0; shift < 24; shift += 8) {
                final int diff = Math.abs((expected[i] >> shift & 0xFF) - (actual[i] >> shift & 0xFF));
                total += diff;
                max = Math.max(max, diff);
            }
        }
        final int height = expected.length / width;
        double blocks = 0.0;
        int count = 0;
        for (int by = 0; by + 8 <= height; by += 8) {
            for (int bx = 0; bx + 8 <= width; bx += 8, count++) {
                for (int shift = 0; shift < 24; shift += 8) {
                    long sum = 0L;
                    for (int y = by; y < by + 8; y++)
                        for (int x = bx; x < bx + 8; x++) sum += (expected[y * width + x] >> shift & 0xFF) - (actual[y * width + x] >> shift & 0xFF);
                    blocks += Math.abs(sum / 64.0);
                }
            }
        }
        return new double[] { (double) total / (expected.length * 3), max, blocks / (count * 3) };
    }

    // WALKS THE BLOCK STREAM AND RETURNS EVERY IMAGE WITH THE GRAPHIC CONTROL EXTENSION BEFORE IT
    private static List<Image> images(final byte[] gif) throws CodecException {
        final ByteBuffer buffer = ByteBuffer.wrap(gif);
        buffer.position(6);
        final ScreenDescriptor screen = ScreenDescriptor.read(buffer);
        if (screen.globalColorTableFlag()) ColorTable.read(screen.globalColorCount(), buffer);
        final List<Image> images = new ArrayList<>();
        GraphicExtension control = null;
        while (true) {
            final int introducer = buffer.get() & 0xFF;
            if (introducer == 0x3B) return images;
            if (introducer == 0x2C) {
                final ImageDescriptor descriptor = ImageDescriptor.read(buffer);
                if (descriptor.localColorTableFlag()) ColorTable.read(descriptor.localColorCount(), buffer);
                // SKIPS THE LZW MINIMUM CODE SIZE, THEN THE SUB-BLOCK CHAIN AND ITS TERMINATOR
                buffer.get();
                for (int size = buffer.get() & 0xFF; size > 0; size = buffer.get() & 0xFF) buffer.position(buffer.position() + size);
                images.add(new Image(descriptor, control));
                control = null;
                continue;
            }
            assertEquals(0x21, introducer, "only extensions sit between images");
            if ((buffer.get() & 0xFF) == GraphicExtension.GCE_LABEL) control = GraphicExtension.read(buffer);
            else for (int size = buffer.get() & 0xFF; size > 0; size = buffer.get() & 0xFF) buffer.position(buffer.position() + size);
        }
    }

    // NESTED TYPES
    @Nested
    @DisplayName("Exact palettes")
    class Exact {

        @ParameterizedTest(name = "{displayName}: {0}")
        @EnumSource(value = PixelFormat.class, names = { "RGBA", "BGRA", "RGB", "GRAY" })
        @DisplayName("Frames of at most 256 colors round-trip pixel-exact")
        void roundTrip(final PixelFormat format) throws IOException {
            final byte[][] frames = new byte[6][];
            for (int f = 0; f < frames.length; f++) frames[f] = picture(41, 29, format, f);
            assertComposition(encode(41, 29, format, Encoding.DEFAULT_QUALITY, 0, steps(frames.length), frames), format, frames);
        }

        @Test
        @DisplayName("Exactly 256 opaque colors keep an exact palette")
        void fullPalette() throws IOException {
            final byte[] gray = new byte[256];
            for (int i = 0; i < gray.length; i++) gray[i] = (byte) (i * 167); // 167 IS ODD, SO EVERY BYTE VALUE SHOWS UP ONCE
            final byte[] gif = encode(16, 16, PixelFormat.GRAY, Encoding.DEFAULT_QUALITY, 0, steps(1), gray);
            assertComposition(gif, PixelFormat.GRAY, gray);
            assertEquals(7, images(gif).get(0).descriptor().localColorTableSize(), "256 colors take the full 8-bit table");
        }

        @Test
        @DisplayName("Noise of 256 colors crosses many LZW table resets and still round-trips, also through the JDK decoder")
        void noise() throws IOException {
            final Random random = new Random(7);
            final byte[] first = new byte[256 * 192 * 3];
            final int[] colors = new int[256];
            for (int i = 0; i < colors.length; i++) colors[i] = i * 0x01_0F_3B & 0xFF_FF_FF;
            for (int p = 0; p < first.length; p += 3) {
                final int c = colors[random.nextInt(colors.length)];
                first[p] = (byte) (c >> 16);
                first[p + 1] = (byte) (c >> 8);
                first[p + 2] = (byte) c;
            }
            // THE SECOND FRAME SHIFTS A RUN OF 20000 PIXELS ONE PLACE LEFT
            final byte[] second = first.clone();
            System.arraycopy(first, 30_003, second, 30_000, 60_000);
            final byte[] gif = encode(256, 192, PixelFormat.RGB, Encoding.DEFAULT_QUALITY, 0, steps(2), first, second);
            assertComposition(gif, PixelFormat.RGB, first, second);

            final BufferedImage image = ImageIO.read(new ByteArrayInputStream(gif));
            assertArrayEquals(argb(first, PixelFormat.RGB), image.getRGB(0, 0, 256, 192, null, 0, 256), "the JDK decoder reads the same first frame");
        }
    }

    @Nested
    @DisplayName("Transparency")
    class Transparency {

        @Test
        @DisplayName("Alpha below 128 is transparent and the rest is opaque")
        void threshold() throws IOException {
            final byte[] frame = new byte[4 * 4 * 4];
            final int[] alphas = { 0, 1, 127, 128, 129, 200, 254, 255 };
            for (int i = 0; i < 16; i++) {
                frame[i * 4] = (byte) (i * 16);
                frame[i * 4 + 1] = (byte) (255 - i * 16);
                frame[i * 4 + 2] = (byte) (i * 7);
                frame[i * 4 + 3] = (byte) alphas[i % alphas.length];
            }
            final int[] decoded = pixels(CodecsAPI.decode(encode(4, 4, PixelFormat.RGBA, Encoding.DEFAULT_QUALITY, 0, steps(1), frame)), 0);
            for (int i = 0; i < 16; i++) {
                final int expected = alphas[i % alphas.length] < 128 ? 0 : 0xFF000000 | (i * 16) << 16 | (255 - i * 16) << 8 | i * 7;
                assertEquals(expected, decoded[i], "pixel " + i);
            }
        }

        @Test
        @DisplayName("Opaque pixels that turn transparent are cleared instead of showing the previous frame")
        void turnsTransparent() throws IOException {
            final byte[][] frames = {
                    scene(24, 16, 0xFF2040A0, 0xFFE0E000, 4, 4), // OPAQUE BACKGROUND, YELLOW SQUARE
                    scene(24, 16, 0xFF2040A0, 0, 10, 6),         // A TRANSPARENT HOLE WHERE THE BACKGROUND WAS
                    scene(24, 16, 0, 0xFFE0E000, 14, 2),         // ONLY THE SQUARE, SOMEWHERE ELSE
                    scene(24, 16, 0, 0, 0, 0),                   // NOTHING AT ALL
                    scene(24, 16, 0, 0xFF00C000, 2, 8)           // A GREEN SQUARE OVER NOTHING
            };
            final byte[] gif = encode(24, 16, PixelFormat.BGRA, Encoding.DEFAULT_QUALITY, 0, steps(frames.length), frames);
            assertComposition(gif, PixelFormat.BGRA, frames);
            final BufferedImage image = ImageIO.read(new ByteArrayInputStream(gif));
            assertArrayEquals(argb(frames[0], PixelFormat.BGRA), image.getRGB(0, 0, 24, 16, null, 0, 24), "the JDK decoder reads a two-color frame");

            // EVERY FRAME FOLLOWED BY PIXELS TURNING TRANSPARENT RESTORES ITS AREA TO TRANSPARENT, THE LAST ONE IS KEPT
            final List<Image> images = images(gif);
            for (final int f: new int[] { 0, 1, 2 }) {
                assertEquals(2, images.get(f).control().disposalMethod(), "frame " + f + " must clear");
                assertTrue(images.get(f).control().transparentColorFlag(), "frame " + f + " clears to transparent");
            }
            assertEquals(1, images.get(3).control().disposalMethod(), "frame 3 is kept, no pixel turns transparent after it");
            assertEquals(1, images.get(4).control().disposalMethod(), "the last frame is kept");
        }

        @Test
        @DisplayName("A sprite moving over transparency is drawn as small cropped frames")
        void movingSprite() throws IOException {
            final byte[][] frames = new byte[8][];
            for (int f = 0; f < frames.length; f++) frames[f] = scene(64, 32, 0, 0xFFFF8000, 3 + f * 5, 2 + f);
            final byte[] gif = encode(64, 32, PixelFormat.BGRA, Encoding.DEFAULT_QUALITY, 0, steps(frames.length), frames);
            assertComposition(gif, PixelFormat.BGRA, frames);
            final List<Image> images = images(gif);
            for (int f = 1; f < images.size(); f++) {
                final ImageDescriptor descriptor = images.get(f).descriptor();
                assertEquals(6, descriptor.width(), "frame " + f + " redraws only the sprite");
                assertEquals(6, descriptor.height(), "frame " + f + " redraws only the sprite");
            }
        }
    }

    @Nested
    @DisplayName("Quantization")
    class Quantization {

        @Test
        @DisplayName("A photo-like gradient above 256 colors stays within a bounded error, also when cropped, and dithering from quality 50 keeps local averages closer")
        void gradient() throws IOException {
            // SMOOTH WAVES THAT CROSS THE HISTOGRAM BINS AT ODD PLACES, LIKE A PHOTO AND UNLIKE A GRID-ALIGNED RAMP; THE
            // SECOND FRAME SHIFTS THEM INSIDE A 40x30 WINDOW, SO ONLY THAT WINDOW IS QUANTIZED AGAIN
            final byte[][] frames = new byte[2][128 * 128 * 3];
            for (int f = 0; f < frames.length; f++) {
                for (int y = 0, p = 0; y < 128; y++) {
                    for (int x = 0; x < 128; x++, p += 3) {
                        final double phase = f == 1 && x >= 48 && x < 88 && y >= 56 && y < 86 ? 2.0 : 0.0;
                        frames[f][p] = (byte) (128 + 100 * Math.sin(x / 11.0 + y / 23.0 + phase));
                        frames[f][p + 1] = (byte) (128 + 100 * Math.cos(y / 13.0 - x / 29.0 + phase));
                        frames[f][p + 2] = (byte) (128 + 90 * Math.sin((x + y) / 17.0 + phase));
                    }
                }
            }
            final byte[] plain = encode(128, 128, PixelFormat.RGB, Encoding.DEFAULT_QUALITY - 1, 0, steps(2), frames);
            final byte[] dithered = encode(128, 128, PixelFormat.RGB, Encoding.DEFAULT_QUALITY, 0, steps(2), frames);
            final List<Image> images = images(plain);
            assertEquals(7, images.get(0).descriptor().localColorTableSize(), "a lossy frame uses the whole table");
            final ImageDescriptor window = images.get(1).descriptor();
            assertArrayEquals(new int[] { 48, 56, 40, 30 }, new int[] { window.left(), window.top(), window.width(), window.height() }, "only the shifted window is quantized again");

            final ImageData flatImage = CodecsAPI.decode(plain);
            final ImageData noisyImage = CodecsAPI.decode(dithered);
            for (int f = 0; f < frames.length; f++) {
                final int[] expected = argb(frames[f], PixelFormat.RGB);
                final double[] flat = error(expected, pixels(flatImage, f), 128);
                final double[] noisy = error(expected, pixels(noisyImage, f), 128);
                assertTrue(flat[0] < 8.0 && flat[1] <= 40, "frame " + f + " undithered mean " + flat[0] + ", max " + flat[1]);
                assertTrue(noisy[0] < 10.0 && noisy[1] <= 64, "frame " + f + " dithered mean " + noisy[0] + ", max " + noisy[1]);
                assertTrue(noisy[2] < flat[2], "frame " + f + " dithered block error " + noisy[2] + " against " + flat[2]);
            }
            assertFalse(Arrays.equals(pixels(flatImage, 0), pixels(noisyImage, 0)), "quality 50 dithers and quality 49 does not");

            final BufferedImage image = ImageIO.read(new ByteArrayInputStream(dithered));
            assertArrayEquals(pixels(noisyImage, 0), image.getRGB(0, 0, 128, 128, null, 0, 128), "the JDK decoder reads the same pixels");
        }

        @Test
        @DisplayName("256 opaque colors next to transparency quantize to 255 and keep the transparent pixels exact")
        void fullPaletteWithTransparency() throws IOException {
            final byte[] frame = new byte[32 * 16 * 4];
            for (int i = 0; i < 32 * 16; i++) {
                frame[i * 4] = (byte) (i % 256);
                frame[i * 4 + 1] = (byte) (i % 256);
                frame[i * 4 + 2] = (byte) (i % 256);
                frame[i * 4 + 3] = (byte) (i < 256 ? 255 : 0);
            }
            final int[] decoded = pixels(CodecsAPI.decode(encode(32, 16, PixelFormat.RGBA, 0, 0, steps(1), frame)), 0);
            for (int i = 0; i < 32 * 16; i++) {
                if (i >= 256) {
                    assertEquals(0, decoded[i], "pixel " + i + " stays transparent");
                    continue;
                }
                assertEquals(0xFF, decoded[i] >>> 24, "pixel " + i + " stays opaque");
                assertTrue(Math.abs((decoded[i] & 0xFF) - i) <= 8, "pixel " + i + " drifted to " + (decoded[i] & 0xFF));
            }
        }
    }

    @Nested
    @DisplayName("Timing and looping")
    class Timing {

        @Test
        @DisplayName("Delays round to centiseconds carrying the remainder, so the total length holds")
        void carriedRemainder() throws IOException {
            final byte[][] frames = new byte[31][];
            for (int f = 0; f < frames.length; f++) frames[f] = picture(8, 8, PixelFormat.RGB, f);
            final ImageData image = CodecsAPI.decode(encode(8, 8, 30, PixelFormat.RGB, Encoding.DEFAULT_QUALITY, 0, null, frames));
            for (final long delay: PictureReader.delays(image)) assertTrue(delay == 30L || delay == 40L, "delay " + delay);
            // 31 FRAMES OF 1/30 S, THE LAST ONE LASTING 1 / fps AS WELL
            assertTrue(Math.abs(image.durationMs() - 31_000L / 30) <= 5L, "duration " + image.durationMs());
        }

        @Test
        @DisplayName("Frames shorter than 20 ms play 20 ms, not the 100 ms readers give to 0 and 1 cs, and the last lasts 1 / fps")
        void shortFrames() throws IOException {
            final byte[][] frames = { picture(8, 8, PixelFormat.RGB, 0), picture(8, 8, PixelFormat.RGB, 1), picture(8, 8, PixelFormat.RGB, 2) };
            final ImageData image = CodecsAPI.decode(encode(8, 8, PixelFormat.RGB, Encoding.DEFAULT_QUALITY, 0, new long[] { 0L, 4L, 8L }, frames));
            assertArrayEquals(new long[] { 20L, 20L, 1_000L / FPS }, PictureReader.delays(image), "delays in ms");
        }

        @ParameterizedTest(name = "repeat {0}")
        @ValueSource(ints = { 0, 1, 3, 65_536 })
        @DisplayName("The NETSCAPE loop round-trips the play count, and a single play writes none")
        void repeat(final int repeat) throws IOException {
            final byte[][] frames = { picture(8, 8, PixelFormat.GRAY, 0), picture(8, 8, PixelFormat.GRAY, 1) };
            final byte[] gif = encode(8, 8, PixelFormat.GRAY, Encoding.DEFAULT_QUALITY, repeat, steps(2), frames);
            try (final PictureReader reader = PictureReader.open(ByteBuffer.wrap(gif))) {
                assertEquals(repeat, reader.repeat(), "the play count reads back");
                // NETSCAPE STORES THE LOOPS AFTER THE FIRST PLAY, 0 STILL MEANING FOREVER
                if (repeat == 1) assertNull(reader.metadata().value(MediaMetadata.METAKEY_LOOP_COUNT), "a single play writes no NETSCAPE loop");
                else assertEquals(Math.max(0, repeat - 1), reader.metadata().value(MediaMetadata.METAKEY_LOOP_COUNT), "the NETSCAPE loop counts the plays after the first");
            }
        }

        @Test
        @DisplayName("A single frame is a still image without a loop or a delay")
        void still() throws IOException {
            final byte[] gif = encode(8, 8, PixelFormat.GRAY, Encoding.DEFAULT_QUALITY, 0, steps(1), picture(8, 8, PixelFormat.GRAY, 0));
            try (final PictureReader reader = PictureReader.open(ByteBuffer.wrap(gif))) {
                assertEquals(1, reader.repeat(), "a still image plays once");
                assertNull(reader.metadata().value(MediaMetadata.METAKEY_LOOP_COUNT), "a still image writes no NETSCAPE loop");
            }
            assertEquals(0, images(gif).get(0).control().delayTime(), "a still image has no delay");
        }
    }

    @Nested
    @DisplayName("Cropping")
    class Cropping {

        @Test
        @DisplayName("Identical frames shrink to a single pixel")
        void identical() throws IOException {
            final byte[] frame = picture(64, 48, PixelFormat.RGBA, 0);
            final byte[] gif = encode(64, 48, PixelFormat.RGBA, Encoding.DEFAULT_QUALITY, 0, steps(4), frame, frame, frame, frame);
            assertComposition(gif, PixelFormat.RGBA, frame, frame, frame, frame);
            final List<Image> images = images(gif);
            for (int f = 1; f < images.size(); f++) {
                assertEquals(1, images.get(f).descriptor().width(), "frame " + f + " redraws one pixel");
                assertEquals(1, images.get(f).descriptor().height(), "frame " + f + " redraws one pixel");
            }
        }

        @Test
        @DisplayName("An unchanged frame followed by a vanishing sprite clears only the sprite, not an area grown from its placeholder pixel")
        void unchangedThenCleared() throws IOException {
            final byte[] sprite = scene(64, 32, 0, 0xFF3080FF, 40, 20);
            final byte[] empty = scene(64, 32, 0, 0, 0, 0);
            final byte[] gif = encode(64, 32, PixelFormat.BGRA, Encoding.DEFAULT_QUALITY, 0, steps(3), sprite, sprite, empty);
            assertComposition(gif, PixelFormat.BGRA, sprite, sprite, empty);
            final List<Image> images = images(gif);
            final ImageDescriptor cleared = images.get(1).descriptor();
            assertArrayEquals(new int[] { 40, 20, 6, 6 }, new int[] { cleared.left(), cleared.top(), cleared.width(), cleared.height() }, "the unchanged frame covers only the sprite");
            assertEquals(2, images.get(1).control().disposalMethod(), "the unchanged frame clears the sprite once shown");
            assertEquals(1, images.get(2).descriptor().width(), "nothing is left to draw once the sprite is cleared");
        }

        @Test
        @DisplayName("A changed frame is cropped to the bounding box of what changed")
        void boundingBox() throws IOException {
            final byte[] first = picture(40, 30, PixelFormat.RGB, 0);
            final byte[] second = first.clone();
            for (int y = 11; y <= 13; y++) for (int x = 20; x <= 24; x++) second[(y * 40 + x) * 3] ^= 0x55;
            final byte[] gif = encode(40, 30, PixelFormat.RGB, Encoding.DEFAULT_QUALITY, 0, steps(2), first, second);
            assertComposition(gif, PixelFormat.RGB, first, second);
            final ImageDescriptor descriptor = images(gif).get(1).descriptor();
            assertArrayEquals(new int[] { 20, 11, 5, 3 }, new int[] { descriptor.left(), descriptor.top(), descriptor.width(), descriptor.height() }, "the second frame covers the 5x3 change");
        }
    }

    @Nested
    @DisplayName("Packets")
    class Packets {

        @Test
        @DisplayName("A 60 fps animation plays at the 20 ms floor of GIF, while its packets keep their exact times")
        void sixtyFps() throws IOException {
            final byte[][] frames = new byte[120][];
            for (int f = 0; f < frames.length; f++) frames[f] = picture(8, 8, PixelFormat.RGBA, f);
            final byte[] gif = encode(8, 8, 60, PixelFormat.RGBA, Encoding.DEFAULT_QUALITY, 0, null, frames);
            for (final Image image: images(gif)) assertEquals(2, image.control().delayTime(), "delay in hundredths");
            try (final GifEncoder encoder = new GifEncoder(MediaInfo.Track.video(0, Codec.GIF, 8, 8, 60f), null)) {
                for (final byte[] frame: frames) encoder.frame(Frame.of(ByteBuffer.wrap(frame), 8, 8, PixelFormat.RGBA));
                encoder.frame(null);
                encoder.frame(null);
                long end = 0L;
                for (int f = 0; f < frames.length; f++) {
                    final Packet packet = encoder.packet();
                    assertSame(encoder.track(), packet.track(), "track of packet " + f);
                    assertEquals(Math.round(f * 1_000 / 60.0), packet.timeMs(), "time of packet " + f);
                    assertEquals(end, packet.timeMs(), "packet " + f + " follows the one before");
                    assertEquals(f == 0, packet.key(), "only the first packet stands alone");
                    end += packet.durationMs();
                }
                assertEquals(2_000L, end, "two seconds");
                assertNull(encoder.packet(), "nothing is left");
            }
        }

        @Test
        @DisplayName("The last picture lasts its own duration, and the others until the next one")
        void lastDuration() throws IOException {
            final byte[] gif = write(8, 8, FPS, Encoding.DEFAULT, at(picture(8, 8, PixelFormat.RGB, 0), 8, 8, PixelFormat.RGB, 0L, 900L), at(picture(8, 8, PixelFormat.RGB, 1), 8, 8, PixelFormat.RGB, 60L, 250L));
            assertArrayEquals(new long[] { 60L, 250L }, PictureReader.delays(CodecsAPI.decode(gif)), "delays in ms");
        }

        @Test
        @DisplayName("Pictures of mixed sizes, layouts and homes go in one file, read during the call")
        void mixed() throws IOException {
            final byte[] rgba = picture(16, 12, PixelFormat.RGBA, 0), rgb = picture(16, 12, PixelFormat.RGB, 1), gray = picture(16, 12, PixelFormat.GRAY, 2);
            final Frame large = Frame.of(ByteBuffer.wrap(scene(32, 24, 0xFF2040A0, 0, 8, 8)), 32, 24, PixelFormat.BGRA);
            final byte[] scaled = new byte[16 * 12 * 4];
            try (final Resampler resampler = Resampler.frames(PixelFormat.RGBA, 16, 12)) { resampler.frame(large).pixels().get(scaled); }
            final ByteBuffer shared = ByteBuffer.allocateDirect(rgba.length + 5).position(5);
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            final GifMuxer muxer = new GifMuxer(out, null);
            try (final GifEncoder encoder = new GifEncoder(MediaInfo.Track.video(0, Codec.GIF, 16, 12, FPS), null)) {
                muxer.begin(List.of(encoder.track()));
                shared.put(5, rgba);
                encoder.frame(new Remote(Frame.of(shared, 16, 12, PixelFormat.RGBA)));
                shared.put(5, new byte[rgba.length]);
                encoder.frame(Frame.of(ByteBuffer.wrap(rgb), 16, 12, PixelFormat.RGB));
                encoder.frame(Frame.of(ByteBuffer.wrap(gray), 16, 12, PixelFormat.GRAY));
                encoder.frame(large);
                encoder.frame(null);
                for (Packet packet; (packet = encoder.packet()) != null;) muxer.write(0, packet);
            }
            muxer.finish();
            assertEquals(5, shared.position(), "the buffer stays where it was");
            final ImageData image = CodecsAPI.decode(out.toByteArray());
            assertArrayEquals(argb(rgba, PixelFormat.RGBA), pixels(image, 0), "RGBA outside RAM");
            assertArrayEquals(argb(rgb, PixelFormat.RGB), pixels(image, 1), "RGB");
            assertArrayEquals(argb(gray, PixelFormat.GRAY), pixels(image, 2), "GRAY");
            assertArrayEquals(argb(scaled, PixelFormat.RGBA), pixels(image, 3), "BGRA of twice the size");
        }
    }

    @Nested
    @DisplayName("Metadata")
    class Metadata {

        @Test
        @DisplayName("Every text goes as a comment and reads back, in a still image and in an animation")
        void comments() throws IOException {
            final String comment = "x".repeat(700);
            final MediaMetadata metadata = new MediaMetadata().title("Canción").author("Ana").author("Luis").description("Two\nlines").copyright("© 2026")
                    .software("WaterMedia").creationTime("2026-12-30").comment(comment).comment("second");
            for (int count = 1; count <= 2; count++) {
                final Frame[] pictures = new Frame[count];
                for (int f = 0; f < count; f++) pictures[f] = Frame.of(ByteBuffer.wrap(picture(8, 8, PixelFormat.RGB, f)), 8, 8, PixelFormat.RGB);
                final byte[] gif = write(8, 8, FPS, Encoding.DEFAULT.metadata(metadata).repeat(3), pictures);
                try (final PictureReader reader = PictureReader.open(ByteBuffer.wrap(gif))) {
                    assertEquals(count, reader.frameCount(), "the pictures survive");
                    assertEquals(count == 1 ? 1 : 3, reader.repeat(), "and the plays");
                    assertEquals(List.of("Title: Canción", "Author: Ana", "Author: Luis", "Description: Two\nlines", "Copyright: © 2026", "Creation Time: 2026-12-30", "Software: WaterMedia", comment, "second"), reader.metadata().comments());
                }
            }
        }

        @Test
        @DisplayName("A text out of Latin-1 goes in UTF-8")
        void unicode() throws IOException {
            final byte[] gif = write(8, 8, FPS, Encoding.DEFAULT.metadata(new MediaMetadata().comment("水")), Frame.of(ByteBuffer.wrap(picture(8, 8, PixelFormat.RGB, 0)), 8, 8, PixelFormat.RGB));
            assertArrayEquals(new byte[] { 0x21, (byte) 0xFE, 3, (byte) 0xE6, (byte) 0xB0, (byte) 0xB4, 0 }, Arrays.copyOfRange(gif, 13, 20), "the comment follows the logical screen");
        }
    }

    @Nested
    @DisplayName("Contract")
    class Contract {

        @Test
        @DisplayName("Sizes over the limits of the reader, empty ones and more than 65536 plays are refused")
        void refusedSize() {
            assertThrows(IllegalArgumentException.class, () -> encoder(16_385, 1, Encoding.DEFAULT), "a width of 16385 is refused");
            assertThrows(IllegalArgumentException.class, () -> encoder(1, 16_385, Encoding.DEFAULT), "a height of 16385 is refused");
            assertThrows(IllegalArgumentException.class, () -> encoder(8_193, 8_192, Encoding.DEFAULT), "over 64 megapixels is refused");
            assertThrows(IllegalArgumentException.class, () -> encoder(0, 8, Encoding.DEFAULT), "no width is refused");
            assertThrows(IllegalArgumentException.class, () -> encoder(8, 8, Encoding.DEFAULT.repeat(65_537)), "65537 plays are refused");
            assertThrows(IllegalArgumentException.class, () -> new GifMuxer(null, null), "a null stream is refused");
            assertDoesNotThrow(() -> encoder(16_384, 1, Encoding.DEFAULT.repeat(65_536)), "a side of 16384 is taken");
        }

        @Test
        @DisplayName("An animation takes the 4096 pictures its reader does and refuses the next one")
        void frameLimit() throws IOException {
            final IFrame[] pictures = new IFrame[4_097];
            for (int i = 0; i < pictures.length; i++) pictures[i] = Frame.of(ByteBuffer.wrap(new byte[] { (byte) i }), 1, 1, PixelFormat.GRAY);
            assertThrows(CodecException.class, () -> write(1, 1, FPS, Encoding.DEFAULT, pictures), "4097 pictures");
            assertEquals(4_096, CodecsAPI.decode(ByteBuffer.wrap(write(1, 1, FPS, Encoding.DEFAULT, Arrays.copyOf(pictures, 4_096)))).frames().size());
        }

        @Test
        @DisplayName("A lossless encode is refused and transparency is kept")
        void settings() {
            assertThrows(UnsupportedFormatException.class, () -> encoder(8, 8, Encoding.DEFAULT.lossless(true)), "256 colors are not lossless");
            assertDoesNotThrow(() -> encoder(8, 8, Encoding.DEFAULT.alpha(true)), "one bit of alpha is transparency");
        }

        @Test
        @DisplayName("Finishing without pictures throws IllegalStateException and writes nothing, and dropping closes the stream")
        void noFrames() throws IOException {
            final CountingStream out = new CountingStream();
            final GifMuxer muxer = new GifMuxer(out, null);
            assertThrows(IllegalStateException.class, muxer::finish, "finishing without pictures throws");
            muxer.discard();
            assertEquals(1, out.closes, "dropping closes the stream");
            assertEquals(0, out.size(), "nothing is written");
            final CountingStream base = new CountingStream();
            assertThrows(IllegalStateException.class, new GifMuxer(base, null)::close, "closing without data throws");
            assertEquals(1, base.closes, "the failed close still closes the stream");
        }

        @Test
        @DisplayName("Copies and packets of anyone else are refused, and finishing closes the stream once")
        void foreignPackets() throws IOException {
            final CountingStream out = new CountingStream();
            final GifMuxer muxer = new GifMuxer(out, null);
            final GifEncoder encoder = encoder(8, 8, Encoding.DEFAULT);
            assertThrows(IllegalArgumentException.class, () -> muxer.track(encoder.track()), "copy");
            muxer.begin(List.of(encoder.track()));
            assertThrows(IllegalArgumentException.class, () -> muxer.write(0, new Packet(encoder.track(), ByteBuffer.allocate(4), 0L, 0L, true)), "foreign packet");
            encoder.frame(at(picture(8, 8, PixelFormat.RGB, 0), 8, 8, PixelFormat.RGB, 0L, 0L));
            encoder.frame(null);
            muxer.write(0, encoder.packet());
            muxer.finish();
            assertEquals(1, out.closes, "the stream closes once");
            assertComposition(out.toByteArray(), PixelFormat.RGB, picture(8, 8, PixelFormat.RGB, 0));
        }

        @Test
        @DisplayName("A picture refused by its time leaves the file as it was, and none is taken after the drain")
        void refusedTime() throws IOException {
            final byte[] first = picture(8, 8, PixelFormat.RGB, 0), second = picture(8, 8, PixelFormat.RGB, 1);
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            final GifMuxer muxer = new GifMuxer(out, null);
            final GifEncoder encoder = encoder(8, 8, Encoding.DEFAULT);
            muxer.begin(List.of(encoder.track()));
            encoder.frame(at(first, 8, 8, PixelFormat.RGB, 100L, 0L));
            assertThrows(IllegalArgumentException.class, () -> encoder.frame(at(second, 8, 8, PixelFormat.RGB, 100L, 0L)), "the same time again");
            encoder.frame(at(second, 8, 8, PixelFormat.RGB, 150L, 0L));
            encoder.frame(null);
            assertThrows(IllegalStateException.class, () -> encoder.frame(at(second, 8, 8, PixelFormat.RGB, 300L, 0L)), "after the drain");
            for (Packet packet; (packet = encoder.packet()) != null;) muxer.write(0, packet);
            muxer.finish();
            encoder.close();
            assertDoesNotThrow(encoder::close, "a second close does nothing");
            assertThrows(IllegalStateException.class, () -> encoder.frame(at(second, 8, 8, PixelFormat.RGB, 300L, 0L)), "after closing");
            assertArrayEquals(new long[] { 50L, 40L }, PictureReader.delays(assertComposition(out.toByteArray(), PixelFormat.RGB, first, second)), "delays in ms");
        }

        private static GifEncoder encoder(final int width, final int height, final Encoding encoding) throws IOException {
            return new GifEncoder(MediaInfo.Track.video(0, Codec.GIF, width, height, FPS), encoding);
        }
    }

    private record Image(ImageDescriptor descriptor, GraphicExtension control) {}

    // A PICTURE THAT IS ONLY IN RAM ONCE DOWNLOADED
    private record Remote(Frame frame) implements IFrame {
        @Override public int width() { return this.frame.width(); }
        @Override public int height() { return this.frame.height(); }
        @Override public PixelFormat format() { return this.frame.format(); }
        @Override public int bits() { return this.frame.bits(); }
        @Override public Colorimetry color() { return this.frame.color(); }
        @Override public long timeMs() { return this.frame.timeMs(); }
        @Override public long durationMs() { return this.frame.durationMs(); }
        @Override public Frame download() { return this.frame; }
    }

    private static final class CountingStream extends ByteArrayOutputStream {
        private int closes;

        @Override
        public void close() { this.closes++; }
    }
}
